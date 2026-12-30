//! Qualification-only retained GLES2 map renderer. It runs on the already
//! current Android EGL owner thread; it never creates an EGL context/surface.
//! The Kotlin raster producer supplies immutable ARGB assets and ordered
//! transforms. Rust retains bounded GL textures, topology and vertex geometry.
use crate::jni_buffers::{ranges_disjoint, texture_presence_extents, sprite_pose};
use jni::{
    objects::{JByteBuffer, JClass, JIntArray, JLongArray, JObject},
    sys::{jint, jlong, jobject},
    JNIEnv,
};
use std::{
    collections::HashMap,
    ffi::{c_char, c_void, CString},
    panic::{catch_unwind, AssertUnwindSafe},
    slice,
    sync::atomic::{AtomicI64, Ordering},
    sync::{Arc, Mutex, OnceLock},
    thread::ThreadId,
};

const MAX_PLACEMENTS: usize = crate::jni_buffers::MAX_PLACEMENTS;
const MAX_ASSETS: usize = 128;
const MAX_TEXTURE_BYTES: usize = 4 * 1024 * 1024;

#[cfg(target_os = "android")]
#[repr(C)]
#[derive(Default)]
struct BitmapInfo {
    width: u32,
    height: u32,
    stride: u32,
    format: i32,
    flags: u32,
}

#[cfg(target_os = "android")]
#[link(name = "jnigraphics")]
extern "C" {
    fn AndroidBitmap_getInfo(env: *mut jni::sys::JNIEnv, bitmap: jobject, info: *mut BitmapInfo) -> i32;
    fn AndroidBitmap_lockPixels(env: *mut jni::sys::JNIEnv, bitmap: jobject, pixels: *mut *mut c_void) -> i32;
    fn AndroidBitmap_unlockPixels(env: *mut jni::sys::JNIEnv, bitmap: jobject) -> i32;
}

#[cfg(target_os = "android")]
struct BitmapLock(*mut jni::sys::JNIEnv, jobject);
#[cfg(target_os = "android")]
impl Drop for BitmapLock {
    fn drop(&mut self) { unsafe { AndroidBitmap_unlockPixels(self.0,self.1); } }
}
const SPRITE_BYTES: usize = 52;
const VERTEX_FLOATS: usize = 48;
const VERTEX_BYTES: usize = VERTEX_FLOATS * 4;
const GL_VERTEX_SHADER: u32 = 0x8B31;
const GL_FRAGMENT_SHADER: u32 = 0x8B30;
const GL_HIGH_FLOAT: u32 = 0x8DF2;
const GL_COMPILE_STATUS: u32 = 0x8B81;
const GL_LINK_STATUS: u32 = 0x8B82;
const GL_ARRAY_BUFFER: u32 = 0x8892;
const GL_STREAM_DRAW: u32 = 0x88E0;
const GL_FLOAT: u32 = 0x1406;
const GL_TRIANGLES: u32 = 0x0004;
const GL_TEXTURE_2D: u32 = 0x0DE1;
const GL_TEXTURE0: u32 = 0x84C0;
const GL_RGBA: u32 = 0x1908;
const GL_UNSIGNED_BYTE: u32 = 0x1401;
const GL_TEXTURE_MIN_FILTER: u32 = 0x2801;
const GL_TEXTURE_MAG_FILTER: u32 = 0x2800;
const GL_TEXTURE_WRAP_S: u32 = 0x2802;
const GL_TEXTURE_WRAP_T: u32 = 0x2803;
const GL_LINEAR: i32 = 0x2601;
const GL_CLAMP_TO_EDGE: i32 = 0x812F;
const GL_BLEND: u32 = 0x0BE2;
const GL_ONE: u32 = 1;
const GL_ONE_MINUS_SRC_ALPHA: u32 = 0x0303;
const GL_COLOR_BUFFER_BIT: u32 = 0x00004000;
const GL_NO_ERROR: u32 = 0;

