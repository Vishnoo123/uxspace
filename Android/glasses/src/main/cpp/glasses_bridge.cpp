// JNI bridge between UxSpace and the open viture-v2 driver.
//
// This replaces the bridge to VITURE's proprietary libglasses.so. The Kotlin
// side (NativeGlasses, HeadTracking, everything above them) is untouched — only
// what sits under it changed, from a closed binary to a Rust driver that speaks
// the Gen2 wire protocol directly.
//
// What that buys: no developer-access request, no vendored .so, and the driver
// works on any device whose product id speaks protocol V2.
//
// What it does not cover: Carina (VIO / 6DOF, i.e. Luma Ultra). Those entry
// points stay present so the Kotlin side keeps linking, but they report "not
// supported". Gen2 devices such as the Pro 2 do not have native DOF anyway —
// the device itself reports that, and the driver confirms it.

#include <android/log.h>
#include <jni.h>

#include <atomic>
#include <cstring>

extern "C" {

// ---- viture-v2 C ABI -------------------------------------------------------

typedef struct XrTracker XrTracker;

typedef struct {
    float head_q[4];
    float predicted_q[4];
    float cursor_x;
    float cursor_y;
    uint32_t cursor_valid;
    uint64_t head_samples;
    uint64_t phone_samples;
} XrState;

XrTracker *xr_open(int fd, unsigned int rate_hz);
void xr_close(XrTracker *t);
void xr_set_phone_quat(XrTracker *t, float w, float x, float y, float z);
void xr_recentre(XrTracker *t);
void xr_set_lookahead_ms(XrTracker *t, float ms);
void xr_set_distance(XrTracker *t, float distance);
int xr_state(XrTracker *t, XrState *out);
int xr_pose7(XrTracker *t, float *out);
int xr_pose_fresh(XrTracker *t);
int xr_brightness(XrTracker *t);
int xr_volume(XrTracker *t);
int xr_display_mode(XrTracker *t);
int xr_firmware(XrTracker *t, unsigned char *out, size_t cap);
int xr_diag(XrTracker *t, long long *out);

} // extern "C"

namespace {

/// Everything the bridge remembers between calls. `create` only records the
/// descriptor; the device is opened in `openImu`, which is where the Kotlin
/// lifecycle actually wants the stream to start.
struct Bridge {
    std::atomic<XrTracker *> tracker{nullptr};
    int fd = -1;
    int pid = 0;
    /// Pose reporting rate. Pose tops out at 240 Hz on Gen2 hardware.
    unsigned int rate_hz = 120;
};

Bridge g;

jfloatArray make_pose_array(JNIEnv *env, const float *values) {
    jfloatArray arr = env->NewFloatArray(7);
    if (arr != nullptr) {
        env->SetFloatArrayRegion(arr, 0, 7, values);
    }
    return arr;
}

#define BRIDGE_LOG(level, ...) \
    __android_log_print(level, "UxSpace/Bridge", __VA_ARGS__)

} // namespace

