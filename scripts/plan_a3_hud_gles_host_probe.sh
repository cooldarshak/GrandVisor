#!/usr/bin/env bash
# Actual production Rust GLES JNI on a synthetic host EGL pbuffer.
# Requires host EGL/GLES2 libraries (e.g. Mesa software backend), JDK and Cargo.
# This is not Android display/device/performance proof.
set -euo pipefail
cd "$(dirname "$0")/.."
root="$PWD"; work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/src" "$work/classes"
native="$root/native/architecture-g"
cp "$native/src/hud_gl_jni.rs" "$native/src/jni_buffers.rs" "$native/src/a3_boundary_metrics.rs" "$work/src/"
cp "$native/Cargo.lock" "$work/"
sed 's/\[target\.\x27cfg(target_os = "android")\x27\.dependencies\]/[dependencies]/' "$native/Cargo.toml" > "$work/Cargo.toml"
printf 'mod hud_gl_jni;\nmod jni_buffers;\nmod a3_boundary_metrics;\nuse jni::{JNIEnv,objects::{JClass,JLongArray},sys::{jlong,jint}};\nuse std::panic::{catch_unwind,AssertUnwindSafe};\n' > "$work/src/lib.rs"
for symbol in nativeA3BoundaryProbeBegin nativeA3BoundaryProbeFinish; do
    printf '#[no_mangle]\n' >> "$work/src/lib.rs"
    sed -n "/^pub extern .* fn Java_app_grandvisor_tiled_NativeHotPath_$symbol(/,/^}/p" "$native/src/jni_bridge.rs" >> "$work/src/lib.rs"
