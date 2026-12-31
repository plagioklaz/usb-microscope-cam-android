package io.github.usbmicroscopecam;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import java.nio.ByteBuffer;
import java.util.Collections;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

public final class MainActivity extends Activity {
    private static final String ACTION_USB_PERMISSION = "io.github.usbmicroscopecam.USB_PERMISSION";
    private static final String PREFS = "microscope_prefs";
    private static final String KEY_PPM = "pixels_per_mm";

    private UsbManager usbManager;
    private UsbDeviceConnection activeConnection;
    private CameraDevice cam2Device;
    private CameraCaptureSession cam2Session;
    private ImageReader cam2Reader;
    private HandlerThread cam2Thread;
    private Handler cam2Handler;
    private MicroscopeView microscopeView;
    private TextView statusBadge;
    private TextView diagView;
    private final StringBuilder diagBuf = new StringBuilder();
    private volatile boolean hasDecodedFrame = false;
    private View recordButtonInner;

    private volatile Bitmap decodeBitmap;
    private volatile Bitmap recordBitmap;
    private Canvas recordCanvas;
    private File currentTempRecording;
    private String currentRecordingName;

    private volatile boolean isRecording = false;
    private volatile boolean camera2Active = false;
    private volatile boolean usbfsFailed = false;
    private volatile boolean permissionRequested = false;
    private volatile boolean cameraPermRequested = false;
    private int streamW = 1280;
    private int streamH = 720;
    private final int streamFps = 25;