extern "C" {

JNIEXPORT jstring JNICALL
Java_com_uxspace_glasses_NativeGlasses_getVersion(JNIEnv *env, jobject) {
    unsigned char buf[64] = {0};
    XrTracker *t = g.tracker.load(std::memory_order_acquire);
    if (t != nullptr && xr_firmware(t, buf, sizeof(buf)) > 0) {
        return env->NewStringUTF(reinterpret_cast<const char *>(buf));
    }
    return env->NewStringUTF("viture-v2 (open driver)");
}

// ---- Lifecycle -------------------------------------------------------------

JNIEXPORT jboolean JNICALL
Java_com_uxspace_glasses_NativeGlasses_create(JNIEnv *, jobject, jint pid, jint fd) {
    if (fd < 0) {
        return JNI_FALSE;
    }
    g.fd = fd;
    g.pid = pid;
    return JNI_TRUE;
}

JNIEXPORT jint JNICALL
Java_com_uxspace_glasses_NativeGlasses_getDeviceType(JNIEnv *, jobject) {
    // -1 marks Gen1/Gen2 hardware; 2 would be Carina, which this bridge does
    // not serve.
    return -1;
}

JNIEXPORT jint JNICALL
Java_com_uxspace_glasses_NativeGlasses_registerStateCallback(JNIEnv *, jobject) {
    // Brightness and volume are read once when the device opens; there is no
    // asynchronous state channel to subscribe to yet.
    return 0;
}

JNIEXPORT jint JNICALL
Java_com_uxspace_glasses_NativeGlasses_initialize(JNIEnv *, jobject) {
    // The wire protocol has no handshake — a captured SDK session sends nothing
    // on the endpoint until the stream is switched on.
    return g.fd >= 0 ? 0 : -1;
}

JNIEXPORT jint JNICALL Java_com_uxspace_glasses_NativeGlasses_start(JNIEnv *, jobject) {
    return 0;
}

JNIEXPORT jint JNICALL Java_com_uxspace_glasses_NativeGlasses_stop(JNIEnv *, jobject) {
    return 0;
}

JNIEXPORT jint JNICALL Java_com_uxspace_glasses_NativeGlasses_shutdown(JNIEnv *, jobject) {
    return 0;
}

JNIEXPORT void JNICALL Java_com_uxspace_glasses_NativeGlasses_destroy(JNIEnv *, jobject) {
    XrTracker *t = g.tracker.exchange(nullptr, std::memory_order_acq_rel);
    if (t != nullptr) {
        xr_close(t);
    }
    g.fd = -1;
}

// ---- Gen1/Gen2 head tracking ----------------------------------------------

JNIEXPORT jint JNICALL Java_com_uxspace_glasses_NativeGlasses_openImu(JNIEnv *, jobject) {
    if (g.tracker.load(std::memory_order_acquire) != nullptr) {
        return 0; // already streaming
    }
    if (g.fd < 0) {
        return -1;
    }
    BRIDGE_LOG(ANDROID_LOG_INFO, "openImu: xr_open(fd=%d, %u Hz)", g.fd, g.rate_hz);
    XrTracker *t = xr_open(g.fd, g.rate_hz);
    if (t == nullptr) {
        BRIDGE_LOG(ANDROID_LOG_ERROR, "openImu: xr_open failed for fd=%d", g.fd);
        return -1;
    }
    unsigned char fw[64] = {0};
    xr_firmware(t, fw, sizeof(fw));
    BRIDGE_LOG(ANDROID_LOG_INFO, "openImu: tracker up, firmware='%s' brightness=%d",
               reinterpret_cast<const char *>(fw), xr_brightness(t));
    g.tracker.store(t, std::memory_order_release);
    return 0;
}

JNIEXPORT jint JNICALL Java_com_uxspace_glasses_NativeGlasses_closeImu(JNIEnv *, jobject) {
    XrTracker *t = g.tracker.exchange(nullptr, std::memory_order_acq_rel);
    if (t != nullptr) {
        xr_close(t);
    }
    return 0;
}

// ---- Native DOF ------------------------------------------------------------

JNIEXPORT jboolean JNICALL
Java_com_uxspace_glasses_NativeGlasses_isProductSupportNativeDof(JNIEnv *, jobject, jint) {
    // Gen2 glasses fuse nothing on board — the host does the tracking. The
    // vendor SDK answers the same for a Pro 2.
    return JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_uxspace_glasses_NativeGlasses_setupNativeDofDevice(JNIEnv *, jobject) {}

JNIEXPORT jint JNICALL
Java_com_uxspace_glasses_NativeGlasses_nativeRecenterDof(JNIEnv *, jobject) {
    XrTracker *t = g.tracker.load(std::memory_order_acquire);
    if (t == nullptr) {
        return -1;
    }
    xr_recentre(t);
    return 0;
}

// ---- Carina: present so linking succeeds, not supported --------------------

JNIEXPORT jint JNICALL
Java_com_uxspace_glasses_NativeGlasses_setDofTypeCarina(JNIEnv *, jobject, jboolean) {
    return -1;
}

JNIEXPORT void JNICALL
Java_com_uxspace_glasses_NativeGlasses_startCarinaPollThread(JNIEnv *, jobject) {}

JNIEXPORT void JNICALL
Java_com_uxspace_glasses_NativeGlasses_stopCarinaPollThread(JNIEnv *, jobject) {}

JNIEXPORT jboolean JNICALL
Java_com_uxspace_glasses_NativeGlasses_carinaStopForModeSwitch(JNIEnv *, jobject) {
    return JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_com_uxspace_glasses_NativeGlasses_resetOriginCarina(JNIEnv *, jobject) {
    return -1;
}

JNIEXPORT jint JNICALL
Java_com_uxspace_glasses_NativeGlasses_resetPoseCarina(JNIEnv *, jobject) {
    return -1;
}

// ---- Pose ------------------------------------------------------------------

JNIEXPORT jfloatArray JNICALL
Java_com_uxspace_glasses_NativeGlasses_getPose(JNIEnv *env, jobject) {
    float pose[7] = {0, 0, 0, 1, 0, 0, 0};
    XrTracker *t = g.tracker.load(std::memory_order_acquire);
    if (t != nullptr) {
        xr_pose7(t, pose);
    }
    return make_pose_array(env, pose);
}

JNIEXPORT jboolean JNICALL
Java_com_uxspace_glasses_NativeGlasses_isPoseFresh(JNIEnv *, jobject) {
    XrTracker *t = g.tracker.load(std::memory_order_acquire);
    if (t == nullptr) {
        return JNI_FALSE;
    }
    // Report the driver's own counters now and then. A pose stream that never
    // starts looks identical from Kotlin whether the reader thread died, the
    // device sent nothing, or every event landed in the "unknown" bucket.
    static std::atomic<int> ticks{0};
    if ((ticks.fetch_add(1, std::memory_order_relaxed) % 200) == 0) {
        long long d[5] = {0, 0, 0, 0, 0};
        if (xr_diag(t, d) == 0) {
            BRIDGE_LOG(ANDROID_LOG_INFO,
                       "diag: head=%lld phone=%lld readerAlive=%lld errno=%lld other=%lld",
                       d[0], d[1], d[2], d[3], d[4]);
        }
    }
    return xr_pose_fresh(t) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_com_uxspace_glasses_NativeGlasses_getPoseStatus(JNIEnv *, jobject) {
    return 0; // Carina-only notion of stability; always "stable" here.
}

// ---- Cached device state ---------------------------------------------------

JNIEXPORT jint JNICALL
Java_com_uxspace_glasses_NativeGlasses_getBrightness(JNIEnv *, jobject) {
    XrTracker *t = g.tracker.load(std::memory_order_acquire);
    return t != nullptr ? xr_brightness(t) : -1;
}

JNIEXPORT jint JNICALL
Java_com_uxspace_glasses_NativeGlasses_getVolume(JNIEnv *, jobject) {
    XrTracker *t = g.tracker.load(std::memory_order_acquire);
    return t != nullptr ? xr_volume(t) : -1;
}

JNIEXPORT jint JNICALL Java_com_uxspace_glasses_NativeGlasses_getFilm(JNIEnv *, jobject) {
    // Electrochromic film exists on the Luma models, not on the Pro 2. The
    // device answers "not supported" and sends no command at all.
    return -1;
}

// ---- Extras beyond the vendor bridge ---------------------------------------
//
// The phone as a pointer needs the phone's own orientation, which only the
// Android side can read. These are additions, so nothing in the existing Kotlin
// depends on them yet.

JNIEXPORT void JNICALL Java_com_uxspace_glasses_NativeGlasses_setPhoneQuat(
    JNIEnv *, jobject, jfloat w, jfloat x, jfloat y, jfloat z) {
    XrTracker *t = g.tracker.load(std::memory_order_acquire);
    if (t != nullptr) {
        xr_set_phone_quat(t, w, x, y, z);
    }
}

/// Returns [head w,x,y,z, predicted w,x,y,z, cursor x,y, cursorValid,
/// headSamples, phoneSamples] — one array so the render loop crosses JNI once.
JNIEXPORT jfloatArray JNICALL
Java_com_uxspace_glasses_NativeGlasses_getXrState(JNIEnv *env, jobject) {
    XrState s = {};
    XrTracker *t = g.tracker.load(std::memory_order_acquire);
    if (t != nullptr) {
        xr_state(t, &s);
    }
    float out[13] = {
        s.head_q[0],      s.head_q[1],      s.head_q[2],      s.head_q[3],
        s.predicted_q[0], s.predicted_q[1], s.predicted_q[2], s.predicted_q[3],
        s.cursor_x,       s.cursor_y,       static_cast<float>(s.cursor_valid),
        static_cast<float>(s.head_samples), static_cast<float>(s.phone_samples),
    };
    jfloatArray arr = env->NewFloatArray(13);
    if (arr != nullptr) {
        env->SetFloatArrayRegion(arr, 0, 13, out);
    }
    return arr;
}

/// Fills a caller-owned array instead of allocating one. The polling path runs
/// at the pose rate, so an allocation here is 120 objects a second landing in
/// the same heap the GL thread collects from.
///
/// Returns the number of floats written, or 0 when there is no tracker.
JNIEXPORT jint JNICALL
Java_com_uxspace_glasses_NativeGlasses_getXrStateInto(JNIEnv *env, jobject, jfloatArray out) {
    XrTracker *t = g.tracker.load(std::memory_order_acquire);
    if (t == nullptr || out == nullptr || env->GetArrayLength(out) < 13) {
        return 0;
    }
    XrState s = {};
    if (xr_state(t, &s) != 0) {
        return 0;
    }
    const float values[13] = {
        s.head_q[0],      s.head_q[1],      s.head_q[2],      s.head_q[3],
        s.predicted_q[0], s.predicted_q[1], s.predicted_q[2], s.predicted_q[3],
        s.cursor_x,       s.cursor_y,       static_cast<float>(s.cursor_valid),
        static_cast<float>(s.head_samples), static_cast<float>(s.phone_samples),
    };
    env->SetFloatArrayRegion(out, 0, 13, values);
    return 13;
}

JNIEXPORT void JNICALL
Java_com_uxspace_glasses_NativeGlasses_setLookaheadMs(JNIEnv *, jobject, jfloat ms) {
    XrTracker *t = g.tracker.load(std::memory_order_acquire);
    if (t != nullptr) {
        xr_set_lookahead_ms(t, ms);
    }
}

JNIEXPORT void JNICALL
Java_com_uxspace_glasses_NativeGlasses_setPointerDistance(JNIEnv *, jobject, jfloat d) {
    XrTracker *t = g.tracker.load(std::memory_order_acquire);
    if (t != nullptr) {
        xr_set_distance(t, d);
    }
}

} // extern "C"