done
sed '/^import androidx.annotation.Keep;/d; /^@Keep$/d' "$root/app/src/main/java/app/grandvisor/tiled/NativeHotPath.java" > "$work/NativeHotPath.java"
cat > "$work/NativeStitchingEngine.java" <<'JAVA'
package app.grandvisor.tiled;
final class NativeStitchingEngine {
    static void ensureLibraryLoaded(){System.loadLibrary("pitwall_g0");}
    static boolean isLibraryReady(){return true;}
}
JAVA
cat > "$work/Log.java" <<'JAVA'
package android.util;
public final class Log { public static int i(String tag,String text){return 0;} public static int w(String tag,String text){return 0;} }
JAVA
cat > "$work/Probe.java" <<'JAVA'
import app.grandvisor.tiled.NativeHotPath;
import java.nio.*;
import java.util.Arrays;
public final class Probe {
    private static native boolean open();
    private static native boolean close();
    private static native boolean read(byte[] out);
    static { System.loadLibrary("gv_hud_host_context"); }
    private static void check(boolean value){if(!value)throw new AssertionError();}
    private static byte[] image(){byte[] result=new byte[64*64*4];check(read(result));return result;}
    public static void main(String[] args){
        check(open());
        long owner=0;
        long probe=NativeHotPath.beginA3BoundaryProbe();check(probe>0);
        try{
            owner=NativeHotPath.createHudGl(64,64);check(owner>0);
            ByteBuffer packet=ByteBuffer.allocateDirect(1024*52).order(ByteOrder.LITTLE_ENDIAN);
            ByteBuffer pose=ByteBuffer.allocateDirect(1024*8).order(ByteOrder.LITTLE_ENDIAN);
            check(NativeHotPath.hudGlDrawPoses(owner,64,64,pose,1)==-1);
            int[] pixels=new int[16];Arrays.fill(pixels,0xffff0000);
            check(NativeHotPath.hudGlUploadTexture(owner,101,4,4,pixels));
            long[] firstMemory=NativeHotPath.hudGlMemorySnapshot();
            check(firstMemory!=null&&firstMemory[0]==1&&firstMemory[1]==1&&firstMemory[2]==64&&firstMemory[3]>0&&firstMemory[4]==196608);
            packet.putLong(0,101);packet.putInt(8,4);packet.putInt(12,4);
            packet.putFloat(16,4);packet.putFloat(20,4);packet.putFloat(24,1);packet.putFloat(28,1);
            packet.putFloat(32,0);packet.putFloat(36,0);packet.putFloat(40,0);
            packet.putFloat(44,64);packet.putFloat(48,64);
            check(NativeHotPath.hudGlDraw(owner,64,64,packet,1)==1);
            byte[] first=image();
            pose.putFloat(0,20);pose.putFloat(4,24);
            check(NativeHotPath.hudGlDrawPoses(owner,64,64,pose,1)==1);
            byte[] compact=image();
            check(!Arrays.equals(first,compact));
            int red=((64-1-25)*64+21)*4;
            check((compact[red]&255)==255&&(compact[red+3]&255)==255);
            packet.putFloat(16,20);packet.putFloat(20,24);
            check(NativeHotPath.hudGlDraw(owner,64,64,packet,1)==1);
            check(Arrays.equals(compact,image()));
            // Two independently filled lanes. Labels grow from the end and
            // must be read in insertion order without a Kotlin repack.
            for (int j=0;j<52;j++) packet.put(52+j,packet.get(j));
            packet.putFloat(52+16,37);packet.putFloat(52+20,38);
            check(NativeHotPath.hudGlDraw(owner,64,64,packet,2)>0);
            byte[] both=image();
            pose.putFloat(8192-8,37);pose.putFloat(8192-4,38);
            check(NativeHotPath.hudGlDrawLanes(owner,64,64,pose,2,1)>0);
            check(Arrays.equals(both,image()));
            check(NativeHotPath.hudGlDrawLanes(owner,64,64,pose,2,3)==-1);
            pose.putFloat(8192-8,Float.NaN);
            check(NativeHotPath.hudGlDrawLanes(owner,64,64,pose,2,1)==-1);
            check(Arrays.equals(both,image()));
            check(NativeHotPath.hudGlDraw(owner,64,64,packet,1)==1);
            System.out.println("A31_NATIVE_LEASED_LANES_PASS");
            pose.putFloat(0,Float.NaN);
            check(NativeHotPath.hudGlDrawPoses(owner,64,64,pose,1)==-1);
            check(Arrays.equals(compact,image()));
            int[] straight=new int[16];int[] premultiplied=new int[16];
            for(int i=0;i<16;i++){
                int a=i*17,r=255-i*9,g=i*15,b=127;
                straight[i]=(a<<24)|(r<<16)|(g<<8)|b;
                premultiplied[i]=(a<<24)|(((r*a+127)/255)<<16)|(((g*a+127)/255)<<8)|((b*a+127)/255);
            }
            check(NativeHotPath.hudGlUploadTexture(owner,102,4,4,premultiplied));
            check(NativeHotPath.hudGlUploadUnpremultipliedTexture(owner,103,4,4,straight));
            packet.putLong(0,102);check(NativeHotPath.hudGlDraw(owner,64,64,packet,1)==1);
            byte[] oldUpload=image();
            packet.putLong(0,103);check(NativeHotPath.hudGlDraw(owner,64,64,packet,1)==1);
            check(Arrays.equals(oldUpload,image()));
            System.out.println("A3_HUD_GLYPH_UPLOAD_HOST_JNI_PASS pixels=16384 premultiplied=EXACT kotlin_pixel_conversion_loops=0");
            check(NativeHotPath.hudGlTrim(owner));
            long[] trimmed=NativeHotPath.hudGlMemorySnapshot();
            check(trimmed!=null&&trimmed[0]==1&&trimmed[1]==0&&trimmed[2]==0&&trimmed[3]==firstMemory[3]);
            pose.putFloat(0,20);
            check(NativeHotPath.hudGlDrawPoses(owner,64,64,pose,1)==-1);
            long[] receipt=NativeHotPath.finishA3BoundaryProbe(probe);check(receipt!=null&&receipt.length==82&&receipt[1]==0);
            // Fill the LRU, replace the first texture with different pixels, then
            // read the replacement back from GLES and check the retired ID.
            for (int id=200;id<328;id++) check(NativeHotPath.hudGlUploadTexture(owner,id,4,4,pixels));
            check(NativeHotPath.hudGlUploadTexture(owner,328,4,4,premultiplied));
            packet.putLong(0,328);check(NativeHotPath.hudGlDraw(owner,64,64,packet,1)==1);
            check(Arrays.equals(oldUpload,image()));
            packet.putLong(0,200);check(NativeHotPath.hudGlDraw(owner,64,64,packet,1)==-1);
            System.out.println("A26_HUD_TEXTURE_REUSE_PASS replacement=EXACT retired=REJECTED");
            check(NativeHotPath.destroyHudGl(owner));owner=0;
            check(Arrays.equals(NativeHotPath.hudGlMemorySnapshot(),new long[5]));
            System.out.println("A3_HUD_MEMORY_HOST_JNI_PASS resident_texture_bytes=EXACT VBO_LOGICAL=196608 trim=ZERO_TEXTURES retirement=ZERO_OWNERS");
            // A solo map and combined map/tower use the same retained renderer.
            // Repeated assets are legal. An unchanged frame must leave the VBO alone.
            for(int n : new int[]{2,4}){
                long handle=NativeHotPath.createHudGl(64,64);check(handle>0);
                try{
                    int[] redGlyph=new int[16],greenGlyph=new int[16];
                    Arrays.fill(redGlyph,0xffff0000);Arrays.fill(greenGlyph,0xff00ff00);
                    check(NativeHotPath.hudGlUploadTexture(handle,1,4,4,redGlyph));
                    check(NativeHotPath.hudGlUploadTexture(handle,2,4,4,greenGlyph));
                    for(int i=0;i<n;i++){
                        int b=i*52;
                        packet.putLong(b,1);packet.putInt(b+8,4);packet.putInt(b+12,4);
                        packet.putFloat(b+16,8+i*8);packet.putFloat(b+20,8);
                        packet.putFloat(b+24,1);packet.putFloat(b+28,1);packet.putFloat(b+32,0);
                        packet.putFloat(b+36,10);packet.putFloat(b+40,0);
                        packet.putFloat(b+44,64);packet.putFloat(b+48,64);
                    }
                    check(NativeHotPath.hudGlDraw(handle,64,64,packet,n)==1);
                    byte[] base=image();
                    for(int y=0;y<64;y++)for(int x=0;x<64;x++){
                        int off=((63-y)*64+x)*4;
                        boolean painted=y>=8&&y<12&&x>=10&&x<8+8*n&&x%8<4;
                        check((base[off]&255)==(painted?255:0)&&(base[off+3]&255)==(painted?255:0));
                    }
                    long[] m=new long[5];
                    check(NativeHotPath.hudGlMetrics(handle,m)&&m[2]==192*n&&m[3]==2&&m[4]==1);
                    check(NativeHotPath.hudGlDraw(handle,64,64,packet,n)==1);
                    check(Arrays.equals(base,image()));
                    check(NativeHotPath.hudGlMetrics(handle,m)&&m[2]==192*n&&m[3]==2&&m[4]==1);
                    // Same-sized glyph change should only rebind the texture.
                    packet.putLong(52,2);
                    int batches=n==2?2:3;
                    check(NativeHotPath.hudGlDraw(handle,64,64,packet,n)==batches);
                    byte[] replaced=image();
                    int cell=((63-9)*64+17)*4;
                    check((replaced[cell+1]&255)==255&&replaced[cell]==0);
                    check(NativeHotPath.hudGlMetrics(handle,m)&&m[2]==192*n&&m[3]==2);
                    packet.putFloat(52+16,18);
                    check(NativeHotPath.hudGlDraw(handle,64,64,packet,n)==batches);
                    byte[] changed=image();
                    check(changed[cell+3]==0&&(changed[cell+9]&255)==255);
                    check(NativeHotPath.hudGlMetrics(handle,m)&&m[2]==192*(n+1)&&m[3]==2);
                    packet.putFloat(52+44,9);
                    check(NativeHotPath.hudGlDraw(handle,64,64,packet,n)==-1);
                    check(Arrays.equals(changed,image()));
                    packet.putFloat(52+44,64);
                    check(NativeHotPath.hudGlDraw(handle,64,64,packet,n)==batches);
                    check(Arrays.equals(changed,image()));
                }finally{check(NativeHotPath.destroyHudGl(handle));}
                check(!NativeHotPath.destroyHudGl(handle));
                check(Arrays.equals(NativeHotPath.hudGlMemorySnapshot(),new long[5]));
            }
            System.out.println("A31_SOLO_COMBINED_GLES_PASS clipping=EXACT repeatedGlyph=REUSED changedGeometryBytes=192 invalid=REJECTED retirement=ONCE");
            int full=2+4*10,poseAt=2+5*10,upload=2+6*10;
            check(receipt[full+1]==6&&receipt[full+2]==0&&receipt[full+4]==7*52);
            check(receipt[poseAt+1]==2&&receipt[poseAt+2]==0&&receipt[poseAt+4]==24);
            check(receipt[upload+1]==3&&receipt[upload+2]==192&&receipt[upload+8]==192&&receipt[upload+6]==3);
            System.out.println("A3_HUD_NATIVE_BOUNDARY_HOST_JNI_PASS upload_region_bytes=192 observed_alloc_capacity=MEASURED full_direct_bytes=364 compact_direct_bytes=24 mutex_acquisition=MEASURED");
            System.out.println("A3_HUD_GLES_HOST_JNI_PASS pixels=16384 parity=EXACT retained=ACTIVE invalid=REJECTED trim=RETIRED scope=SYNTHETIC_HOST_EGL_NOT_ANDROID_DISPLAY");
        }finally{
            if(owner>0)check(NativeHotPath.destroyHudGl(owner));
            check(close());
        }
    }
}
JAVA
cat > "$work/context.c" <<'C'
#include <jni.h>
#include <stddef.h>
typedef void *EGLDisplay;
typedef void *EGLConfig;
typedef void *EGLSurface;
typedef void *EGLContext;
typedef unsigned int EGLBoolean;
extern EGLDisplay eglGetDisplay(void *);
extern EGLBoolean eglInitialize(EGLDisplay,int *,int *);
extern EGLBoolean eglBindAPI(unsigned int);
extern EGLBoolean eglChooseConfig(EGLDisplay,const int *,EGLConfig *,int,int *);
extern EGLSurface eglCreatePbufferSurface(EGLDisplay,EGLConfig,const int *);
extern EGLContext eglCreateContext(EGLDisplay,EGLConfig,EGLContext,const int *);
extern EGLBoolean eglMakeCurrent(EGLDisplay,EGLSurface,EGLSurface,EGLContext);
extern EGLBoolean eglDestroyContext(EGLDisplay,EGLContext);
extern EGLBoolean eglDestroySurface(EGLDisplay,EGLSurface);
extern EGLBoolean eglTerminate(EGLDisplay);
extern void glReadPixels(int,int,int,int,unsigned int,unsigned int,void *);
extern unsigned int glGetError(void);
static EGLDisplay display;
static EGLSurface surface;
static EGLContext context;
JNIEXPORT jboolean JNICALL Java_Probe_open(JNIEnv *env,jclass cls){
    (void)env;(void)cls;
    const int config[]={0x3033,1,0x3040,4,0x3024,8,0x3023,8,0x3022,8,0x3021,8,0x3038};
    const int size[]={0x3057,64,0x3056,64,0x3038};
    const int attribs[]={0x3098,2,0x3038};
    EGLConfig selected=NULL; int count=0;
    display=eglGetDisplay(NULL);
    if(!display||!eglInitialize(display,NULL,NULL)||!eglBindAPI(0x30A0)||
       !eglChooseConfig(display,config,&selected,1,&count)||count!=1) return JNI_FALSE;
    surface=eglCreatePbufferSurface(display,selected,size);
    context=eglCreateContext(display,selected,NULL,attribs);
    return surface&&context&&eglMakeCurrent(display,surface,surface,context);
}
JNIEXPORT jboolean JNICALL Java_Probe_read(JNIEnv *env,jclass cls,jbyteArray output){
    (void)cls;
    if((*env)->GetArrayLength(env,output)!=64*64*4)return JNI_FALSE;
    unsigned char pixels[64*64*4];
    glReadPixels(0,0,64,64,0x1908,0x1401,pixels);
    if(glGetError()!=0)return JNI_FALSE;
    (*env)->SetByteArrayRegion(env,output,0,sizeof(pixels),(const jbyte *)pixels);
    return !(*env)->ExceptionCheck(env);
}
JNIEXPORT jboolean JNICALL Java_Probe_close(JNIEnv *env,jclass cls){
    (void)env;(void)cls;
    return eglMakeCurrent(display,NULL,NULL,NULL)&&eglDestroyContext(display,context)&&
        eglDestroySurface(display,surface)&&eglTerminate(display);
}
C
# The host JVM needs the signature only. Android device tests exercise bitmap locking.
printf 'package android.graphics; public final class Bitmap {}\n' > "$work/Bitmap.java"
javac -d "$work/classes" "$work/Bitmap.java" "$work/NativeHotPath.java" "$work/NativeStitchingEngine.java" "$work/Log.java" "$work/Probe.java"
cc -fPIC -shared -I"${JAVA_HOME:?}/include" -I"$JAVA_HOME/include/linux" "$work/context.c" -lEGL -lGLESv2 -o "$work/libgv_hud_host_context.so"
export CARGO_TARGET_DIR="${CARGO_TARGET_DIR:-$work/target}"
export RUSTFLAGS="${RUSTFLAGS:---cfg reqwest_unstable}"
cargo +1.91.1 build --locked --lib --manifest-path "$work/Cargo.toml"
EGL_PLATFORM=surfaceless LIBGL_ALWAYS_SOFTWARE=1 java -Djava.library.path="$CARGO_TARGET_DIR/debug:$work" -cp "$work/classes" Probe
