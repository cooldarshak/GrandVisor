use jni::{
    objects::{JByteArray, JClass},
    sys::{jbyteArray, jlong},
    JNIEnv,
};
use std::panic::{catch_unwind, AssertUnwindSafe};

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeAvcSequence_pack(
    env: JNIEnv,
    _class: JClass,
    data: JByteArray,
    base: jlong,
    race: jlong,
    budget: jlong,
) -> jbyteArray {
    catch_unwind(AssertUnwindSafe(|| {
        if env.get_array_length(&data).ok()? > 8 * 1024 * 1024
            || base < 0
            || race < 0
            || budget <= 0
        {
            return None;
        }
        let input = env.convert_byte_array(data).ok()?;
        let output = crate::avc_wire::pack(&input, base as u64, race as u64, budget as u64)?;
        Some(env.byte_array_from_slice(&output).ok()?.into_raw())
    }))
    .ok()
    .flatten()
    .unwrap_or(std::ptr::null_mut())
}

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
