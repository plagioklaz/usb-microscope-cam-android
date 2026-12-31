package io.github.usbmicroscopecam;

import android.graphics.Bitmap;

public final class NativeBridge {
    static {
        System.loadLibrary("microscope");
    }

    public interface NativeCallback {
        void onNativeFrame(byte[] jpegBytes, int length);
        void onNativeStatus(String status);
    }

    public static native String getFfmpegVersion();
    public static native void startUvcStream(
            int fd, int ifaceNum, int altSetting,
            int epAddr, boolean isIso, int maxPacketSize,
            int formatIdx, int frameIdx, int fps,
            NativeCallback callback);
    public static native void stopUvcStream();
    public static native int[] decodeMjpegToRgba(byte[] jpegBytes, int length, Bitmap outBitmap);
    public static native boolean startRecording(String path, int width, int height, int fps);
    public static native void writeRecordedBitmap(Bitmap rgbaBitmap);
    public static native void stopRecording();
}
