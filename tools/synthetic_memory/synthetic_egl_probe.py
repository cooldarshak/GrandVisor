#!/usr/bin/env python3
"""Software Mesa EGL ownership experiment; NOT Android Gralloc or vendor GPU evidence."""
if not __debug__:
    raise RuntimeError("Verification requires Python assertions. Run without -O or PYTHONOPTIMIZE.")

import ctypes as C, os, json, pathlib, sys
from synthetic_media_probe import pss
os.environ['EGL_PLATFORM']='surfaceless'; os.environ['LIBGL_ALWAYS_SOFTWARE']='1'
e=C.CDLL('libEGL.so.1'); g=C.CDLL('libGL.so.1')
P=C.c_void_p; I=C.c_int; U=C.c_uint; B=C.c_ubyte

def fn(lib,n,ret,*args):
    f=getattr(lib,n);f.restype=ret;f.argtypes=args;return f
get=fn(e,'eglGetDisplay',P,P);init=fn(e,'eglInitialize',U,P,C.POINTER(I),C.POINTER(I));bind=fn(e,'eglBindAPI',U,U);choose=fn(e,'eglChooseConfig',U,P,C.POINTER(I),C.POINTER(P),I,C.POINTER(I));surf=fn(e,'eglCreatePbufferSurface',P,P,P,C.POINTER(I));ctx=fn(e,'eglCreateContext',P,P,P,P,C.POINTER(I));current=fn(e,'eglMakeCurrent',U,P,P,P,P);destroy=fn(e,'eglDestroyContext',U,P,P);ds=fn(e,'eglDestroySurface',U,P,P);term=fn(e,'eglTerminate',U,P)
string=fn(g,'glGetString',C.c_char_p,U); gen=fn(g,'glGenTextures',None,I,C.POINTER(U));bt=fn(g,'glBindTexture',None,U,U);image=fn(g,'glTexImage2D',None,U,I,I,I,I,I,U,U,P);fin=fn(g,'glFinish',None);err=fn(g,'glGetError',U);delete=fn(g,'glDeleteTextures',None,I,C.POINTER(U));is_tex=fn(g,'glIsTexture',B,U)

def main(out):
    d=get(None);major=I();minor=I();assert d and init(d,C.byref(major),C.byref(minor));assert bind(0x30a2)
    attrs=(I*13)(0x3033,1,0x3040,8,0x3024,8,0x3023,8,0x3022,8,0x3021,8,0x3038);conf=P();n=I();assert choose(d,attrs,C.byref(conf),1,C.byref(n)) and n.value==1
    s=surf(d,conf,(I*5)(0x3057,16,0x3056,16,0x3038));a=ctx(d,conf,None,(I*1)(0x3038));assert s and a and current(d,s,s,a)
    result={'renderer':string(0x1f01).decode(),'version':string(0x1f02).decode(),'egl':f'{major.value}.{minor.value}','scope':'software Mesa; real GL objects, not Android GPU or hardware buffers'}
    data=(B*(1920*1080*4))();C.memset(data,42,len(data));result['baseline_mib']=pss(os.getpid())
    def textures():
        ids=(U*3)();gen(3,ids)
        for t in ids:bt(0x0de1,t);image(0x0de1,0,0x8058,1920,1080,0,0x1908,0x1401,C.cast(data,P));assert err()==0
        fin();return ids
    first=textures();result['three_textures_mib']=pss(os.getpid())
    b=ctx(d,conf,a,(I*1)(0x3038));assert b and current(d,s,s,b);assert all(is_tex(t) for t in first);result['shared_context_mib']=pss(os.getpid())
    second=textures();result['duplicate_textures_mib']=pss(os.getpid());delete(3,second);bt(0x0de1,0);fin();assert err()==0;assert current(d,s,s,a);assert destroy(d,b);result['duplicate_retired_mib']=pss(os.getpid());delete(3,first);bt(0x0de1,0);fin();assert err()==0;result['all_textures_retired_mib']=pss(os.getpid());assert current(d,None,None,None);assert destroy(d,a);assert ds(d,s);assert term(d);result['egl_retired_mib']=pss(os.getpid());pathlib.Path(out).write_text(json.dumps(result,indent=2)+'\n');print(json.dumps(result,indent=2))
if __name__=='__main__':main(sys.argv[1])