    private final BroadcastReceiver usbReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            String action = intent.getAction();
            if (ACTION_USB_PERMISSION.equals(action)) {
                permissionRequested = false;
                UsbDevice dev = extractUsbDevice(intent);
                if (dev == null) dev = findCameraDevice();
                if (dev != null && (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                        || usbManager.hasPermission(dev))) {
                    startCamera(dev);
                } else {
                    setStatus("USB permission denied (tap to retry)");
                }
            } else if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(action)) {
                permissionRequested = false;
                ensurePermissionsAndConnect();
            } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(action)) {
                permissionRequested = false;
                usbfsFailed = false;
                stopCamera();
                setStatus("USB camera disconnected");
            }
        }
    };

    private static UsbDevice extractUsbDevice(Intent intent) {
        if (intent == null) return null;
        if (Build.VERSION.SDK_INT >= 33) {
            return intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice.class);
        }
        return intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
    }

    private void appendDiag(String line) {
        runOnUiThread(() -> {
            if (diagBuf.length() > 3500) {
                diagBuf.delete(0, 1200);
            }
            diagBuf.append(line).append('\n');
            if (diagView != null) {
                diagView.setText(diagBuf.toString());
            }
        });
    }

    private void setStatus(String text) {
        appendDiag("> " + text);
        runOnUiThread(() -> {
            if (statusBadge != null) statusBadge.setText(text);
        });
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        usbManager = (UsbManager) getSystemService(Context.USB_SERVICE);
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        microscopeView = new MicroscopeView(this);
        microscopeView.setPixelsPerMm(prefs.getFloat(KEY_PPM, 200.0f));
        root.addView(microscopeView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));

        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(24, 24, 24, 16);

        statusBadge = makeChip("FFmpeg " + NativeBridge.getFfmpegVersion() + " | Init");
        statusBadge.setOnClickListener(v -> {
            permissionRequested = false;
            cameraPermRequested = false;
            usbfsFailed = false;
            ensurePermissionsAndConnect();
        });
        topBar.addView(statusBadge);

        TextView gridBtn = makeChip("Grid");
        gridBtn.setOnClickListener(v -> microscopeView.toggleGrid());
        topBar.addView(gridBtn);

        TextView calBtn = makeChip("Cal mm");
        calBtn.setOnClickListener(v -> showCalibrationDialog());
        topBar.addView(calBtn);

        TextView resBtn = makeChip("1280x720");
        resBtn.setOnClickListener(v -> {
            if (streamW == 1280 && streamH == 720) {
                streamW = 1920;
                streamH = 1080;
            } else if (streamW == 1920 && streamH == 1080) {
                streamW = 1600;
                streamH = 1200;
            } else {
                streamW = 1280;
                streamH = 720;
            }
            resBtn.setText(streamW + "x" + streamH);
            permissionRequested = false;
            usbfsFailed = false;
            stopCamera();
            ensurePermissionsAndConnect();
        });
        topBar.addView(resBtn);



        diagView = new TextView(this);
        diagView.setTextColor(Color.GREEN);
        diagView.setTextSize(10f);
        diagView.setTypeface(android.graphics.Typeface.MONOSPACE);
        diagView.setBackgroundColor(Color.argb(185, 0, 0, 0));
        diagView.setPadding(dp(10), dp(8), dp(10), dp(8));
        FrameLayout.LayoutParams diagLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.START);
        diagLp.topMargin = dp(64);
        diagLp.leftMargin = dp(8);
        diagLp.rightMargin = dp(84);
        diagView.setVisibility(View.GONE);
        root.addView(diagView, diagLp);

        root.addView(topBar, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.START));

        FrameLayout recOuter = new FrameLayout(this);
        GradientDrawable ring = new GradientDrawable();
        ring.setShape(GradientDrawable.OVAL);
        ring.setStroke(6, Color.WHITE);
        ring.setColor(Color.argb(120, 0, 0, 0));
        recOuter.setBackground(ring);

        recordButtonInner = new View(this);
        updateRecordButtonShape(false);
        int innerSize = dp(44);
        recOuter.addView(recordButtonInner, new FrameLayout.LayoutParams(innerSize, innerSize, Gravity.CENTER));
        recOuter.setOnClickListener(v -> toggleRecording());

        int outerSize = dp(64);
        FrameLayout.LayoutParams recLp = new FrameLayout.LayoutParams(outerSize, outerSize, Gravity.TOP | Gravity.END);
        recLp.setMargins(dp(16), dp(16), dp(16), dp(16));
        root.addView(recOuter, recLp);

        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int l = insets.getSystemWindowInsetLeft();
            int t = insets.getSystemWindowInsetTop();
            int r = insets.getSystemWindowInsetRight();
            topBar.setPadding(l + dp(12), t + dp(12), dp(12), dp(8));
            boolean isPortrait = getResources().getConfiguration().orientation
                    == android.content.res.Configuration.ORIENTATION_PORTRAIT;
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) recOuter.getLayoutParams();
            lp.gravity = (isPortrait ? Gravity.BOTTOM : Gravity.TOP) | Gravity.END;
            lp.topMargin = isPortrait ? 0 : (t + dp(12));
            lp.bottomMargin = isPortrait ? (insets.getSystemWindowInsetBottom() + dp(18)) : 0;
            lp.rightMargin = r + dp(14);
            recOuter.setLayoutParams(lp);
            return insets;
        });

        setContentView(root);

        IntentFilter filter = new IntentFilter();
        filter.addAction(ACTION_USB_PERMISSION);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(usbReceiver, filter, Context.RECEIVER_EXPORTED);
        } else {
            registerReceiver(usbReceiver, filter);
        }
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (recordButtonInner != null && recordButtonInner.getParent() instanceof View) {
            View outer = (View) recordButtonInner.getParent();
            boolean isPortrait = newConfig.orientation
                    == android.content.res.Configuration.ORIENTATION_PORTRAIT;
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) outer.getLayoutParams();
            lp.gravity = (isPortrait ? Gravity.BOTTOM : Gravity.TOP) | Gravity.END;
            lp.topMargin = isPortrait ? 0 : dp(16);
            lp.bottomMargin = isPortrait ? dp(18) : 0;
            lp.rightMargin = dp(14);
            outer.setLayoutParams(lp);
            outer.requestApplyInsets();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (statusBadge != null) {
            statusBadge.postDelayed(this::ensurePermissionsAndConnect, 250);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        permissionRequested = false;
        ensurePermissionsAndConnect();
    }

    private void ensurePermissionsAndConnect() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            if (!cameraPermRequested) {
                cameraPermRequested = true;
                requestPermissions(new String[]{Manifest.permission.CAMERA}, 101);
            }
            return;
        }
        probeAndConnect();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        cameraPermRequested = false;
        permissionRequested = false;
        probeAndConnect();
    }

    private UsbDevice findCameraDevice() {
        if (usbManager == null) return null;
        for (UsbDevice dev : usbManager.getDeviceList().values()) {
            boolean matchTarget = (dev.getVendorId() == 0x055e && dev.getProductId() == 0xa18b);
            boolean isVideo = (dev.getDeviceClass() == 239 || dev.getDeviceClass() == 14);
            if (!isVideo) {
                for (int i = 0; i < dev.getInterfaceCount(); i++) {
                    if (dev.getInterface(i).getInterfaceClass() == 14) {
                        isVideo = true;
                        break;
                    }
                }
            }
            if (matchTarget || isVideo) return dev;
        }
        return null;
    }

    private void probeAndConnect() {
        try {
            UsbDevice dev = findCameraDevice();
            if (dev == null) {
                setStatus("Waiting USB camera");
                return;
            }
            if (usbManager.hasPermission(dev)) {
                if (activeConnection == null && !camera2Active && !usbfsFailed) {
                    startCamera(dev);
                }
            } else if (!permissionRequested) {
                permissionRequested = true;
                Intent permIntent = new Intent(ACTION_USB_PERMISSION);
                permIntent.setPackage(getPackageName());
                int flags = PendingIntent.FLAG_UPDATE_CURRENT;
                if (Build.VERSION.SDK_INT >= 31) {
                    flags |= PendingIntent.FLAG_MUTABLE;
                }
                PendingIntent pi = PendingIntent.getBroadcast(this, 0, permIntent, flags);
                usbManager.requestPermission(dev, pi);
            }
        } catch (Throwable t) {
            permissionRequested = false;
            setStatus("USB err: " + t.getClass().getSimpleName());
        }
    }

    private void stopCamera2Fallback() {
        camera2Active = false;
        try {
            if (cam2Session != null) { cam2Session.close(); cam2Session = null; }
            if (cam2Device != null) { cam2Device.close(); cam2Device = null; }
            if (cam2Reader != null) { cam2Reader.close(); cam2Reader = null; }
            if (cam2Thread != null) { cam2Thread.quitSafely(); cam2Thread = null; cam2Handler = null; }
        } catch (Throwable ignored) {
        }
    }

    private void startCamera2Fallback() {
        stopCamera();
        stopCamera2Fallback();
        try {
            CameraManager cm = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
            if (cm == null) return;
            String extId = null;
            for (String id : cm.getCameraIdList()) {
                CameraCharacteristics ch = cm.getCameraCharacteristics(id);
                Integer facing = ch.get(CameraCharacteristics.LENS_FACING);
                if (facing != null && facing == CameraCharacteristics.LENS_FACING_EXTERNAL) {
                    extId = id;
                    break;
                }
            }
            if (extId == null) {
                usbfsFailed = true;
                setStatus("ENOSPC on usbfs; no Camera2 EXTERNAL");
                return;
            }
            camera2Active = true;
            setStatus("Opening via Camera2 EXTERNAL id=" + extId);
            cam2Thread = new HandlerThread("cam2-uvc");
            cam2Thread.start();
            cam2Handler = new Handler(cam2Thread.getLooper());
            CameraCharacteristics selCh = cm.getCameraCharacteristics(extId);
            android.hardware.camera2.params.StreamConfigurationMap map =
                    selCh.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            int imgFmt = ImageFormat.JPEG;
            int rw = streamW, rh = streamH;
            if (map != null) {
                android.util.Size[] jpegSizes = map.getOutputSizes(ImageFormat.JPEG);
                android.util.Size[] yuvSizes = map.getOutputSizes(ImageFormat.YUV_420_888);
                android.util.Size[] chosen = (jpegSizes != null && jpegSizes.length > 0) ? jpegSizes : yuvSizes;
                if (chosen == yuvSizes && (jpegSizes == null || jpegSizes.length == 0)) {
                    imgFmt = ImageFormat.YUV_420_888;
                }
                if (chosen != null && chosen.length > 0) {
                    rw = chosen[0].getWidth();
                    rh = chosen[0].getHeight();
                    for (android.util.Size sz : chosen) {
                        if (sz.getWidth() == streamW && sz.getHeight() == streamH) {
                            rw = streamW;
                            rh = streamH;
                            break;
                        }
                    }
                }
            }
            setStatus("Camera2 fmt=" + imgFmt + " " + rw + "x" + rh);
            cam2Reader = ImageReader.newInstance(rw, rh, imgFmt, 2);
            decodeBitmap = Bitmap.createBitmap(rw, rh, Bitmap.Config.ARGB_8888);
            final int[] argbBuf = new int[rw * rh];
            cam2Reader.setOnImageAvailableListener(reader -> {
                try (Image img = reader.acquireLatestImage()) {
                    if (img == null) return;
                    Bitmap bmp = decodeBitmap;
                    if (bmp == null) return;
                    boolean ok = false;
                    if (img.getFormat() == ImageFormat.JPEG) {
                        ByteBuffer bb = img.getPlanes()[0].getBuffer();
                        byte[] bytes = new byte[bb.remaining()];
                        bb.get(bytes);
                        ok = NativeBridge.decodeMjpegToRgba(bytes, bytes.length, bmp) != null;
                    } else if (img.getFormat() == ImageFormat.YUV_420_888) {
                        int w = img.getWidth();
                        int h = img.getHeight();
                        Image.Plane yP = img.getPlanes()[0];
                        Image.Plane uP = img.getPlanes()[1];
                        Image.Plane vP = img.getPlanes()[2];
                        ByteBuffer yB = yP.getBuffer();
                        ByteBuffer uB = uP.getBuffer();
                        ByteBuffer vB = vP.getBuffer();
                        int yRS = yP.getRowStride(), yPS = yP.getPixelStride();
                        int uRS = uP.getRowStride(), uPS = uP.getPixelStride();
                        int vRS = vP.getRowStride(), vPS = vP.getPixelStride();
                        for (int y = 0; y < h; y++) {
                            int yRow = y * yRS;
                            int uvRow = (y >> 1);
                            for (int x = 0; x < w; x++) {
                                int Y = yB.get(yRow + x * yPS) & 0xFF;
                                int U = (uB.get(uvRow * uRS + (x >> 1) * uPS) & 0xFF) - 128;
                                int V = (vB.get(uvRow * vRS + (x >> 1) * vPS) & 0xFF) - 128;
                                int r = Math.max(0, Math.min(255, (int) (Y + 1.402f * V)));
                                int g = Math.max(0, Math.min(255, (int) (Y - 0.344f * U - 0.714f * V)));
                                int b = Math.max(0, Math.min(255, (int) (Y + 1.772f * U)));
                                argbBuf[y * w + x] = 0xFF000000 | (r << 16) | (g << 8) | b;
                            }
                        }
                        bmp.setPixels(argbBuf, 0, w, 0, 0, w, h);
                        ok = true;
                    }
                    if (ok) {
                        if (!hasDecodedFrame) {
                            hasDecodedFrame = true;
                            runOnUiThread(() -> {
                                if (diagView != null) diagView.setVisibility(View.GONE);
                            });
                        }
                        microscopeView.setFrameBitmap(bmp);
                        Bitmap recBmp = recordBitmap;
                        Canvas recCvs = recordCanvas;
                        if (isRecording && recBmp != null && recCvs != null) {
                            microscopeView.renderScene(recCvs, recBmp.getWidth(), recBmp.getHeight());
                            NativeBridge.writeRecordedBitmap(recBmp);
                        }
                    }
                } catch (Throwable ignored) {
                }
            }, cam2Handler);

            if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return;
            cm.openCamera(extId, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice camera) {
                    cam2Device = camera;
                    try {
                        CaptureRequest.Builder req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                        req.addTarget(cam2Reader.getSurface());
                        camera.createCaptureSession(Collections.singletonList(cam2Reader.getSurface()),
                                new CameraCaptureSession.StateCallback() {
                                    @Override
                                    public void onConfigured(CameraCaptureSession session) {
                                        cam2Session = session;
                                        try {
                                            session.setRepeatingRequest(req.build(), null, cam2Handler);
                                            setStatus("Camera2 EXTERNAL active");
                                        } catch (Throwable t) {
                                            setStatus("Cam2 req err: " + t.getMessage());
                                        }
                                    }

                                    @Override
                                    public void onConfigureFailed(CameraCaptureSession session) {
                                        setStatus("Camera2 session failed");
                                    }
                                }, cam2Handler);
                    } catch (Throwable t) {
                        setStatus("Cam2 open err: " + t.getMessage());
                    }
                }

                @Override
                public void onDisconnected(CameraDevice camera) {
                    stopCamera2Fallback();
                }

                @Override
                public void onError(CameraDevice camera, int error) {
                    setStatus("Camera2 err=" + error);
                    stopCamera2Fallback();
                }
            }, cam2Handler);
        } catch (Throwable t) {
            setStatus("Cam2 fallback err: " + t.getClass().getSimpleName());
        }
    }

    private void stopCamera() {
        NativeBridge.stopUvcStream();
        if (activeConnection != null) {
            try {
                activeConnection.close();
            } catch (Throwable ignored) {
            }
            activeConnection = null;
        }
    }

    private void startCamera(UsbDevice dev) {
        stopCamera();
        UsbDeviceConnection conn = usbManager.openDevice(dev);
        if (conn == null) {
            setStatus("Cannot open USB device");
            return;
        }
        activeConnection = conn;
        appendDiag(String.format(Locale.US, "DEV vid=0x%04x pid=0x%04x cls=%d/%d ifaces=%d fd=%d",
                dev.getVendorId(), dev.getProductId(), dev.getDeviceClass(), dev.getDeviceSubclass(),
                dev.getInterfaceCount(), conn.getFileDescriptor()));
        for (int i = 0; i < dev.getInterfaceCount(); i++) {
            UsbInterface iff = dev.getInterface(i);
            StringBuilder sb = new StringBuilder();
            sb.append(String.format(Locale.US, "IF id=%d alt=%d cls=%d/%d eps=%d",
                    iff.getId(), iff.getAlternateSetting(), iff.getInterfaceClass(),
                    iff.getInterfaceSubclass(), iff.getEndpointCount()));
            for (int e = 0; e < iff.getEndpointCount(); e++) {
                UsbEndpoint ep = iff.getEndpoint(e);
                sb.append(String.format(Locale.US, " [ep=0x%02x t=%d d=%d max=%d]",
                        ep.getAddress(), ep.getType(), ep.getDirection(), ep.getMaxPacketSize()));
            }
            appendDiag(sb.toString());
        }
        byte[] raw = conn.getRawDescriptors();
        if (raw != null) {
            int pos = 0;
            while (pos + 2 <= raw.length) {
                int len = raw[pos] & 0xFF;
                if (len < 2 || pos + len > raw.length) break;
                int dtype = raw[pos + 1] & 0xFF;
                if (dtype == 0x24 && len >= 4) {
                    int sub = raw[pos + 2] & 0xFF;
                    if (sub == 0x06) { // VS_FORMAT_MJPEG
                        appendDiag("DESC MJPEG fmtIdx=" + (raw[pos + 3] & 0xFF) + " numFrames=" + (raw[pos + 4] & 0xFF));
                    } else if (sub == 0x07 && len >= 9) { // VS_FRAME_MJPEG
                        int fIdx = raw[pos + 3] & 0xFF;
                        int fw = (raw[pos + 5] & 0xFF) | ((raw[pos + 6] & 0xFF) << 8);
                        int fh = (raw[pos + 7] & 0xFF) | ((raw[pos + 8] & 0xFF) << 8);
                        appendDiag("DESC FRAME idx=" + fIdx + " " + fw + "x" + fh);
                    }
                }
                pos += len;
            }
        }

        UsbInterface bestIface = null;
        UsbEndpoint bestEp = null;
        int bestScore = -1;
        boolean bestIsIso = false;

        for (int i = 0; i < dev.getInterfaceCount(); i++) {
            UsbInterface iface = dev.getInterface(i);
            if (iface.getInterfaceClass() == 14 && iface.getInterfaceSubclass() == 2) {
                for (int e = 0; e < iface.getEndpointCount(); e++) {
                    UsbEndpoint ep = iface.getEndpoint(e);
                    if (ep.getDirection() == UsbConstants.USB_DIR_IN) {
                        boolean isIso = (ep.getType() == UsbConstants.USB_ENDPOINT_XFER_ISOC);
                        int rawMax = ep.getMaxPacketSize();
                        int pkt = rawMax & 0x07FF;
                        int mult = ((rawMax >> 11) & 0x03) + 1;
                        int score = pkt * mult;
                        if (score > bestScore) {
                            bestScore = score;
                            bestIface = iface;
                            bestEp = ep;
                            bestIsIso = isIso;
                        }
                    }
                }
            }
        }

        if (bestIface == null || bestEp == null) {
            setStatus("No UVC streaming endpoint");
            return;
        }

        for (int i = 0; i < dev.getInterfaceCount(); i++) {
            UsbInterface iff = dev.getInterface(i);
            if (iff.getInterfaceClass() == 14) {
                conn.claimInterface(iff, true);
            }
        }
        int frameIdx = (streamW == 1920 && streamH == 1080) ? 1 : ((streamW == 1600 && streamH == 1200) ? 2 : 3);
        decodeBitmap = Bitmap.createBitmap(streamW, streamH, Bitmap.Config.ARGB_8888);

        NativeBridge.startUvcStream(
                conn.getFileDescriptor(),
                bestIface.getId(),
                bestIface.getAlternateSetting(),
                bestEp.getAddress(),
                bestIsIso,
                bestScore,
                1,
                frameIdx,
                streamFps,
                new NativeBridge.NativeCallback() {
                    @Override
                    public void onNativeFrame(byte[] jpegBytes, int length) {
                        Bitmap bmp = decodeBitmap;
                        if (bmp == null) return;
                        int[] dims = NativeBridge.decodeMjpegToRgba(jpegBytes, length, bmp);
                        if (dims != null) {
                            if (!hasDecodedFrame) {
                                hasDecodedFrame = true;
                                runOnUiThread(() -> {
                                    if (diagView != null) diagView.setVisibility(View.GONE);
                                });
                            }
                            microscopeView.setFrameBitmap(bmp);
                            Bitmap recBmp = recordBitmap;
                            Canvas recCvs = recordCanvas;
                            if (isRecording && recBmp != null && recCvs != null) {
                                microscopeView.renderScene(recCvs, recBmp.getWidth(), recBmp.getHeight());
                                NativeBridge.writeRecordedBitmap(recBmp);
                            }
                        }
                    }

                    @Override
                    public void onNativeStatus(String status) {
                        if ("FALLBACK_CAMERA2".equals(status)) {
                            runOnUiThread(() -> startCamera2Fallback());
                            return;
                        }
                        setStatus(status);
                    }
                });
    }

    private void toggleRecording() {
        if (!isRecording) {
            if (!hasDecodedFrame) {
                Toast.makeText(this, "No video frames yet - wait for image", Toast.LENGTH_SHORT).show();
                return;
            }
            String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
            currentRecordingName = "microscope_" + ts + ".mp4";
            File tmpDir = getExternalFilesDir(null);
            if (tmpDir == null) tmpDir = getFilesDir();
            currentTempRecording = new File(tmpDir, currentRecordingName);
            int recW = (streamW / 2) * 2;
            int recH = (streamH / 2) * 2;
            recordBitmap = Bitmap.createBitmap(recW, recH, Bitmap.Config.ARGB_8888);
            recordCanvas = new Canvas(recordBitmap);
            if (NativeBridge.startRecording(currentTempRecording.getAbsolutePath(), recW, recH, streamFps)) {
                isRecording = true;
                updateRecordButtonShape(true);
                Toast.makeText(this, "REC: " + currentRecordingName, Toast.LENGTH_SHORT).show();
            } else {
                Toast.makeText(this, "Failed to start recording", Toast.LENGTH_LONG).show();
            }
        } else {
            isRecording = false;
            NativeBridge.stopRecording();
            updateRecordButtonShape(false);
            boolean ok = publishToDownloads(currentTempRecording, currentRecordingName);
            Toast.makeText(this,
                    ok ? "Saved to Download/USBMicroscope/" + currentRecordingName : "Save failed",
                    Toast.LENGTH_LONG).show();
        }
    }

    private boolean publishToDownloads(File src, String displayName) {
        if (src == null || !src.exists()) return false;
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                ContentResolver cr = getContentResolver();
                ContentValues values = new ContentValues();
                values.put(MediaStore.Downloads.DISPLAY_NAME, displayName);
                values.put(MediaStore.Downloads.MIME_TYPE, "video/mp4");
                values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/USBMicroscope");
                values.put(MediaStore.Downloads.IS_PENDING, 1);
                Uri uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                if (uri == null) return false;
                try (InputStream in = new FileInputStream(src);
                     OutputStream out = cr.openOutputStream(uri)) {
                    if (out == null) return false;
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                    }
                }
                values.clear();
                values.put(MediaStore.Downloads.IS_PENDING, 0);
                cr.update(uri, values, null, null);
                src.delete();
                return true;
            } else {
                File dl = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "USBMicroscope");
                if (!dl.exists()) dl.mkdirs();
                File dst = new File(dl, displayName);
                try (InputStream in = new FileInputStream(src);
                     OutputStream out = new FileOutputStream(dst)) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                    }
                }
                src.delete();
                return true;
            }
        } catch (Throwable t) {
            return false;
        }
    }

    private void updateRecordButtonShape(boolean recording) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(Color.parseColor("#E53935"));
        if (recording) {
            d.setShape(GradientDrawable.RECTANGLE);
            d.setCornerRadius(dp(6));
        } else {
            d.setShape(GradientDrawable.OVAL);
        }
        recordButtonInner.setBackground(d);
    }

    private void showCalibrationDialog() {
        EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        input.setText(String.valueOf(microscopeView.getPixelsPerMm()));
        new AlertDialog.Builder(this)
                .setTitle("Calibration (sensor pixels per 1 mm)")
                .setView(input)
                .setPositiveButton("Save", (dlg, which) -> {
                    try {
                        float val = Float.parseFloat(input.getText().toString().trim());
                        if (val > 0f) {
                            microscopeView.setPixelsPerMm(val);
                            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putFloat(KEY_PPM, val).apply();
                        }
                    } catch (NumberFormatException ignored) {
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private TextView makeChip(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(12f);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.argb(150, 20, 20, 20));
        bg.setCornerRadius(dp(14));
        tv.setBackground(bg);
        tv.setPadding(dp(10), dp(6), dp(10), dp(6));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = dp(8);
        tv.setLayoutParams(lp);
        return tv;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    @Override
    protected void onDestroy() {
        if (isRecording) {
            isRecording = false;
            NativeBridge.stopRecording();
            publishToDownloads(currentTempRecording, currentRecordingName);
        }
        stopCamera2Fallback();
        stopCamera();
        try {
            unregisterReceiver(usbReceiver);
        } catch (IllegalArgumentException ignored) {
        }
        super.onDestroy();
    }
}
