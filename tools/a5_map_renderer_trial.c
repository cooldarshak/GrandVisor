#include <EGL/egl.h>
#include <GLES2/gl2.h>
#include "nanovg.h"
#define NANOVG_GLES2_IMPLEMENTATION
#include "nanovg_gl.h"

static EGLDisplay display;
static EGLSurface surface;
static EGLContext context;

int gv_open(int width, int height) {
    const EGLint config_attrs[] = {EGL_SURFACE_TYPE, EGL_PBUFFER_BIT,
        EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT, EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8,
        EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8, EGL_STENCIL_SIZE, 8, EGL_NONE};
    const EGLint surface_attrs[] = {EGL_WIDTH, width, EGL_HEIGHT, height, EGL_NONE};
    const EGLint context_attrs[] = {EGL_CONTEXT_CLIENT_VERSION, 2, EGL_NONE};
    EGLConfig config;
    EGLint count = 0;
    display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    if (!eglInitialize(display, NULL, NULL) || !eglBindAPI(EGL_OPENGL_ES_API)) return 0;
    if (!eglChooseConfig(display, config_attrs, &config, 1, &count) || count != 1) return 0;
    surface = eglCreatePbufferSurface(display, config, surface_attrs);
    context = eglCreateContext(display, config, EGL_NO_CONTEXT, context_attrs);
    return surface != EGL_NO_SURFACE && context != EGL_NO_CONTEXT &&
        eglMakeCurrent(display, surface, surface, context);
}

void gv_close(void) {
    eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    eglDestroySurface(display, surface);
    eglDestroyContext(display, context);
    eglTerminate(display);
}

void *gv_gl_proc(const char *name) { return (void *)eglGetProcAddress(name); }
const char *gv_renderer(void) { return (const char *)glGetString(GL_RENDERER); }

void gv_clear(int width, int height) {
    glViewport(0, 0, width, height);
    glDisable(GL_SCISSOR_TEST);
    glStencilMask(255);
    glClearColor(0, 0, 0, 0);
    glClear(GL_COLOR_BUFFER_BIT | GL_STENCIL_BUFFER_BIT);
}

void gv_finish(void) { glFinish(); }

int gv_read(int width, int height, unsigned char *rgba) {
    glReadPixels(0, 0, width, height, GL_RGBA, GL_UNSIGNED_BYTE, rgba);
    return glGetError() == GL_NO_ERROR;
}

NVGcontext *gv_nano_new(void) { return nvgCreateGLES2(NVG_ANTIALIAS | NVG_STENCIL_STROKES); }
void gv_nano_free(NVGcontext *canvas) { nvgDeleteGLES2(canvas); }

void gv_nano_draw(NVGcontext *canvas, int width, int height, const float *line, int vertices,
                  const float *markers, int cars) {
    nvgBeginFrame(canvas, width, height, 1);
    nvgBeginPath(canvas);
    nvgMoveTo(canvas, line[0], line[1]);
    for (int index = 1; index < vertices; ++index) nvgLineTo(canvas, line[index * 2], line[index * 2 + 1]);
    nvgClosePath(canvas);
    nvgLineJoin(canvas, NVG_ROUND);
    nvgStrokeWidth(canvas, 6);
    nvgStrokeColor(canvas, nvgRGB(174, 179, 187));
    nvgStroke(canvas);
    for (int index = 0; index < cars; ++index) {
        nvgBeginPath(canvas);
        nvgCircle(canvas, markers[index * 2], markers[index * 2 + 1], 5);
        nvgFillColor(canvas, index % 2 ? nvgRGB(90, 190, 255) : nvgRGB(247, 162, 58));
        nvgFill(canvas);
    }
    nvgEndFrame(canvas);
}
