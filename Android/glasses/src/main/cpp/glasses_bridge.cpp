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
int xr_set_display_mode(XrTracker *t, unsigned char mode);
int xr_predict(XrTracker *t, float w, float x, float y, float z, float dt_seconds,
               float *out);
int xr_angular_rate(XrTracker *t, float *out);

// Mesh projections, from the file's own sv3d/proj box.
typedef struct XrMesh XrMesh;
XrMesh *xr_mesh_parse(const unsigned char *data, size_t len);
int xr_mesh_count(const XrMesh *p);
int xr_mesh_submesh_count(const XrMesh *p, int mesh);
int xr_mesh_submesh_info(const XrMesh *p, int mesh, int submesh, int *out);
int xr_mesh_copy(const XrMesh *p, int mesh, int submesh, float *out, size_t cap);
void xr_mesh_free(XrMesh *p);

// Panorama geometry and camera maths, from the crate's `render` feature.
unsigned int xr_pano_vertex_count(unsigned int rings, unsigned int sectors);
unsigned int xr_pano_index_count(unsigned int rings, unsigned int sectors);
int xr_pano_mesh(unsigned int rings, unsigned int sectors, float radius,
                 unsigned int projection, float *out, size_t cap_floats);
int xr_pano_indices(unsigned int rings, unsigned int sectors, unsigned short *out, size_t cap);
int xr_pano_uv(unsigned int layout, int eye, float *out);
int xr_pano_mvp(float w, float x, float y, float z, float fov_y_deg, float aspect,
                float eye_offset, float *out);
unsigned int xr_screen_vertex_count(unsigned int segments);
int xr_screen_mesh(unsigned int segments, float distance, float width_deg, float aspect,
                   float curvature, float *out, size_t cap_floats);
float xr_pano_fov_for_zoom(float zoom);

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
    const int mode = xr_display_mode(t);
    BRIDGE_LOG(ANDROID_LOG_INFO,
               "openImu: tracker up, firmware='%s' brightness=%d displayMode=0x%02X",
               reinterpret_cast<const char *>(fw), xr_brightness(t), mode);

    // The panel can end up in a mode the host cannot use — pressing the physical
    // 2D/3D button cycles through the low-resolution EDID entries as well, and
    // Android then settles on 640x480 with no way back from its side. Nudge it
    // home. Known-good modes are left alone, including the 3D ones.
    switch (mode) {
        case 0x31: case 0x32: case 0x33: case 0x34: case 0x35:
        case 0x41: case 0x42: case 0x43: case 0x44: case 0x45:
            break;
        default:
            BRIDGE_LOG(ANDROID_LOG_WARN,
                       "display mode 0x%02X is not one this host can drive — "
                       "restoring 1920x1080", mode);
            xr_set_display_mode(t, 0x31);
            break;
    }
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

