use jni::{objects::JClass, sys::jlong, JNIEnv};
use std::panic::{catch_unwind, AssertUnwindSafe};

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeAvcSequence_copyPlane(
    env: JNIEnv,
    _class: JClass,
    src: jni::objects::JByteBuffer,
    dst: jni::objects::JByteBuffer,
    x: i32,
    y: i32,
    width: i32,
    height: i32,
    row: i32,
    pixel: i32,
    offset: i32,
) -> jni::sys::jboolean {
    catch_unwind(AssertUnwindSafe(|| {
        let plane = crate::avc_plane::Plane::new(
            [x, y, width, height],
            [row, pixel],
            env.get_direct_buffer_capacity(&src).ok()?,
        )?;
        let offset = usize::try_from(offset).ok()?;
        let cap = env.get_direct_buffer_capacity(&dst).ok()?;
        if offset.checked_add(plane.size)? > cap || cap > isize::MAX as usize {
            return None;
        }
        let a = env.get_direct_buffer_address(&src).ok()?;
        let b = env.get_direct_buffer_address(&dst).ok()?;
        if a.is_null()
            || b.is_null()
            || !crate::jni_buffers::ranges_disjoint(a as usize, plane.end, b as usize, cap)
        {
            return None;
        }
        // SAFETY: package-private caller holds an open Image and an exclusive
        // writable pool buffer for this synchronous call. Direct capacities,
        // offsets and non-overlap were checked above. No address escapes.
        unsafe {
            plane.write(
                std::slice::from_raw_parts(a.add(plane.start), plane.end - plane.start),
                std::slice::from_raw_parts_mut(b.add(offset), plane.size),
            )
        }
    }))
    .ok()
    .flatten()
    .is_some() as u8
}

/// The decoder worker exclusively owns this writable staging area. The
/// packed Vec owns all output before the input storage is reused.
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeAvcSequence_packDirect(
    env: JNIEnv,
    _class: JClass,
    data: jni::objects::JByteBuffer,
    length: i32,
    base: jlong,
    race: jlong,
    budget: jlong,
) -> i32 {
    catch_unwind(AssertUnwindSafe(|| {
        let size = usize::try_from(length).ok()?;
        let capacity = env.get_direct_buffer_capacity(&data).ok()?;
        if size == 0
            || size > capacity.min(crate::avc_wire::MAX_INPUT_BYTES)
            || base < 0
            || race < 0
            || budget <= 0
        {
            return None;
        }
        let ptr = env.get_direct_buffer_address(&data).ok()?;
        if ptr.is_null() {
            return None;
        }
        // SAFETY: the package-private caller fills exactly size bytes, keeps the
        // direct buffer alive and passes no concurrent aliases during this call.
        let input = unsafe { std::slice::from_raw_parts(ptr, size) };
        let output = crate::avc_wire::pack(input, base as u64, race as u64, budget as u64)?;
        let written = i32::try_from(output.len()).ok()?;
        if output.len() > capacity {
            return None;
        }
        // SAFETY: input is no longer borrowed. Output owns a distinct allocation.
        unsafe { std::ptr::copy_nonoverlapping(output.as_ptr(), ptr, output.len()) };
        Some(written)
    }))
    .ok()
    .flatten()
    .unwrap_or(0)
}