#[link(name = "EGL")]
unsafe extern "C" {
    fn eglGetCurrentContext() -> *mut c_void;
}
#[link(name = "GLESv2")]
unsafe extern "C" {
    fn glCreateShader(kind: u32) -> u32;
    fn glShaderSource(shader: u32, count: i32, src: *const *const c_char, len: *const i32);
    fn glCompileShader(shader: u32);
    fn glGetShaderiv(shader: u32, pname: u32, value: *mut i32);
    fn glGetShaderPrecisionFormat(
        shader: u32,
        precision_type: u32,
        range: *mut i32,
        precision: *mut i32,
    );
    fn glDeleteShader(shader: u32);
    fn glCreateProgram() -> u32;
    fn glAttachShader(program: u32, shader: u32);
    fn glLinkProgram(program: u32);
    fn glGetProgramiv(program: u32, pname: u32, value: *mut i32);
    fn glDeleteProgram(program: u32);
    fn glGetAttribLocation(program: u32, name: *const c_char) -> i32;
    fn glGetUniformLocation(program: u32, name: *const c_char) -> i32;
    fn glUseProgram(program: u32);
    fn glUniform2f(location: i32, x: f32, y: f32);
    fn glUniform1i(location: i32, value: i32);
    fn glGenBuffers(n: i32, ids: *mut u32);
    fn glDeleteBuffers(n: i32, ids: *const u32);
    fn glBindBuffer(target: u32, id: u32);
    fn glBufferData(target: u32, size: isize, data: *const c_void, usage: u32);
    fn glBufferSubData(target: u32, offset: isize, size: isize, data: *const c_void);
    fn glEnableVertexAttribArray(index: u32);
    fn glDisableVertexAttribArray(index: u32);
    fn glVertexAttribPointer(
        index: u32,
        size: i32,
        kind: u32,
        normalized: u8,
        stride: i32,
        pointer: *const c_void,
    );
    fn glDrawArrays(mode: u32, first: i32, count: i32);
    fn glActiveTexture(texture: u32);
    fn glBindTexture(target: u32, id: u32);
    fn glGenTextures(n: i32, ids: *mut u32);
    fn glDeleteTextures(n: i32, ids: *const u32);
    fn glTexParameteri(target: u32, pname: u32, value: i32);
    fn glTexImage2D(
        target: u32,
        level: i32,
        internal: i32,
        width: i32,
        height: i32,
        border: i32,
        format: u32,
        kind: u32,
        pixels: *const c_void,
    );
    fn glTexSubImage2D(
        target: u32, level: i32, x: i32, y: i32, width: i32, height: i32,
        format: u32, kind: u32, pixels: *const c_void,
    );
    fn glEnable(cap: u32);
    fn glBlendFunc(src: u32, dst: u32);
    fn glViewport(x: i32, y: i32, width: i32, height: i32);
    fn glClearColor(r: f32, g: f32, b: f32, a: f32);
    fn glClear(mask: u32);
    fn glGetError() -> u32;
}

