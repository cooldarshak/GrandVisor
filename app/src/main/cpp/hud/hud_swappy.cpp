// Proof-only bridge: one owner thread and one clear HUD window.
// AndroidX AGDK Frame Pacing 2.1.3 (Apache-2.0).
#include <jni.h>
#include <EGL/egl.h>
#include <android/native_window_jni.h>
#include <swappy/swappyGL.h>
#include <swappy/swappyGL_extra.h>
#include <thread>
#include <mutex>
#include <type_traits>
static_assert(std::is_same_v<decltype(SwappyGL_init((JNIEnv*)nullptr,(jobject)nullptr)),bool>);
static_assert(std::is_same_v<decltype(SwappyGL_setWindow((ANativeWindow*)nullptr)),bool>);
static_assert(std::is_same_v<decltype(SwappyGL_swap(EGL_NO_DISPLAY,EGL_NO_SURFACE)),bool>);
namespace {
enum class State { Idle, Opening, Active, Retiring };
State state = State::Idle;
ANativeWindow* window = nullptr;
std::thread::id owner;
EGLContext context = EGL_NO_CONTEXT;
EGLDisplay display = EGL_NO_DISPLAY;
EGLSurface drawable = EGL_NO_SURFACE;
std::mutex guard;
void resetLocked() {
    window=nullptr; owner={}; context=EGL_NO_CONTEXT;display=EGL_NO_DISPLAY;
    drawable=EGL_NO_SURFACE;state=State::Idle;
}
}
extern "C" JNIEXPORT jboolean JNICALL
Java_app_grandvisor_HudSwappy_nativeOpen(JNIEnv* env,jclass,jobject activity,jobject surface) {
    auto ctx=eglGetCurrentContext();
    auto dpy=eglGetCurrentDisplay();
    auto draw=eglGetCurrentSurface(EGL_DRAW);
    if(!activity||!surface||ctx==EGL_NO_CONTEXT||dpy==EGL_NO_DISPLAY||draw==EGL_NO_SURFACE)
        return JNI_FALSE;
    {
        std::lock_guard<std::mutex> lock(guard);
        if(state!=State::Idle)return JNI_FALSE;
        state=State::Opening;owner=std::this_thread::get_id();
    }
    auto* target=ANativeWindow_fromSurface(env,surface);
    bool initialized=false;
    bool enabled=false;
    if(target&&!env->ExceptionCheck()){
        initialized=SwappyGL_init(env,activity);
        if(initialized&&!env->ExceptionCheck()&&SwappyGL_isEnabled())
            enabled=SwappyGL_setWindow(target);
    }
    if(!enabled||env->ExceptionCheck()){
        // A partially initialized Swappy instance must not outlive its window.
        // Destruction must not hold our admission mutex.
        if(initialized)SwappyGL_destroy();
        if(target)ANativeWindow_release(target);
        std::lock_guard<std::mutex> lock(guard);
        resetLocked();
        return JNI_FALSE;
    }
    SwappyGL_setUseAffinity(false);
    SwappyGL_setAutoSwapInterval(false);
    SwappyGL_setSwapIntervalNS(16666667ULL);
    SwappyGL_setFenceTimeoutNS(50000000ULL);
    {
        std::lock_guard<std::mutex> lock(guard);
        window=target;context=ctx;display=dpy;drawable=draw;state=State::Active;
    }
    return JNI_TRUE;
}
extern "C" JNIEXPORT jboolean JNICALL
Java_app_grandvisor_HudSwappy_nativeSwap(JNIEnv*,jclass) {
    EGLDisplay dpy;
    EGLSurface draw;
    {
        std::lock_guard<std::mutex> lock(guard);
        if(state!=State::Active||!window||owner!=std::this_thread::get_id()||
            context!=eglGetCurrentContext()||display!=eglGetCurrentDisplay()||
            drawable!=eglGetCurrentSurface(EGL_DRAW))return JNI_FALSE;
        dpy=display;draw=drawable;
    }
    // Only the same render thread may close. A potentially waiting swap
    // must not block other owners from receiving a quick admission refusal.
    return SwappyGL_swap(dpy,draw)?JNI_TRUE:JNI_FALSE;
}
extern "C" JNIEXPORT jboolean JNICALL
Java_app_grandvisor_HudSwappy_nativeClose(JNIEnv*,jclass) {
    ANativeWindow* target;
    {
        std::lock_guard<std::mutex> lock(guard);
        if(state!=State::Active||!window||owner!=std::this_thread::get_id())return JNI_FALSE;
        state=State::Retiring;target=window;
    }
    SwappyGL_destroy();
    ANativeWindow_release(target);
    {
        std::lock_guard<std::mutex> lock(guard);
        resetLocked();
    }
    return JNI_TRUE;
}