/// Switches the panel: 0x31 = 1920x1080 2D, 0x32 = 3840x1080 side-by-side 3D.
/// The video link renegotiates, so the display drops out briefly.
JNIEXPORT jint JNICALL
Java_com_uxspace_glasses_NativeGlasses_setDisplayMode(JNIEnv *, jobject, jint mode) {
    XrTracker *t = g.tracker.load(std::memory_order_acquire);
    if (t == nullptr) {
        return -1;
    }
    BRIDGE_LOG(ANDROID_LOG_INFO, "setDisplayMode(0x%02X)", mode);
    return xr_set_display_mode(t, static_cast<unsigned char>(mode));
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

// ---- Panorama ---------------------------------------------------------------
//
// Every one of these writes into a direct java.nio buffer. GetDirectBufferAddress
// hands back the same memory the GL driver will read, so the mesh goes from Rust
// to glBufferData without a copy and the per-frame matrix costs one JNI call and
// sixteen stores. Passing a jfloatArray instead would add a copy in each
// direction, per frame, for the matrix.

/// Writes an inside-out sphere as interleaved [x, y, z, u, v] into a direct
/// FloatBuffer. Returns the vertex count, or -1 if the buffer is too small.
JNIEXPORT jint JNICALL
Java_com_uxspace_glasses_NativeGlasses_panoMesh(
        JNIEnv *env, jobject, jint rings, jint sectors, jfloat radius, jint projection,
        jobject out) {
    if (out == nullptr) {
        return -1;
    }
    auto *ptr = static_cast<float *>(env->GetDirectBufferAddress(out));
    const jlong cap = env->GetDirectBufferCapacity(out);
    if (ptr == nullptr || cap <= 0) {
        BRIDGE_LOG(ANDROID_LOG_ERROR, "panoMesh: buffer is not direct");
        return -1;
    }
    return xr_pano_mesh(static_cast<unsigned int>(rings), static_cast<unsigned int>(sectors),
                        radius, static_cast<unsigned int>(projection), ptr,
                        static_cast<size_t>(cap) / sizeof(float));
}

/// Writes the matching triangle indices into a direct ShortBuffer. Returns the
/// index count, or -1.
JNIEXPORT jint JNICALL
Java_com_uxspace_glasses_NativeGlasses_panoIndices(
        JNIEnv *env, jobject, jint rings, jint sectors, jobject out) {
    if (out == nullptr) {
        return -1;
    }
    auto *ptr = static_cast<unsigned short *>(env->GetDirectBufferAddress(out));
    const jlong cap = env->GetDirectBufferCapacity(out);
    if (ptr == nullptr || cap <= 0) {
        BRIDGE_LOG(ANDROID_LOG_ERROR, "panoIndices: buffer is not direct");
        return -1;
    }
    return xr_pano_indices(static_cast<unsigned int>(rings), static_cast<unsigned int>(sectors),
                           ptr, static_cast<size_t>(cap) / sizeof(unsigned short));
}

JNIEXPORT jint JNICALL
Java_com_uxspace_glasses_NativeGlasses_panoVertexCount(JNIEnv *, jobject, jint rings,
                                                       jint sectors) {
    return static_cast<jint>(
            xr_pano_vertex_count(static_cast<unsigned int>(rings),
                                 static_cast<unsigned int>(sectors)));
}

JNIEXPORT jint JNICALL
Java_com_uxspace_glasses_NativeGlasses_panoIndexCount(JNIEnv *, jobject, jint rings,
                                                      jint sectors) {
    return static_cast<jint>(
            xr_pano_index_count(static_cast<unsigned int>(rings),
                                static_cast<unsigned int>(sectors)));
}

/// Writes [u_scale, u_offset, v_scale, v_offset] for one eye's half of a stereo
/// frame. `layout`: 0 mono, 1 over-under, 2 side-by-side. `eye`: 0 left, 1 right.
JNIEXPORT jint JNICALL
Java_com_uxspace_glasses_NativeGlasses_panoUvWindow(
        JNIEnv *env, jobject, jint layout, jint eye, jfloatArray out) {
    if (out == nullptr || env->GetArrayLength(out) < 4) {
        return -1;
    }
    float w[4];
    if (xr_pano_uv(static_cast<unsigned int>(layout), eye, w) != 0) {
        return -1;
    }
    env->SetFloatArrayRegion(out, 0, 4, w);
    return 0;
}

/// Writes the panorama view-projection into a direct FloatBuffer, ready for
/// glUniformMatrix4fv. Both eyes share the matrix — stereo 360 depth lives in
/// the texture, not in a camera offset.
///
/// The head orientation is passed in rather than read back from the tracker, so
/// the panorama and everything drawn over it come from the same sample.
JNIEXPORT jint JNICALL
Java_com_uxspace_glasses_NativeGlasses_panoViewProjection(
        JNIEnv *env, jobject, jfloat w, jfloat x, jfloat y, jfloat z, jfloat fovYDegrees,
        jfloat aspect, jfloat eyeOffset, jobject out) {
    if (out == nullptr) {
        return -1;
    }
    auto *ptr = static_cast<float *>(env->GetDirectBufferAddress(out));
    const jlong cap = env->GetDirectBufferCapacity(out);
    if (ptr == nullptr || cap < static_cast<jlong>(16 * sizeof(float))) {
        return -1;
    }
    return xr_pano_mvp(w, x, y, z, fovYDegrees, aspect, eyeOffset, ptr);
}

/// The vertical field of view a zoom factor corresponds to. Pure maths, no
/// device needed.
JNIEXPORT jfloat JNICALL
Java_com_uxspace_glasses_NativeGlasses_panoFovForZoom(JNIEnv *, jobject, jfloat zoom) {
    return xr_pano_fov_for_zoom(zoom);
}

/// Extrapolates an orientation forward by dtSeconds at the head's current
/// angular rate. Writes [w, x, y, z] into `out`; returns 0 on success.
JNIEXPORT jint JNICALL
Java_com_uxspace_glasses_NativeGlasses_predict(
        JNIEnv *env, jobject, jfloat w, jfloat x, jfloat y, jfloat z, jfloat dtSeconds,
        jfloatArray out) {
    XrTracker *t = g.tracker.load(std::memory_order_acquire);
    if (t == nullptr || out == nullptr || env->GetArrayLength(out) < 4) {
        return -1;
    }
    float q[4];
    if (xr_predict(t, w, x, y, z, dtSeconds, q) != 0) {
        return -1;
    }
    env->SetFloatArrayRegion(out, 0, 4, q);
    return 0;
}

/// The head's current angular rate in radians per second, body frame, as
/// [x, y, z]. Zero when nothing is tracking.
JNIEXPORT jint JNICALL
Java_com_uxspace_glasses_NativeGlasses_getAngularRate(JNIEnv *env, jobject, jfloatArray out) {
    XrTracker *t = g.tracker.load(std::memory_order_acquire);
    if (t == nullptr || out == nullptr || env->GetArrayLength(out) < 3) {
        return -1;
    }
    float rate[3];
    if (xr_angular_rate(t, rate) != 0) {
        return -1;
    }
    env->SetFloatArrayRegion(out, 0, 3, rate);
    return 0;
}

// ---- Mesh projections -------------------------------------------------------
//
// The handle is passed to Kotlin as a jlong. It lives from meshParse to
// meshFree, which bracket a single upload on the GL thread.

/// Parses a `proj` box. Returns a handle, or 0 if there is no mesh in it.
JNIEXPORT jlong JNICALL
Java_com_uxspace_glasses_NativeGlasses_meshParse(JNIEnv *env, jobject, jbyteArray data) {
    if (data == nullptr) {
        return 0;
    }
    const jsize len = env->GetArrayLength(data);
    if (len <= 0) {
        return 0;
    }
    jbyte *bytes = env->GetByteArrayElements(data, nullptr);
    if (bytes == nullptr) {
        return 0;
    }
    XrMesh *mesh = xr_mesh_parse(reinterpret_cast<const unsigned char *>(bytes),
                                 static_cast<size_t>(len));
    env->ReleaseByteArrayElements(data, bytes, JNI_ABORT);
    BRIDGE_LOG(ANDROID_LOG_INFO, "meshParse: %d bytes -> %s", len, mesh ? "mesh" : "no mesh");
    return reinterpret_cast<jlong>(mesh);
}

JNIEXPORT jint JNICALL
Java_com_uxspace_glasses_NativeGlasses_meshCount(JNIEnv *, jobject, jlong handle) {
    return xr_mesh_count(reinterpret_cast<const XrMesh *>(handle));
}

JNIEXPORT jint JNICALL
Java_com_uxspace_glasses_NativeGlasses_meshSubmeshCount(JNIEnv *, jobject, jlong handle,
                                                        jint mesh) {
    return xr_mesh_submesh_count(reinterpret_cast<const XrMesh *>(handle), mesh);
}

/// Writes [drawMode, vertexCount, textureId].
JNIEXPORT jint JNICALL
Java_com_uxspace_glasses_NativeGlasses_meshSubmeshInfo(
        JNIEnv *env, jobject, jlong handle, jint mesh, jint submesh, jintArray out) {
    if (out == nullptr || env->GetArrayLength(out) < 3) {
        return -1;
    }
    int info[3];
    if (xr_mesh_submesh_info(reinterpret_cast<const XrMesh *>(handle), mesh, submesh, info) != 0) {
        return -1;
    }
    env->SetIntArrayRegion(out, 0, 3, info);
    return 0;
}

/// Copies one sub-mesh as interleaved [x, y, z, u, v] into a direct buffer.
JNIEXPORT jint JNICALL
Java_com_uxspace_glasses_NativeGlasses_meshCopy(
        JNIEnv *env, jobject, jlong handle, jint mesh, jint submesh, jobject out) {
    if (out == nullptr) {
        return -1;
    }
    auto *ptr = static_cast<float *>(env->GetDirectBufferAddress(out));
    const jlong cap = env->GetDirectBufferCapacity(out);
    if (ptr == nullptr || cap <= 0) {
        return -1;
    }
    return xr_mesh_copy(reinterpret_cast<const XrMesh *>(handle), mesh, submesh, ptr,
                        static_cast<size_t>(cap) / sizeof(float));
}

JNIEXPORT void JNICALL
Java_com_uxspace_glasses_NativeGlasses_meshFree(JNIEnv *, jobject, jlong handle) {
    xr_mesh_free(reinterpret_cast<XrMesh *>(handle));
}

/// Writes a screen standing in the room into a direct FloatBuffer, as an
/// interleaved [x, y, z, u, v] triangle strip. Returns the vertex count, or -1.
JNIEXPORT jint JNICALL
Java_com_uxspace_glasses_NativeGlasses_screenMesh(
        JNIEnv *env, jobject, jint segments, jfloat distance, jfloat widthDegrees, jfloat aspect,
        jfloat curvature, jobject out) {
    if (out == nullptr) {
        return -1;
    }
    auto *ptr = static_cast<float *>(env->GetDirectBufferAddress(out));
    const jlong cap = env->GetDirectBufferCapacity(out);
    if (ptr == nullptr || cap <= 0) {
        return -1;
    }
    return xr_screen_mesh(static_cast<unsigned int>(segments), distance, widthDegrees, aspect,
                          curvature, ptr, static_cast<size_t>(cap) / sizeof(float));
}

JNIEXPORT jint JNICALL
Java_com_uxspace_glasses_NativeGlasses_screenVertexCount(JNIEnv *, jobject, jint segments) {
    return static_cast<jint>(xr_screen_vertex_count(static_cast<unsigned int>(segments)));
}

/// The display mode the glasses reported when the session opened, or -1.
///
/// Read once, at open time, because the reader thread owns the transport from
/// then on. Enough to know which state the panel came back in after a restart,
/// which is the thing that cannot be inferred from the display: mid-negotiation
/// it is whatever it happens to be.
JNIEXPORT jint JNICALL
Java_com_uxspace_glasses_NativeGlasses_getDisplayMode(JNIEnv *, jobject) {
    XrTracker *t = g.tracker.load(std::memory_order_acquire);
    return t == nullptr ? -1 : xr_display_mode(t);
}

} // extern "C"
