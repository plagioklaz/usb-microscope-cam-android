#include <jni.h>
#include <android/bitmap.h>
#include <android/log.h>
#include <linux/usbdevice_fs.h>
#include <sys/ioctl.h>
#include <unistd.h>
#include <atomic>
#include <cerrno>
#include <cstring>
#include <functional>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

extern "C" {
#include <libavcodec/avcodec.h>
#include <libavformat/avformat.h>
#include <libavutil/imgutils.h>
#include <libavutil/opt.h>
#include <libswscale/swscale.h>
}

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "MicroscopeFFmpeg", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "MicroscopeFFmpeg", __VA_ARGS__)

namespace {
std::mutex g_dec_mutex;
const AVCodec* g_mjpeg_codec = nullptr;
AVCodecContext* g_mjpeg_ctx = nullptr;
AVPacket* g_mjpeg_pkt = nullptr;
AVFrame* g_mjpeg_frame = nullptr;
SwsContext* g_rgba_sws = nullptr;
int g_last_w = 0;
int g_last_h = 0;
int g_last_fmt = -1;

std::mutex g_rec_mutex;
AVFormatContext* g_rec_fmt = nullptr;
AVCodecContext* g_rec_ctx = nullptr;
AVStream* g_rec_stream = nullptr;
SwsContext* g_rec_sws = nullptr;
AVFrame* g_rec_yuv = nullptr;
AVPacket* g_rec_pkt = nullptr;
int g_rec_w = 0;
int g_rec_h = 0;
int64_t g_rec_pts = 0;

std::atomic<bool> g_uvc_running{false};
std::thread g_uvc_thread;

bool ensureDecoder() {
    if (g_mjpeg_ctx) return true;
    g_mjpeg_codec = avcodec_find_decoder(AV_CODEC_ID_MJPEG);
    if (!g_mjpeg_codec) return false;
    g_mjpeg_ctx = avcodec_alloc_context3(g_mjpeg_codec);
    if (!g_mjpeg_ctx) return false;
    g_mjpeg_ctx->thread_count = 2;
    if (avcodec_open2(g_mjpeg_ctx, g_mjpeg_codec, nullptr) < 0) {
        avcodec_free_context(&g_mjpeg_ctx);
        return false;
    }
    g_mjpeg_pkt = av_packet_alloc();
    g_mjpeg_frame = av_frame_alloc();
    return g_mjpeg_pkt && g_mjpeg_frame;
}

void writeLe32(uint8_t* p, uint32_t v) {
    p[0] = v & 0xFF;
    p[1] = (v >> 8) & 0xFF;
    p[2] = (v >> 16) & 0xFF;
    p[3] = (v >> 24) & 0xFF;
}

int uvcControl(int fd, uint8_t reqType, uint8_t req, uint16_t val, uint16_t idx, uint8_t* data, uint16_t len) {
    usbdevfs_ctrltransfer ctrl{};
    ctrl.bRequestType = reqType;
    ctrl.bRequest = req;
    ctrl.wValue = val;
    ctrl.wIndex = idx;
    ctrl.wLength = len;
    ctrl.timeout = 400;
    ctrl.data = data;
    return ioctl(fd, USBDEVFS_CONTROL, &ctrl);
}

void negotiateUvcFd(int fd, int ifaceNum, int formatIdx, int frameIdx, int fps) {
    uint8_t buf[34]{};
    uint32_t interval = static_cast<uint32_t>(10000000 / (fps > 0 ? fps : 25));
    buf[0] = 0x01;
    buf[2] = static_cast<uint8_t>(formatIdx);
    buf[3] = static_cast<uint8_t>(frameIdx);
    writeLe32(buf + 4, interval);
    uvcControl(fd, 0x21, 0x01, 0x0100, static_cast<uint16_t>(ifaceNum), buf, sizeof(buf));
    uvcControl(fd, 0xA1, 0x81, 0x0100, static_cast<uint16_t>(ifaceNum), buf, sizeof(buf));
    uvcControl(fd, 0x21, 0x01, 0x0200, static_cast<uint16_t>(ifaceNum), buf, sizeof(buf));
}

void appendUvcPayload(const uint8_t* pkt, int len, int& lastFid,
                      std::vector<uint8_t>& frame, const std::function<void(const uint8_t*, size_t)>& onFrame) {
    if (len <= 2) return;
    int hdrLen = pkt[0];
    if (hdrLen < 2 || hdrLen > len) return;
    uint8_t info = pkt[1];
    int fid = info & 0x01;
    bool eof = (info & 0x02) != 0;
    bool err = (info & 0x40) != 0;
    if (err) {
        frame.clear();
        lastFid = fid;
        return;
    }
    if (lastFid != -1 && fid != lastFid && !frame.empty()) {
        if (frame.size() > 4 && frame[0] == 0xFF && frame[1] == 0xD8) {
            onFrame(frame.data(), frame.size());
        }
        frame.clear();
    }
    lastFid = fid;
    if (len > hdrLen && frame.size() < 4 * 1024 * 1024) {
        frame.insert(frame.end(), pkt + hdrLen, pkt + len);
    }
    if (eof && !frame.empty()) {
        if (frame.size() > 4 && frame[0] == 0xFF && frame[1] == 0xD8) {
            onFrame(frame.data(), frame.size());
        }
        frame.clear();
    }
}
} // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_io_github_usbmicroscopecam_NativeBridge_getFfmpegVersion(JNIEnv* env, jclass) {
    return env->NewStringUTF(av_version_info());
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_usbmicroscopecam_NativeBridge_stopUvcStream(JNIEnv*, jclass) {
    g_uvc_running = false;
    if (g_uvc_thread.joinable()) {
        g_uvc_thread.join();
    }
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_usbmicroscopecam_NativeBridge_startUvcStream(
        JNIEnv* env, jclass,
        jint fd, jint ifaceNum, jint altSetting,
        jint epAddr, jboolean isIso, jint maxPacketSize,
        jint formatIdx, jint frameIdx, jint fps,
        jobject callback) {
    Java_io_github_usbmicroscopecam_NativeBridge_stopUvcStream(env, nullptr);

    JavaVM* vm = nullptr;
    env->GetJavaVM(&vm);
    jobject globalCb = env->NewGlobalRef(callback);
    g_uvc_running = true;

    g_uvc_thread = std::thread([=]() mutable {
        JNIEnv* tenv = nullptr;
        if (vm->AttachCurrentThread(&tenv, nullptr) != JNI_OK) {
            vm->DetachCurrentThread();
            return;
        }
        jclass cls = tenv->GetObjectClass(globalCb);
        jmethodID onFrameMid = tenv->GetMethodID(cls, "onNativeFrame", "([BI)V");
        jmethodID onStatusMid = tenv->GetMethodID(cls, "onNativeStatus", "(Ljava/lang/String;)V");

        auto report = [&](const std::string& s) {
            jstring js = tenv->NewStringUTF(s.c_str());
            tenv->CallVoidMethod(globalCb, onStatusMid, js);
            tenv->DeleteLocalRef(js);
        };

        for (int k = 0; k <= 3; ++k) {
            usbdevfs_ioctl disc{};
            disc.ifno = k;
            disc.ioctl_code = USBDEVFS_DISCONNECT;
            disc.data = nullptr;
            ioctl(fd, USBDEVFS_IOCTL, &disc);
        }
        int iface = ifaceNum;
        int cr = ioctl(fd, USBDEVFS_CLAIMINTERFACE, &iface);
        int crErr = (cr < 0) ? errno : 0;
        uint8_t pbuf[34]{};
        uint32_t interval = static_cast<uint32_t>(10000000 / (fps > 0 ? fps : 25));
        pbuf[0] = 0x01;
        pbuf[2] = static_cast<uint8_t>(formatIdx);
        pbuf[3] = static_cast<uint8_t>(frameIdx);
        writeLe32(pbuf + 4, interval);
        int pr1 = uvcControl(fd, 0x21, 0x01, 0x0100, static_cast<uint16_t>(ifaceNum), pbuf, sizeof(pbuf));
        int pr2 = uvcControl(fd, 0xA1, 0x81, 0x0100, static_cast<uint16_t>(ifaceNum), pbuf, sizeof(pbuf));
        int pr3 = uvcControl(fd, 0x21, 0x01, 0x0200, static_cast<uint16_t>(ifaceNum), pbuf, sizeof(pbuf));

        usbdevfs_setinterface setif0{};
        setif0.interface = static_cast<unsigned int>(ifaceNum);
        setif0.altsetting = 0;
        ioctl(fd, USBDEVFS_SETINTERFACE, &setif0);

        // Re-run PROBE/COMMIT while on alt=0 so xHCI allocates bandwidth cleanly
        pr1 = uvcControl(fd, 0x21, 0x01, 0x0100, static_cast<uint16_t>(ifaceNum), pbuf, sizeof(pbuf));
        pr2 = uvcControl(fd, 0xA1, 0x81, 0x0100, static_cast<uint16_t>(ifaceNum), pbuf, sizeof(pbuf));
        pr3 = uvcControl(fd, 0x21, 0x01, 0x0200, static_cast<uint16_t>(ifaceNum), pbuf, sizeof(pbuf));

        usbdevfs_setinterface setif{};
        setif.interface = static_cast<unsigned int>(ifaceNum);
        setif.altsetting = static_cast<unsigned int>(altSetting);
        int si = ioctl(fd, USBDEVFS_SETINTERFACE, &setif);
        int siErr = (si < 0) ? errno : 0;
        report("IOCTL claim=" + std::to_string(cr) + "(e=" + std::to_string(crErr) +
               ") probe=" + std::to_string(pr1) + "/" + std::to_string(pr2) + "/" + std::to_string(pr3) +
               " setif=" + std::to_string(si) + "(e=" + std::to_string(siErr) + ")");

        int lastFid = -1;
        int subOk = 0;
        uint64_t pktCount = 0;
        uint64_t frameCount = 0;
        std::vector<uint8_t> frame;
        frame.reserve(256 * 1024);

        auto deliver = [&](const uint8_t* data, size_t len) {
            frameCount++;
            jbyteArray arr = tenv->NewByteArray(static_cast<jsize>(len));
            if (arr) {
                tenv->SetByteArrayRegion(arr, 0, static_cast<jsize>(len), reinterpret_cast<const jbyte*>(data));
                tenv->CallVoidMethod(globalCb, onFrameMid, arr, static_cast<jint>(len));
                tenv->DeleteLocalRef(arr);
            }
            if (frameCount == 1 || frameCount % 25 == 0) {
                report((isIso ? "ISO" : "BULK") + std::string(" alt=") + std::to_string(altSetting) +
                       " | frames=" + std::to_string(frameCount));
            }
        };

        if (isIso && maxPacketSize > 0) {
            int usbSpeed = ioctl(fd, USBDEVFS_GET_SPEED, nullptr);

            // Release claimed interface BEFORE disconnecting drivers and calling SETCONFIGURATION
            ioctl(fd, USBDEVFS_RELEASEINTERFACE, &iface);
            for (int k = 0; k <= 3; ++k) {
                usbdevfs_ioctl disc{};
                disc.ifno = k;
                disc.ioctl_code = USBDEVFS_DISCONNECT;
                disc.data = nullptr;
                ioctl(fd, USBDEVFS_IOCTL, &disc);
            }
            unsigned int cfg = 1;
            int cfgRes = ioctl(fd, USBDEVFS_SETCONFIGURATION, &cfg);
            int cfgErr = (cfgRes < 0) ? errno : 0;

            // Claim audio streaming interface (id=3) briefly to force alt=0 and free ISO bandwidth
            int audIf = 3;
            if (ioctl(fd, USBDEVFS_CLAIMINTERFACE, &audIf) == 0) {
                usbdevfs_setinterface audZero{3, 0};
                ioctl(fd, USBDEVFS_SETINTERFACE, &audZero);
                ioctl(fd, USBDEVFS_RELEASEINTERFACE, &audIf);
            }

            ioctl(fd, USBDEVFS_CLAIMINTERFACE, &iface);
            ioctl(fd, USBDEVFS_SETINTERFACE, &setif0);
            uvcControl(fd, 0x21, 0x01, 0x0100, static_cast<uint16_t>(ifaceNum), pbuf, sizeof(pbuf));
            uvcControl(fd, 0xA1, 0x81, 0x0100, static_cast<uint16_t>(ifaceNum), pbuf, sizeof(pbuf));
            uvcControl(fd, 0x21, 0x01, 0x0200, static_cast<uint16_t>(ifaceNum), pbuf, sizeof(pbuf));
            ioctl(fd, USBDEVFS_SETINTERFACE, &setif);

            unsigned int epClr = static_cast<unsigned int>(epAddr);
            ioctl(fd, USBDEVFS_CLEAR_HALT, &epClr);
            report("speed=" + std::to_string(usbSpeed) + " setcfg=" + std::to_string(cfgRes) +
                   "(e=" + std::to_string(cfgErr) + ") urbSz=" + std::to_string(sizeof(usbdevfs_urb)));

            struct IsoProfile { int urbs; int pkts; int pktSz; unsigned int flags; unsigned char uType; };
            const IsoProfile profiles[] = {
                {8, 32, maxPacketSize, USBDEVFS_URB_ISO_ASAP, USBDEVFS_URB_TYPE_ISO},
                {4, 16, maxPacketSize, USBDEVFS_URB_ISO_ASAP, USBDEVFS_URB_TYPE_ISO},
                {4, 8,  1024,          USBDEVFS_URB_ISO_ASAP, USBDEVFS_URB_TYPE_ISO},
                {2, 4,  512,           USBDEVFS_URB_ISO_ASAP, USBDEVFS_URB_TYPE_ISO},
                {1, 1,  128,           USBDEVFS_URB_ISO_ASAP, USBDEVFS_URB_TYPE_ISO},
                {2, 4,  512,           0,                     USBDEVFS_URB_TYPE_ISO},
                {1, 1,  64,            0,                     USBDEVFS_URB_TYPE_ISO},
            };

            int activeUrbs = 0;
            int activePkts = 0;
            int effPkt = maxPacketSize;
            int lastSubErr = 0;
            std::string errs;
            std::vector<std::vector<uint8_t>> urbStorage;
            std::vector<std::vector<uint8_t>> dataBuffers;

            for (size_t idx = 0; idx < sizeof(profiles) / sizeof(profiles[0]); ++idx) {
                const auto& prof = profiles[idx];
                const int tryPkt = prof.pktSz > 0 ? prof.pktSz : 1024;
                const size_t uSize = sizeof(usbdevfs_urb) + static_cast<size_t>(prof.pkts) * sizeof(usbdevfs_iso_packet_desc);
                urbStorage.assign(static_cast<size_t>(prof.urbs), std::vector<uint8_t>(uSize, 0));
                dataBuffers.assign(static_cast<size_t>(prof.urbs), std::vector<uint8_t>(static_cast<size_t>(prof.pkts) * tryPkt, 0));
                subOk = 0;
                lastSubErr = 0;
                for (int i = 0; i < prof.urbs; ++i) {
                    auto* u = reinterpret_cast<usbdevfs_urb*>(urbStorage[i].data());
                    u->type = prof.uType;
                    u->endpoint = static_cast<unsigned char>(epAddr);
                    u->flags = prof.flags;
                    u->buffer = dataBuffers[i].data();
                    u->buffer_length = static_cast<int>(dataBuffers[i].size());
                    u->number_of_packets = prof.pkts;
                    for (int p = 0; p < prof.pkts; ++p) {
                        u->iso_frame_desc[p].length = static_cast<unsigned int>(tryPkt);
                    }
                    if (ioctl(fd, USBDEVFS_SUBMITURB, u) == 0) {
                        subOk++;
                    } else {
                        lastSubErr = errno;
                    }
                }
                if (subOk > 0) {
                    activeUrbs = prof.urbs;
                    activePkts = prof.pkts;
                    effPkt = tryPkt;
                    break;
                }
                errs += std::to_string(idx) + ":" + std::to_string(lastSubErr) + " ";
            }
            if (!errs.empty() && subOk == 0) {
                // Last-resort check: some vendor Android 11 kernels accept BULK URB on high-bw endpoint
                std::vector<uint8_t> testBuf(4096, 0);
                usbdevfs_bulktransfer bt{};
                bt.ep = static_cast<unsigned int>(epAddr);
                bt.len = static_cast<unsigned int>(testBuf.size());
                bt.timeout = 150;
                bt.data = testBuf.data();
                int br = ioctl(fd, USBDEVFS_BULK, &bt);
                int bErr = (br < 0) ? errno : 0;
                report("errs=" + errs + " bulkFallback=" + std::to_string(br) + "(e=" + std::to_string(bErr) + ")");
                report("HW limit: tablet USB host rejects 3072B/uframe ISO (alt=1 max=5120)");
            }
            const int NUM_URBS = activeUrbs;
            maxPacketSize = effPkt;
            report("ISO subOk=" + std::to_string(subOk) + "/" + std::to_string(NUM_URBS) +
                   " pkts=" + std::to_string(activePkts) +
                   " err=" + std::to_string(lastSubErr) + " effPkt=" + std::to_string(effPkt));

            report("ISO submit alt=" + std::to_string(altSetting) + " ep=" + std::to_string(epAddr) + " pkt=" + std::to_string(maxPacketSize));

            if (subOk == 0) {
                g_uvc_running = false;
            }
            if (subOk == 0) {
                g_uvc_running = false;
            }
            int loops = 0;
            int badStat = 0;
            while (g_uvc_running) {
                loops++;
                if (loops == 500 || loops == 2000) {
                    report("ISO poll=" + std::to_string(loops) + " okPkt=" + std::to_string(pktCount) +
                           " bad=" + std::to_string(badStat) + " frames=" + std::to_string(frameCount));
                }
                usbdevfs_urb* reaped = nullptr;
                int r = ioctl(fd, USBDEVFS_REAPURBNDELAY, &reaped);
                if (r < 0 || !reaped) {
                    usleep(1000);
                    continue;
                }
                const auto* base = static_cast<const uint8_t*>(reaped->buffer);
                for (int p = 0; p < reaped->number_of_packets; ++p) {
                    int act = static_cast<int>(reaped->iso_frame_desc[p].actual_length);
                    if (reaped->iso_frame_desc[p].status == 0 && act > 2) {
                        pktCount++;
                        appendUvcPayload(base + p * maxPacketSize, act, lastFid, frame, deliver);
                    } else if (reaped->iso_frame_desc[p].status != 0) {
                        badStat++;
                    }
                }
                if (g_uvc_running) {
                    ioctl(fd, USBDEVFS_SUBMITURB, reaped);
                }
            }

            for (int i = 0; i < NUM_URBS; ++i) {
                auto* u = reinterpret_cast<usbdevfs_urb*>(urbStorage[i].data());
                ioctl(fd, USBDEVFS_DISCARDURB, u);
            }
        } else {
            std::vector<uint8_t> buf(16384);
            usbdevfs_bulktransfer bt{};
            bt.ep = static_cast<unsigned int>(epAddr);
            bt.len = static_cast<unsigned int>(buf.size());
            bt.timeout = 250;
            bt.data = buf.data();
            report("BULK started ep=0x" + std::to_string(epAddr));
            while (g_uvc_running) {
                int n = ioctl(fd, USBDEVFS_BULK, &bt);
                if (n > 2) {
                    pktCount++;
                    appendUvcPayload(buf.data(), n, lastFid, frame, deliver);
                }
            }
        }

        usbdevfs_setinterface resetIf{};
        resetIf.interface = static_cast<unsigned int>(ifaceNum);
        resetIf.altsetting = 0;
        ioctl(fd, USBDEVFS_SETINTERFACE, &resetIf);
        ioctl(fd, USBDEVFS_RELEASEINTERFACE, &iface);
        if (subOk == 0) {
            for (int k = 0; k <= 3; ++k) {
                usbdevfs_ioctl connDrv{};
                connDrv.ifno = k;
                connDrv.ioctl_code = USBDEVFS_CONNECT;
                connDrv.data = nullptr;
                ioctl(fd, USBDEVFS_IOCTL, &connDrv);
            }
            report("FALLBACK_CAMERA2");
        }

        tenv->DeleteGlobalRef(globalCb);
        vm->DetachCurrentThread();
    });
}

extern "C" JNIEXPORT jintArray JNICALL
Java_io_github_usbmicroscopecam_NativeBridge_decodeMjpegToRgba(
        JNIEnv* env, jclass, jbyteArray jpegBytes, jint length, jobject outBitmap) {
    std::lock_guard<std::mutex> lock(g_dec_mutex);
    if (!ensureDecoder() || !jpegBytes || length <= 0 || !outBitmap) return nullptr;

    std::vector<uint8_t> buf(static_cast<size_t>(length) + AV_INPUT_BUFFER_PADDING_SIZE, 0);
    env->GetByteArrayRegion(jpegBytes, 0, length, reinterpret_cast<jbyte*>(buf.data()));

    av_packet_unref(g_mjpeg_pkt);
    g_mjpeg_pkt->data = buf.data();
    g_mjpeg_pkt->size = length;

    if (avcodec_send_packet(g_mjpeg_ctx, g_mjpeg_pkt) < 0) return nullptr;
    if (avcodec_receive_frame(g_mjpeg_ctx, g_mjpeg_frame) < 0) return nullptr;

    AndroidBitmapInfo info{};
    if (AndroidBitmap_getInfo(env, outBitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return nullptr;
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return nullptr;

    void* pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, outBitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS) return nullptr;

    const int srcW = g_mjpeg_frame->width;
    const int srcH = g_mjpeg_frame->height;
    const int dstW = static_cast<int>(info.width);
    const int dstH = static_cast<int>(info.height);

    if (srcW != g_last_w || srcH != g_last_h || g_mjpeg_frame->format != g_last_fmt || !g_rgba_sws) {
        sws_freeContext(g_rgba_sws);
        g_rgba_sws = sws_getContext(
                srcW, srcH, static_cast<AVPixelFormat>(g_mjpeg_frame->format),
                dstW, dstH, AV_PIX_FMT_RGBA,
                SWS_FAST_BILINEAR, nullptr, nullptr, nullptr);
        if (g_rgba_sws) {
            int* inv = nullptr;
            int* tbl = nullptr;
            int srcRange = 1, dstRange = 1, bright = 0, contrast = 65536, sat = 65536;
            sws_getColorspaceDetails(g_rgba_sws, &inv, &srcRange, &tbl, &dstRange, &bright, &contrast, &sat);
            sws_setColorspaceDetails(g_rgba_sws, inv, 1, tbl, 1, bright, contrast, sat);
        }
        g_last_w = srcW;
        g_last_h = srcH;
        g_last_fmt = g_mjpeg_frame->format;
    }

    if (g_rgba_sws) {
        uint8_t* dstSlice[4] = { static_cast<uint8_t*>(pixels), nullptr, nullptr, nullptr };
        int dstStride[4] = { static_cast<int>(info.stride), 0, 0, 0 };
        sws_scale(g_rgba_sws, g_mjpeg_frame->data, g_mjpeg_frame->linesize, 0, srcH, dstSlice, dstStride);
    }

    AndroidBitmap_unlockPixels(env, outBitmap);

    jint dims[2] = { srcW, srcH };
    jintArray res = env->NewIntArray(2);
    env->SetIntArrayRegion(res, 0, 2, dims);
    return res;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_usbmicroscopecam_NativeBridge_startRecording(
        JNIEnv* env, jclass, jstring pathStr, jint width, jint height, jint fps) {
    std::lock_guard<std::mutex> lock(g_rec_mutex);
    if (g_rec_fmt) return JNI_FALSE;

    const char* path = env->GetStringUTFChars(pathStr, nullptr);
    std::string outPath(path);
    env->ReleaseStringUTFChars(pathStr, path);

    int evenW = (width / 2) * 2;
    int evenH = (height / 2) * 2;
    if (evenW < 64 || evenH < 64) return JNI_FALSE;

    if (avformat_alloc_output_context2(&g_rec_fmt, nullptr, "mp4", outPath.c_str()) < 0 || !g_rec_fmt) {
        return JNI_FALSE;
    }

    const AVCodec* enc = avcodec_find_encoder_by_name("libx264");
    if (!enc) enc = avcodec_find_encoder(AV_CODEC_ID_H264);
    if (!enc) enc = avcodec_find_encoder(AV_CODEC_ID_MPEG4);
    if (!enc) {
        avformat_free_context(g_rec_fmt);
        g_rec_fmt = nullptr;
        return JNI_FALSE;
    }

    g_rec_stream = avformat_new_stream(g_rec_fmt, enc);
    g_rec_ctx = avcodec_alloc_context3(enc);
    g_rec_ctx->width = evenW;
    g_rec_ctx->height = evenH;
    g_rec_ctx->time_base = AVRational{1, fps};
    g_rec_ctx->framerate = AVRational{fps, 1};
    g_rec_ctx->pix_fmt = AV_PIX_FMT_YUV420P;
    g_rec_ctx->bit_rate = 6000000;
    g_rec_ctx->gop_size = fps;
    if (enc->id == AV_CODEC_ID_H264) {
        av_opt_set(g_rec_ctx->priv_data, "preset", "ultrafast", 0);
        av_opt_set(g_rec_ctx->priv_data, "tune", "zerolatency", 0);
    }
    if (g_rec_fmt->oformat->flags & AVFMT_GLOBALHEADER) {
        g_rec_ctx->flags |= AV_CODEC_FLAG_GLOBAL_HEADER;
    }

    if (avcodec_open2(g_rec_ctx, enc, nullptr) < 0 ||
        avcodec_parameters_from_context(g_rec_stream->codecpar, g_rec_ctx) < 0 ||
        avio_open(&g_rec_fmt->pb, outPath.c_str(), AVIO_FLAG_WRITE) < 0 ||
        avformat_write_header(g_rec_fmt, nullptr) < 0) {
        if (g_rec_fmt && g_rec_fmt->pb) avio_closep(&g_rec_fmt->pb);
        avcodec_free_context(&g_rec_ctx);
        avformat_free_context(g_rec_fmt);
        g_rec_fmt = nullptr;
        return JNI_FALSE;
    }

    g_rec_yuv = av_frame_alloc();
    g_rec_yuv->format = AV_PIX_FMT_YUV420P;
    g_rec_yuv->width = evenW;
    g_rec_yuv->height = evenH;
    av_frame_get_buffer(g_rec_yuv, 32);
    g_rec_pkt = av_packet_alloc();
    g_rec_sws = sws_getContext(evenW, evenH, AV_PIX_FMT_RGBA,
                               evenW, evenH, AV_PIX_FMT_YUV420P,
                               SWS_FAST_BILINEAR, nullptr, nullptr, nullptr);
    g_rec_w = evenW;
    g_rec_h = evenH;
    g_rec_pts = 0;
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_usbmicroscopecam_NativeBridge_writeRecordedBitmap(
        JNIEnv* env, jclass, jobject rgbaBitmap) {
    std::lock_guard<std::mutex> lock(g_rec_mutex);
    if (!g_rec_fmt || !rgbaBitmap) return;

    AndroidBitmapInfo info{};
    if (AndroidBitmap_getInfo(env, rgbaBitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return;
    void* pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, rgbaBitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS) return;

    av_frame_make_writable(g_rec_yuv);
    const uint8_t* srcSlice[4] = { static_cast<const uint8_t*>(pixels), nullptr, nullptr, nullptr };
    int srcStride[4] = { static_cast<int>(info.stride), 0, 0, 0 };
    sws_scale(g_rec_sws, srcSlice, srcStride, 0, g_rec_h, g_rec_yuv->data, g_rec_yuv->linesize);
    AndroidBitmap_unlockPixels(env, rgbaBitmap);

    g_rec_yuv->pts = g_rec_pts++;
    if (avcodec_send_frame(g_rec_ctx, g_rec_yuv) >= 0) {
        while (avcodec_receive_packet(g_rec_ctx, g_rec_pkt) == 0) {
            av_packet_rescale_ts(g_rec_pkt, g_rec_ctx->time_base, g_rec_stream->time_base);
            g_rec_pkt->stream_index = g_rec_stream->index;
            av_interleaved_write_frame(g_rec_fmt, g_rec_pkt);
            av_packet_unref(g_rec_pkt);
        }
    }
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_usbmicroscopecam_NativeBridge_stopRecording(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lock(g_rec_mutex);
    if (!g_rec_fmt) return;

    avcodec_send_frame(g_rec_ctx, nullptr);
    while (avcodec_receive_packet(g_rec_ctx, g_rec_pkt) == 0) {
        av_packet_rescale_ts(g_rec_pkt, g_rec_ctx->time_base, g_rec_stream->time_base);
        g_rec_pkt->stream_index = g_rec_stream->index;
        av_interleaved_write_frame(g_rec_fmt, g_rec_pkt);
        av_packet_unref(g_rec_pkt);
    }
    av_write_trailer(g_rec_fmt);
    avio_closep(&g_rec_fmt->pb);
    sws_freeContext(g_rec_sws);
    g_rec_sws = nullptr;
    av_packet_free(&g_rec_pkt);
    av_frame_free(&g_rec_yuv);
    avcodec_free_context(&g_rec_ctx);
    avformat_free_context(g_rec_fmt);
    g_rec_fmt = nullptr;
}