#[derive(Clone, Copy, PartialEq)]
struct Sprite {
    id: i64,
    w: i32,
    h: i32,
    x: f32,
    y: f32,
    sx: f32,
    sy: f32,
    angle: f32,
    clip: [f32; 4],
}
#[derive(Clone, Copy)]
struct Texture {
    name: u32,
    size: (i32, i32),
    bytes: usize,
    last: u64,
}
struct Renderer {
    context: usize,
    thread: ThreadId,
    width: i32,
    height: i32,
    program: u32,
    vbo: u32,
    position: i32,
    uv: i32,
    clip: i32,
    viewport: i32,
    textures: HashMap<i64, Texture>,
    bytes: usize,
    tick: u64,
    sprites: Vec<Sprite>,
    validated_poses: Vec<(f32, f32)>,
    dirty: [bool; MAX_PLACEMENTS],
    previous_count: usize,
    retained_valid:bool,
    vertices: Vec<[f32; VERTEX_FLOATS]>,
    drawcalls: i32,
    geometry_upload_bytes: u64,
    texture_uploads: u64,
}
impl Renderer {
    fn current(&self) -> bool {
        self.thread == std::thread::current().id()
            && self.context != 0
            && unsafe { eglGetCurrentContext() } as usize == self.context
    }
    fn compile(kind: u32, source: &str) -> Option<u32> {
        let shader = unsafe { glCreateShader(kind) };
        if shader == 0 {
            return None;
        }
        let source = CString::new(source).ok()?;
        let ptr = source.as_ptr();
        unsafe {
            glShaderSource(shader, 1, &ptr, std::ptr::null());
            glCompileShader(shader);
        }
        let mut ok = 0;
        unsafe {
            glGetShaderiv(shader, GL_COMPILE_STATUS, &mut ok);
        }
        if ok == 1 {
            Some(shader)
        } else {
            unsafe { glDeleteShader(shader) };
            None
        }
    }
    fn create(width: i32, height: i32) -> Option<Self> {
        if width <= 0 || height <= 0 || unsafe { eglGetCurrentContext() }.is_null() {
            return None;
        }
        let mut vertices = Vec::new();
        vertices.try_reserve_exact(MAX_PLACEMENTS).ok()?;
        vertices.resize(MAX_PLACEMENTS, [0.0; VERTEX_FLOATS]);
        let mut sprites = Vec::new();
        sprites.try_reserve_exact(MAX_PLACEMENTS).ok()?;
        let mut range = [0i32; 2];
        let mut fragment_precision = 0;
        unsafe {
            glGetShaderPrecisionFormat(
                GL_FRAGMENT_SHADER,
                GL_HIGH_FLOAT,
                range.as_mut_ptr(),
                &mut fragment_precision,
            );
        }
        let clip_precision = if fragment_precision > 0 {
            "highp"
        } else {
            "mediump"
        };
        let vertex_source=format!("attribute vec2 aPosition;attribute vec2 aUv;attribute vec4 aClip;uniform vec2 uViewport;varying mediump vec2 vUv;varying {clip_precision} vec2 vPoint;varying {clip_precision} vec4 vClip;void main(){{gl_Position=vec4(aPosition.x/uViewport.x*2.0-1.0,1.0-aPosition.y/uViewport.y*2.0,0.0,1.0);vUv=aUv;vPoint=aPosition/uViewport;vClip=aClip;}}");
        let fragment_source=format!("precision mediump float;uniform sampler2D uTexture;varying mediump vec2 vUv;varying {clip_precision} vec2 vPoint;varying {clip_precision} vec4 vClip;void main(){{if(vPoint.x<vClip.x||vPoint.y<vClip.y||vPoint.x>=vClip.z||vPoint.y>=vClip.w)discard;gl_FragColor=texture2D(uTexture,vUv);}}");
        let vs = Self::compile(GL_VERTEX_SHADER, &vertex_source)?;
        let fs = match Self::compile(GL_FRAGMENT_SHADER, &fragment_source) {
            Some(v) => v,
            None => {
                unsafe { glDeleteShader(vs) };
                return None;
            }
        };
        let program = unsafe { glCreateProgram() };
        if program == 0 {
            unsafe {
                glDeleteShader(vs);
                glDeleteShader(fs)
            };
            return None;
        }
        unsafe {
            glAttachShader(program, vs);
            glAttachShader(program, fs);
            glLinkProgram(program);
        }
        let mut linked = 0;
        unsafe {
            glGetProgramiv(program, GL_LINK_STATUS, &mut linked);
            glDeleteShader(vs);
            glDeleteShader(fs);
        }
        if linked != 1 {
            unsafe { glDeleteProgram(program) };
            return None;
        }
        let pos = unsafe { glGetAttribLocation(program, b"aPosition\0".as_ptr().cast()) };
        let uv = unsafe { glGetAttribLocation(program, b"aUv\0".as_ptr().cast()) };
        let clip = unsafe { glGetAttribLocation(program, b"aClip\0".as_ptr().cast()) };
        let viewport = unsafe { glGetUniformLocation(program, b"uViewport\0".as_ptr().cast()) };
        if pos < 0 || uv < 0 || clip < 0 || viewport < 0 {
            unsafe { glDeleteProgram(program) };
            return None;
        }
        let mut vbo = 0;
        unsafe {
            glGenBuffers(1, &mut vbo);
        }
        if vbo == 0 {
            unsafe { glDeleteProgram(program) };
            return None;
        }
        unsafe {
            glBindBuffer(GL_ARRAY_BUFFER, vbo);
            glBufferData(
                GL_ARRAY_BUFFER,
                (MAX_PLACEMENTS * VERTEX_BYTES) as isize,
                std::ptr::null(),
                GL_STREAM_DRAW,
            );
            glBindBuffer(GL_ARRAY_BUFFER, 0);
        }
        if unsafe { glGetError() } != GL_NO_ERROR {
            unsafe {
                glDeleteBuffers(1, &vbo);
                glDeleteProgram(program)
            };
            return None;
        }
        unsafe {
            glUseProgram(program);
            glUniform1i(
                glGetUniformLocation(program, b"uTexture\0".as_ptr().cast()),
                0,
            );
            glEnable(GL_BLEND);
            glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
            glClearColor(0.0, 0.0, 0.0, 0.0);
        }
        Some(Self {
            context: unsafe { eglGetCurrentContext() } as usize,
            thread: std::thread::current().id(),
            width,
            height,
            program,
            vbo,
            position: pos,
            uv,
            clip,
            viewport,
            textures: HashMap::new(),
            bytes: 0,
            tick: 0,
            sprites,
            validated_poses: Vec::new(),
            dirty: [true; MAX_PLACEMENTS],
            previous_count: 0,
            retained_valid:false,
            vertices,
            drawcalls: 0,
            geometry_upload_bytes: 0,
            texture_uploads: 0,
        })
    }
    // Callers verify the EGL owner once per synchronous operation.
    fn touch_texture(&mut self, id: i64) -> bool {
        self.tick = self.tick.wrapping_add(1);
        if let Some(t) = self.textures.get_mut(&id) {
            t.last = self.tick;
            true
        } else {
            false
        }
    }
    fn upload(&mut self, id: i64, w: i32, h: i32, pixels: &mut [i32], premultiply:bool) -> Option<bool> {
        // Convert the copied Java ARGB array in place for the fallback route.
        for p in pixels.iter_mut() {
            let v = *p as u32;
            let alpha=(v>>24)&255;
            let channel=|shift:u32|{
                let value=(v>>shift)&255;
                (if premultiply{(value*alpha+127)/255}else{value}) as u8
            };
            *p = i32::from_ne_bytes([channel(16),channel(8),channel(0),alpha as u8]);
        }
        let rgba = unsafe { slice::from_raw_parts(pixels.as_ptr().cast(), pixels.len()*4) };
        self.upload_rgba(id,w,h,rgba)
    }
    fn upload_rgba(&mut self, id: i64, w: i32, h: i32, pixels: &[u8]) -> Option<bool> {
        if !self.current()
            || id <= 0
            || w <= 0
            || h <= 0
            || w > 1024
            || h > 1024
            || pixels.len() != w as usize * h as usize * 4
        {
            return None;
        }
        if self.textures.get(&id).is_some_and(|t| t.size==(w,h)) {
            self.touch_texture(id);
            return Some(false);
        }
        if let Some(old)=self.textures.remove(&id) {
            self.bytes-=old.bytes;
            self.retained_valid=false;
            unsafe { glDeleteTextures(1,&old.name); }
        }
        let need = pixels.len();
        if need > MAX_TEXTURE_BYTES {
            return None;
        }
        let mut recycled = None;
        while self.textures.len() >= MAX_ASSETS || need > MAX_TEXTURE_BYTES - self.bytes {
            let oldest = self
                .textures
                .iter()
                .min_by_key(|(_, t)| t.last)
                .map(|(id, _)| *id)?;
            let entry = self.textures.remove(&oldest)?;
            // Reuse only the storage of the exact LRU victim, never an asset
            // that is still addressable. Tower labels often have equal bounds.
            if entry.size == (w, h) {
                recycled = Some(entry.name);
            } else {
                unsafe { glDeleteTextures(1, &entry.name) };
            }
            self.bytes -= entry.bytes;
            // Texture eviction invalidates topology-independent draw state only;
            // the next frame still validates each texture before clearing.
        }
        let mut name = recycled.unwrap_or(0);
        unsafe {
            if recycled.is_some() {
                glBindTexture(GL_TEXTURE_2D, name);
                glTexSubImage2D(
                    GL_TEXTURE_2D, 0, 0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, pixels.as_ptr().cast(),
                );
            } else {
                glGenTextures(1, &mut name);
                if name == 0 {
                    return None;
                }
                glBindTexture(GL_TEXTURE_2D, name);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
                glTexImage2D(
                    GL_TEXTURE_2D, 0, GL_RGBA as i32, w, h, 0, GL_RGBA, GL_UNSIGNED_BYTE,
                    pixels.as_ptr().cast(),
                );
            }
        }
        if unsafe { glGetError() } != GL_NO_ERROR {
            unsafe { glDeleteTextures(1, &name) };
            return None;
        }
        self.tick = self.tick.wrapping_add(1);
        self.textures.insert(
            id,
            Texture {
                name,
                size: (w, h),
                bytes: need,
                last: self.tick,
            },
        );
        self.bytes += need;
        self.texture_uploads += 1;
        Some(true)
    }
    fn draw(&mut self, width: i32, height: i32, bytes: &[u8], count: usize) -> Option<i32> {
        if !self.current()
            || width <= 0
            || height <= 0
            || bytes.len() != MAX_PLACEMENTS * SPRITE_BYTES
            || count > MAX_PLACEMENTS
        {
            return None;
        }
        let reuse = self.retained_valid && width == self.width && height == self.height;
        self.retained_valid=false;
        self.sprites.truncate(count);
        for i in 0..count {
            let at = i * SPRITE_BYTES;
            let id = i64::from_le_bytes(bytes[at..at + 8].try_into().ok()?);
            let w = i32::from_le_bytes(bytes[at + 8..at + 12].try_into().ok()?);
            let h = i32::from_le_bytes(bytes[at + 12..at + 16].try_into().ok()?);
            let mut f = [0.0f32; 9];
            for (j, v) in f.iter_mut().enumerate() {
                *v = f32::from_bits(u32::from_le_bytes(
                    bytes[at + 16 + j * 4..at + 20 + j * 4].try_into().ok()?,
                ));
            }
            let s = Sprite {
                id,
                w,
                h,
                x: f[0],
                y: f[1],
                sx: f[2],
                sy: f[3],
                angle: f[4],
                clip: [f[5], f[6], f[7], f[8]],
            };
            if id <= 0
                || w <= 0
                || h <= 0
                || w > 1024
                || h > 1024
                || !f.iter().all(|v| v.is_finite())
                || s.sx < 0.0
                || s.sy < 0.0
                || s.clip[2] < s.clip[0]
                || s.clip[3] < s.clip[1]
            {
                return None;
            }
            self.tick = self.tick.wrapping_add(1);
            self.textures.get_mut(&id)?.last = self.tick;
            self.dirty[i] = !reuse || self.sprites.get(i) != Some(&s);
            if let Some(old) = self.sprites.get_mut(i) {
                *old = s;
            } else {
                self.sprites.push(s);
            }
        }
        let result=self.render_sprites(width,height,count);
        if result.is_none() { self.previous_count = 0; }
        self.retained_valid=result.is_some();
        result
    }
    /// Accepted same-topology translation frame. Validate every pose and
    /// resident texture before touching retained sprites or clearing GL.
    fn draw_poses(&mut self,width:i32,height:i32,bytes:&[u8],count:usize,markers:usize)->Option<i32>{
        if markers > count { return None; }
        let read = |i: usize| {
            let slot = if i < markers { i } else { MAX_PLACEMENTS - 1 - (i - markers) };
            sprite_pose(bytes, slot, MAX_PLACEMENTS)
        };
        if !self.current()||!self.retained_valid||width!=self.width||height!=self.height||
            count!=self.sprites.len()||count>MAX_PLACEMENTS||bytes.len()!=MAX_PLACEMENTS*8{return None;}
        // Read each leased coordinate once. Validate the complete frame
        // before changing any resident geometry or touching the framebuffer.
        self.validated_poses.clear();
        self.validated_poses.try_reserve_exact(count).ok()?;
        for i in 0..count{
            self.validated_poses.push(read(i)?);
            if !self.textures.contains_key(&self.sprites[i].id){return None;}
        }
        self.retained_valid=false;
        for (i, &(x,y)) in self.validated_poses.iter().enumerate(){
            self.dirty[i] = self.sprites[i].x != x || self.sprites[i].y != y;
            self.sprites[i].x=x;self.sprites[i].y=y;
            self.tick=self.tick.wrapping_add(1);
            self.textures.get_mut(&self.sprites[i].id)?.last=self.tick;
        }
        let result=self.render_sprites(width,height,count);
        if result.is_none() { self.previous_count = 0; }
        self.retained_valid=result.is_some();
        result
    }
    fn render_sprites(&mut self,width:i32,height:i32,count:usize)->Option<i32>{
        // Texture identity is resolved from sprites when binding each batch.
        // Replacing one glyph does not invalidate any unrelated vertex data.
        let topology_changed = count != self.previous_count;
        let mut dirty = crate::hud_upload::DirtySpan::default();
        for i in 0..count {
            // A stationary retained tower row needs no vertex regeneration.
            // All sprites still draw in painter order after the surface clear.
            if !topology_changed && !self.dirty[i] { continue; }
            let s = self.sprites[i];
            let angle = s.angle.to_radians();
            let (c, sn) = if s.angle == 0.0 {
                (1.0, 0.0)
            } else {
                (angle.cos(), angle.sin())
            };
            let w = s.w as f32 * s.sx;
            let h = s.h as f32 * s.sy;
            let ux = w * c;
            let uy = w * sn;
            let vx = -h * sn;
            let vy = h * c;
            let [l, t, r, b] = [
                s.clip[0] / width as f32,
                s.clip[1] / height as f32,
                s.clip[2] / width as f32,
                s.clip[3] / height as f32,
            ];
            let mut v = [0.0; VERTEX_FLOATS];
            let mut n = 0;
            let mut put = |x: f32, y: f32, u: f32, vv: f32| {
                v[n] = x;
                v[n + 1] = y;
                v[n + 2] = u;
                v[n + 3] = vv;
                v[n + 4] = l;
                v[n + 5] = t;
                v[n + 6] = r;
                v[n + 7] = b;
                n += 8;
            };
            put(s.x, s.y, 0.0, 0.0);
            put(s.x + ux, s.y + uy, 1.0, 0.0);
            put(s.x + vx, s.y + vy, 0.0, 1.0);
            put(s.x + vx, s.y + vy, 0.0, 1.0);
            put(s.x + ux, s.y + uy, 1.0, 0.0);
            put(s.x + ux + vx, s.y + uy + vy, 1.0, 1.0);
            let changed = topology_changed || self.vertices[i] != v;
            if changed {
                dirty.changed(i);
                self.vertices[i] = v;
            }
        }
        // A topology change rewrites every vertex in the loop above.
        // Otherwise a stationary tower between moving sprites can stay on GPU.
        unsafe {
            glBindBuffer(GL_ARRAY_BUFFER, self.vbo);
        }
        for range in dirty.ranges(VERTEX_BYTES) {
            let start = range.start * VERTEX_BYTES;
            let size = range.len() * VERTEX_BYTES;
            unsafe {
                glBufferSubData(
                    GL_ARRAY_BUFFER,
                    start as isize,
                    size as isize,
                    self.vertices[range].as_ptr().cast(),
                );
            }
            self.geometry_upload_bytes += size as u64;
        }
        unsafe {
            glViewport(0, 0, width, height);
            glClear(GL_COLOR_BUFFER_BIT);
            glUseProgram(self.program);
            glUniform2f(self.viewport, width as f32, height as f32);
            glActiveTexture(GL_TEXTURE0);
        }
        unsafe {
            glEnableVertexAttribArray(self.position as u32);
            glEnableVertexAttribArray(self.uv as u32);
            glEnableVertexAttribArray(self.clip as u32);
            glVertexAttribPointer(self.position as u32, 2, GL_FLOAT, 0, 32, std::ptr::null());
            glVertexAttribPointer(self.uv as u32, 2, GL_FLOAT, 0, 32, 8usize as *const c_void);
            glVertexAttribPointer(
                self.clip as u32,
                4,
                GL_FLOAT,
                0,
                32,
                16usize as *const c_void,
            );
        }
        let mut start = 0;
        let mut calls = 0;
        while start < count {
            let id = self.sprites[start].id;
            let mut end = start + 1;
            while end < count && self.sprites[end].id == id {
                end += 1;
            }
            let tex = self.textures.get(&id)?.name;
            unsafe {
                glBindTexture(GL_TEXTURE_2D, tex);
                glDrawArrays(GL_TRIANGLES, (start * 6) as i32, ((end - start) * 6) as i32);
            }
            calls += 1;
            start = end;
        }
        unsafe {
            glDisableVertexAttribArray(self.position as u32);
            glDisableVertexAttribArray(self.uv as u32);
            glDisableVertexAttribArray(self.clip as u32);
            glBindBuffer(GL_ARRAY_BUFFER, 0);
        }
        if unsafe { glGetError() } != GL_NO_ERROR {
            return None;
        }
        self.width = width;
        self.height = height;
        self.previous_count = count;
        self.drawcalls = calls;
        Some(calls)
    }
    fn trim(&mut self) -> bool {
        if !self.current() {
            return false;
        }
        for t in self.textures.values() {
            unsafe {
                glDeleteTextures(1, &t.name);
            }
        }
        // Even on GL errors, never reuse a name that might already have
        // been deleted. Return failure after invalidating retained state.
        let clean = unsafe { glGetError() } == GL_NO_ERROR;
        self.textures.clear();
        self.bytes = 0;
        self.previous_count = 0;
        self.retained_valid=false;self.sprites.clear();
        self.validated_poses = Vec::new();
        self.vertices.fill([0.0; VERTEX_FLOATS]);
        clean
    }
    fn close(&mut self) -> bool {
        if !self.current() {
            return false;
        }
        for t in self.textures.values() {
            unsafe {
                glDeleteTextures(1, &t.name);
            }
        }
        unsafe {
            glDeleteBuffers(1, &self.vbo);
            glDeleteProgram(self.program);
        }
        // A failing delete can still release individual names. No retry
        // may delete those names again after the driver recycles them.
        let clean=unsafe { glGetError() } == GL_NO_ERROR;
        self.textures.clear();
        self.bytes = 0;
        self.program = 0;
        self.vbo = 0;
        clean
    }
}

