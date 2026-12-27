package app.grandvisor.a7;

import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.view.Surface;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import static android.opengl.GLES11Ext.GL_TEXTURE_EXTERNAL_OES;
import static android.opengl.GLES20.*;

/** One decoder texture. Sample the actual destination rectangles before each swap. */
final class PreviewStage {
    private EGLDisplay display;
    private EGLContext context;
    private EGLSurface window;
    private SurfaceTexture image;
    private int texture, program, region, matrix;
    private final float[] transform = new float[16];
    private final FloatBuffer quad = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder())
            .asFloatBuffer().put(new float[]{0,0, 1,0, 0,1, 1,1});
    private final ByteBuffer row = ByteBuffer.allocateDirect(640*4);
    private final int columns, rows;
    private final int[] x, y;
    private final int count;
    private final boolean folded;
    Surface input;
    int active, visible, stamp, promoted, hd, main;
    long timestamp;

    PreviewStage(int pool, boolean folded) {
        this.folded=folded;
        check(!folded || pool==4,"invalid folded geometry");
        count=pool;
        columns=folded || pool==2 ? 2:pool==22 ? 7:pool==25 ? 6:4;
        rows=folded ? 4:pool==22 ? 6:pool==25 ? 5:3;
        x=new int[pool+1]; y=new int[pool+1];
        int slot=1;
        for(int j=0;j<rows;j++) for(int i=0;i<columns;i++) {
            if(pool==22 ? j<4 && i<4 : j<2 && (i<2 || pool<=4)) continue;
            if(slot<=pool) { x[slot]=i; y[slot++]=j; }
        }
        check(slot==pool+1,"pool dimensions");
    }
    static void check(boolean b,String reason) {
        if (!b) throw new IllegalStateException(reason);
    }
    int shader(int type,String code) {
        int s=glCreateShader(type);
        glShaderSource(s,code);
        glCompileShader(s);
        int[] result=new int[1];
        glGetShaderiv(s,GL_COMPILE_STATUS,result,0);
        check(result[0]!=0,glGetShaderInfoLog(s));
        return s;
    }
    void open(Surface target) {
        display=EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] tmp=new int[2];
        check(EGL14.eglInitialize(display,tmp,0,tmp,1),"EGL init");
        EGLConfig[] configs=new EGLConfig[1];
        check(EGL14.eglChooseConfig(display,new int[]{
                EGL14.EGL_RED_SIZE,8,EGL14.EGL_GREEN_SIZE,8,EGL14.EGL_BLUE_SIZE,8,
                EGL14.EGL_SURFACE_TYPE,EGL14.EGL_WINDOW_BIT,
                EGL14.EGL_RENDERABLE_TYPE,EGL14.EGL_OPENGL_ES2_BIT,EGL14.EGL_NONE},
                0,configs,0,1,tmp,0) && tmp[0]>0,"EGL config");
        context=EGL14.eglCreateContext(display,configs[0],EGL14.EGL_NO_CONTEXT,
                new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION,2,EGL14.EGL_NONE},0);
        window=EGL14.eglCreateWindowSurface(display,configs[0],target,new int[]{EGL14.EGL_NONE},0);
        check(EGL14.eglMakeCurrent(display,window,window,context),"EGL window");
        program=glCreateProgram();
        int vs=shader(GL_VERTEX_SHADER,
                "attribute vec2 a; uniform vec4 crop; uniform mat4 transform; varying vec2 uv;"+
                "void main(){gl_Position=vec4(a*2.-1.,0.,1.);"+
                "uv=(transform*vec4(crop.xy+a*crop.zw,0.,1.)).xy;}");
        int fs=shader(GL_FRAGMENT_SHADER,
                "#extension GL_OES_EGL_image_external : require\nprecision highp float;"+
                "uniform samplerExternalOES tex; varying vec2 uv;"+
                "void main(){gl_FragColor=texture2D(tex,uv);}");
        glAttachShader(program,vs); glAttachShader(program,fs);
        glLinkProgram(program);
        glDeleteShader(vs); glDeleteShader(fs);
        glGetProgramiv(program,GL_LINK_STATUS,tmp,0);
        check(tmp[0]!=0,glGetProgramInfoLog(program));
        glUseProgram(program);
        int a=glGetAttribLocation(program,"a");
        quad.position(0);
        glEnableVertexAttribArray(a);
        glVertexAttribPointer(a,2,GL_FLOAT,false,0,quad);
        region=glGetUniformLocation(program,"crop");
        matrix=glGetUniformLocation(program,"transform");
        glGenTextures(1,tmp,0); texture=tmp[0];
        glBindTexture(GL_TEXTURE_EXTERNAL_OES,texture);
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES,GL_TEXTURE_MIN_FILTER,GL_LINEAR);
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES,GL_TEXTURE_MAG_FILTER,GL_LINEAR);
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES,GL_TEXTURE_WRAP_S,GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES,GL_TEXTURE_WRAP_T,GL_CLAMP_TO_EDGE);
        image=new SurfaceTexture(texture);
        image.setDefaultBufferSize((count==22?512:480)*columns,(count==22?320:270)*rows);
        input=new Surface(image);
    }
    void listen(SurfaceTexture.OnFrameAvailableListener listener,android.os.Handler thread) {
        image.setOnFrameAvailableListener(listener,thread);
    }
    void draw(int col,int top,int size,int left,int bottom,int width,int height) {
        glViewport(left,bottom,width,height);
        // Kvazaar inputs use a 512x320 coding grid. Never expose its padded edges.
        float w=count==22 ? size*480f/512:size;
        float h=count==22 ? size*270f/320:size;
        glUniform4f(region,(float)col/columns,1f-(top+h)/rows,w/columns,h/rows);
        glDrawArrays(GL_TRIANGLE_STRIP,0,4);
    }
    int word(int left,int width) {
        int value=0;
        for(int i=0;i<16;i++)
            if((row.get(4*(left+(2*i+1)*width/32)+1)&255)>128) value|=1<<i;
        return value;
    }
    static int pattern(int cam,int phase,boolean high) {
        return 0x8001 | cam<<1 | phase<<6 | (high?8192:0);
    }
    void read(int y) {
        row.clear();
        glReadPixels(0,y,640,1,GL_RGBA,GL_UNSIGNED_BYTE,row);
    }
    void frame(boolean picker,int choice) {
        image.updateTexImage();
        timestamp=image.getTimestamp();
        image.getTransformMatrix(transform);
        glUniformMatrix4fv(matrix,1,false,transform,0);
        glClear(GL_COLOR_BUFFER_BIT);
        // Probe all resident slots in one readback, even offscreen. Erase probes before display.
        draw(0,0,count==22?4:2,0,0,16,1);
        for(int i=1;i<=count;i++) draw(x[i],y[i],1,16*i,0,16,1);
        if(count==4) draw(folded?0:2,folded?2:0,2,16*(count+1),0,16,1);
        read(0);
        stamp=(word(0,16)>>6)&127;
        int expectedMain=pattern(0,stamp,true) | (count==22?16384:0);
        check(stamp<96 && word(0,16)==expectedMain,"invalid programme barcode "+word(0,16));
        int quality=count==4 ? word(16*(count+1),16):0;
        int driver=(quality>>1)&31;
        boolean exact=driver>0 && driver<=count && quality==pattern(driver,stamp,true);
        // In the compact grid the lower half is four small views OR one HD
        // picture. Ordinary preview edges can cross the middle HD probe.
        hd=exact ? driver:0;
        check(folded || quality==0 || exact,"invalid HD");
        active=0;
        for(int i=1;i<=count && !(folded && exact);i++) {
            int mark=word(i*16,16);
            if(mark==0) continue;
            check(mark==pattern(i,stamp,false),"wrong or out of sync preview "+i);
            active|=1<<(i-1);
        }
        glClear(GL_COLOR_BUFFER_BIT);
        visible=0;
        if(picker && active!=0) {
            for(int i=1;i<=count;i++) if((active & (1<<(i-1)))!=0)
                draw(x[i],y[i],1,(i-1)*160,20,160,90);
            read(65);
            for(int i=1;i<=count;i++) if(word((i-1)*160,160)==pattern(i,stamp,false))
                visible|=1<<(i-1);
            check(visible==active,"picker marker");
        }
        draw(0,0,count==22?4:2,0,160,320,180);
        boolean show=choice>0 && (hd==choice || (active & (1<<(choice-1)))!=0);
        if(show) {
            if(hd==choice) draw(folded?0:2,folded?2:0,2,320,160,320,180);
            else draw(x[choice],y[choice],1,320,160,320,180);
        }
        read(250);
        main=word(0,320);
        promoted=word(320,320);
        check(main==expectedMain,"missing main");
        check(promoted==(show?pattern(choice,stamp,hd==choice):0),"wrong promotion");
        check(glGetError()==GL_NO_ERROR && EGL14.eglSwapBuffers(display,window),"GL presentation");
    }
    void close() {
        if(input!=null) input.release();
        if(image!=null) image.release();
        if(display==null) return;
        if(program!=0) glDeleteProgram(program);
        if(texture!=0) glDeleteTextures(1,new int[]{texture},0);
        EGL14.eglMakeCurrent(display,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_CONTEXT);
        if(window!=null) EGL14.eglDestroySurface(display,window);
        if(context!=null) EGL14.eglDestroyContext(display,context);
        EGL14.eglTerminate(display);
        EGL14.eglReleaseThread();
    }
}