static NEXT: AtomicI64 = AtomicI64::new(1);
type Owner=Arc<Mutex<Option<Renderer>>>;
static OWNERS: OnceLock<Mutex<HashMap<i64, Owner>>> = OnceLock::new();
fn owners() -> &'static Mutex<HashMap<i64, Owner>> {
    OWNERS.get_or_init(|| Mutex::new(HashMap::new()))
}
// An empty slot reserves one of the four owners during context setup.
// A failed or unwinding create returns its permit before exposing the ID.
struct PendingOwner(i64);
impl Drop for PendingOwner {
    fn drop(&mut self) {
        if self.0>0 {owners().lock().unwrap_or_else(|e|e.into_inner()).remove(&self.0);}
    }
}
fn owner(id:i64)->Option<Owner> {
    owners().lock().ok()?.get(&id).cloned()
}
fn check_id(
    env: &mut JNIEnv<'_>,
    buffer: &JByteBuffer<'_>,
    size: usize,
) -> Option<(*mut u8, usize)> {
    if env.get_direct_buffer_capacity(buffer).ok()? != size
        || env
            .call_method(buffer, "isReadOnly", "()Z", &[])
            .ok()?
            .z()
            .ok()?
    {
        return None;
    }
    let ptr = env.get_direct_buffer_address(buffer).ok()?;
    (!ptr.is_null()).then_some((ptr, size))
}

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeHudGlCreate(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    width: jint,
    height: jint,
) -> jlong {
    catch_unwind(AssertUnwindSafe(|| -> Option<i64> {
        let mut table = owners().lock().ok()?;
        if table.len() >= 4 {
            return None;
        }
        let id=NEXT.fetch_update(Ordering::Relaxed,Ordering::Relaxed,|n|n.checked_add(1)).ok()?;
        let handle=Arc::new(Mutex::new(None));
        table.insert(id,Arc::clone(&handle));
        drop(table);
        let mut pending=PendingOwner(id);
        let renderer=Renderer::create(width,height)?;
        *handle.lock().ok()?=Some(renderer);
        pending.0=0;
        Some(id)
    }))
    .ok()
    .flatten()
    .unwrap_or(0)
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeHudGlTexturePresence(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    id: jlong,
    ids: JByteBuffer<'_>,
    count: jint,
    output: JByteBuffer<'_>,
) -> jint {
    let mut probe=crate::a3_boundary_metrics::Scope::new(crate::a3_boundary_metrics::Op::HudPresence);
    catch_unwind(AssertUnwindSafe(|| -> Option<()> {
        let input_len = env.get_direct_buffer_capacity(&ids).ok()?;
        let output_len = env.get_direct_buffer_capacity(&output).ok()?;
        let (input_needed, output_needed) = texture_presence_extents(count, input_len, output_len)?;
        let n = usize::try_from(count).ok()?;
        if id <= 0 {
            return None;
        }
        if env
            .call_method(&ids, "isReadOnly", "()Z", &[])
            .ok()?
            .z()
            .ok()?
            || env
                .call_method(&output, "isReadOnly", "()Z", &[])
                .ok()?
                .z()
                .ok()?
        {
            return None;
        }
        let input_ptr = env.get_direct_buffer_address(&ids).ok()?;
        let output_ptr = env.get_direct_buffer_address(&output).ok()?;
        if input_ptr.is_null() || output_ptr.is_null() {
            return None;
        }
        if !ranges_disjoint(
            input_ptr as usize,
            input_needed,
            output_ptr as usize,
            output_needed,
        ) {
            return None;
        }
        // SAFETY: both direct buffers are synchronously leased for this call;
        // exact extents are validated and neither pointer escapes JNI.
        let input = unsafe { slice::from_raw_parts(input_ptr, input_needed) };
        let output = unsafe { slice::from_raw_parts_mut(output_ptr, output_needed) };
        let handle=probe.lock(owners()).ok()?.get(&id)?.clone();
        let mut active=probe.lock(&handle).ok()?;
        let renderer=active.as_mut()?;
        // This loop performs no callbacks or EGL operations that can change
        // the calling thread's context. Preserve misses on a stale owner.
        let current = renderer.current();
        for index in 0..n {
            let at = index * 8;
            let asset = i64::from_le_bytes(input[at..at + 8].try_into().ok()?);probe.direct_read(8);
            if asset <= 0 {
                return None;
            }
            let present = i32::from(current && renderer.touch_texture(asset));
            output[index * 4..index * 4 + 4].copy_from_slice(&present.to_le_bytes());probe.direct_write(4);
        }
        probe.accept();Some(())
    }))
    .ok()
    .flatten()
    .map_or(0, |_| 1)
}
#[cfg(target_os = "android")]
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeHudGlUploadBitmap(
    env: JNIEnv<'_>, _class: JClass<'_>, id: jlong, asset: jlong, bitmap: JObject<'_>,
) -> jint {
    let mut probe=crate::a3_boundary_metrics::Scope::new(crate::a3_boundary_metrics::Op::HudUpload);
    catch_unwind(AssertUnwindSafe(|| -> Option<bool> {
        let env = env.get_native_interface();
        let bitmap = bitmap.as_raw();
        let mut info = BitmapInfo::default();
        // Only packed, premultiplied or opaque software RGBA_8888 rasters
        // can be consumed directly by GLES2.
        if unsafe { AndroidBitmap_getInfo(env,bitmap,&mut info) } != 0
            || info.format != 1 || !(1..=1024).contains(&info.width) || !(1..=1024).contains(&info.height)
            || info.stride != info.width*4 || info.flags & (1<<31) != 0 || info.flags & 3 > 1 {
            return None;
        }
        let mut address = std::ptr::null_mut();
        if unsafe { AndroidBitmap_lockPixels(env,bitmap,&mut address) } != 0 { return None; }
        let _lock = BitmapLock(env,bitmap);
        if address.is_null() { return None; }
        let bytes = (info.stride * info.height) as usize;
        let pixels = unsafe { slice::from_raw_parts(address.cast(), bytes) };
        let handle=probe.lock(owners()).ok()?.get(&id)?.clone();
        let mut active=probe.lock(&handle).ok()?;
        let result=active.as_mut()?.upload_rgba(asset,info.width as i32,info.height as i32,pixels)?;
        probe.accept();
        Some(result)
    })).ok().flatten().map_or(0, i32::from)
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeHudGlUploadTexture(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
    id: jlong,
    asset: jlong,
    width: jint,
    height: jint,
    pixels: JIntArray<'_>,
) -> jint {
    upload_texture(env,id,asset,width,height,pixels,false)
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeHudGlUploadUnpremultipliedTexture(
    env:JNIEnv<'_>,_class:JClass<'_>,id:jlong,asset:jlong,width:jint,height:jint,pixels:JIntArray<'_>,
)->jint{
    upload_texture(env,id,asset,width,height,pixels,true)
}
fn upload_texture(env:JNIEnv<'_>,id:jlong,asset:jlong,width:jint,height:jint,pixels:JIntArray<'_>,premultiply:bool)->jint{
    let mut probe=crate::a3_boundary_metrics::Scope::new(crate::a3_boundary_metrics::Op::HudUpload);
    catch_unwind(AssertUnwindSafe(|| -> Option<bool> {
        let n = usize::try_from(env.get_array_length(&pixels).ok()?).ok()?;
        if n != usize::try_from(width)
            .ok()?
            .checked_mul(usize::try_from(height).ok()?)?
            || n > 1024 * 1024
        {
            return None;
        }
        let mut raw = vec![0i32; n];probe.alloc(raw.capacity()*4);
        env.get_int_array_region(&pixels, 0, &mut raw).ok()?;probe.read(n*4);
        let handle=probe.lock(owners()).ok()?.get(&id)?.clone();
        let mut active=probe.lock(&handle).ok()?;
        let result=active.as_mut()?.upload(asset,width,height,&mut raw,premultiply)?;
        probe.accept();Some(result)
    }))
    .ok()
    .flatten()
    .map_or(0, i32::from)
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeHudGlDraw(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    id: jlong,
    width: jint,
    height: jint,
    packet: JByteBuffer<'_>,
    count: jint,
) -> jint {
    let mut probe=crate::a3_boundary_metrics::Scope::new(crate::a3_boundary_metrics::Op::HudFull);
    let result = catch_unwind(AssertUnwindSafe(|| -> Option<i32> {
        let n = usize::try_from(count).ok()?;
        if n > MAX_PLACEMENTS {
            return None;
        }
        let (ptr, len) = check_id(&mut env, &packet, MAX_PLACEMENTS * SPRITE_BYTES)?;
        // SAFETY: exact-capacity private direct frame buffer; consumed synchronously on EGL owner thread.
        let bytes = unsafe { slice::from_raw_parts(ptr.cast_const(), len) };
        let handle=probe.lock(owners()).ok()?.get(&id)?.clone();
        let mut active=probe.lock(&handle).ok()?;
        let result=active.as_mut()?.draw(width,height,bytes,n)?;
        probe.direct_read(n*SPRITE_BYTES);probe.accept();Some(result)
    }));
    result.ok().flatten().unwrap_or(-1)
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeHudGlDrawPoses(
    env:JNIEnv<'_>,_class:JClass<'_>,id:jlong,width:jint,height:jint,poses:JByteBuffer<'_>,count:jint
)->jint{
    Java_app_grandvisor_tiled_NativeHotPath_nativeHudGlDrawLanes(env,_class,id,width,height,poses,count,count)
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeHudGlDrawLanes(
    mut env:JNIEnv<'_>,_class:JClass<'_>,id:jlong,width:jint,height:jint,poses:JByteBuffer<'_>,count:jint,markers:jint
)->jint{
    let mut probe=crate::a3_boundary_metrics::Scope::new(crate::a3_boundary_metrics::Op::HudPose);
    catch_unwind(AssertUnwindSafe(||->Option<i32>{
        let n=usize::try_from(count).ok()?;
        if n>MAX_PLACEMENTS{return None;}
        let (ptr,len)=check_id(&mut env,&poses,MAX_PLACEMENTS*8)?;
        // SAFETY: private direct pose frame, consumed synchronously on exact EGL owner.
        let handle=probe.lock(owners()).ok()?.get(&id)?.clone();
        let mut active=probe.lock(&handle).ok()?;
        let renderer=active.as_mut()?;
        let before=renderer.validated_poses.capacity();
        let result=renderer.draw_poses(width,height,unsafe{slice::from_raw_parts(ptr.cast_const(),len)},n,usize::try_from(markers).ok()?);
        if renderer.validated_poses.capacity()>before {
            probe.alloc(renderer.validated_poses.capacity()*std::mem::size_of::<(f32,f32)>());
        }
        let draws=result?;
        probe.direct_read(n*8);
        probe.accept();Some(draws)
    })).ok().flatten().unwrap_or(-1)
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeHudGlTrim(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    id: jlong,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| -> Option<bool> {
        let handle=owner(id)?;
        let mut active=handle.lock().ok()?;
        Some(active.as_mut()?.trim())
    }))
    .ok()
    .flatten()
    .map_or(0, i32::from)
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeHudGlMetrics(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
    id: jlong,
    out: JLongArray<'_>,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| -> Option<()> {
        if env.get_array_length(&out).ok()? != 5 {
            return None;
        }
        let handle=owner(id)?;
        let values={
            let active=handle.lock().ok()?;
            let renderer=active.as_ref()?;
            [
                renderer.textures.len() as i64,
                renderer.bytes as i64,
                renderer.geometry_upload_bytes as i64,
                renderer.texture_uploads as i64,
                renderer.drawcalls as i64,
            ]
        };
        env.set_long_array_region(&out,0,&values).ok()?;
        Some(())
    }))
    .ok()
    .flatten()
    .map_or(0, |_| 1)
}
/// Off-frame process inventory. It does not touch GL or wait on a rendering
/// owner. Logical texture/VBO extents are not measured vendor GPU PSS.
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeHudGlMemorySnapshot(
    env:JNIEnv<'_>,_class:JClass<'_>,out:JLongArray<'_>)->jint{
    catch_unwind(AssertUnwindSafe(||->Option<()>{
        if env.get_array_length(&out).ok()?!=5{return None;}
        let handles:Vec<_>=owners().try_lock().ok()?.values().cloned().collect();
        let mut words=[0i64;5];words[0]=handles.len() as i64;
        for handle in handles {
            let active=handle.try_lock().ok()?;
            let renderer=active.as_ref()?;
            words[1]=words[1].checked_add(renderer.textures.len() as i64)?;
            words[2]=words[2].checked_add(renderer.bytes as i64)?;
            let cpu=renderer.sprites.capacity().checked_mul(std::mem::size_of::<Sprite>())?
                .checked_add(renderer.validated_poses.capacity().checked_mul(std::mem::size_of::<(f32,f32)>())?)?
                .checked_add(renderer.vertices.capacity().checked_mul(std::mem::size_of::<[f32;VERTEX_FLOATS]>())?)?;
            words[3]=words[3].checked_add(i64::try_from(cpu).ok()?)?;
            words[4]=words[4].checked_add((MAX_PLACEMENTS*VERTEX_BYTES) as i64)?;
        }
        env.set_long_array_region(&out,0,&words).ok()?;Some(())
    })).ok().flatten().map_or(0,|_|1)
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeHudGlDestroy(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    id: jlong,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        let handle=owner(id)?;
        let mut active=handle.lock().ok()?;
        if !active.as_ref()?.current() {return None;}
        // Retire under this handle only. A previously pinned waiter will
        // see None, including when close reports a GL error.
        let mut renderer=active.take()?;
        let clean=renderer.close();
        drop(renderer);
        drop(active);
        owners().lock().ok()?.remove(&id)?;
        clean.then_some(())
    }))
    .ok()
    .flatten()
    .map_or(0, |_| 1)
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeHudGlAbandon(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    id: jlong,
    context_destroyed: jint,
) -> jint {
    if context_destroyed != 1 {
        return 0;
    }
    catch_unwind(AssertUnwindSafe(|| {
        let handle=owner(id)?;
        let mut active=handle.lock().ok()?;
        let owner=active.as_ref()?;
        if owner.thread != std::thread::current().id()
            || unsafe { eglGetCurrentContext() } as usize == owner.context
        {
            return None;
        }
        drop(active.take()?);
        drop(active);
        owners().lock().ok()?.remove(&id).map(|_| ())
    }))
    .ok()
    .flatten()
    .map_or(0, |_| 1)
}
