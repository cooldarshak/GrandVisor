use jni::{
    objects::{JByteArray, JByteBuffer, JClass, JLongArray},
    sys::{jlong, jlongArray},
    JNIEnv,
};
use std::panic::{catch_unwind, AssertUnwindSafe};

fn plan_longs(
    env: JNIEnv,
    table: JLongArray,
    valid_length: impl FnOnce(usize) -> bool,
    plan: impl FnOnce(&[i64]) -> Option<Vec<i64>>,
) -> jlongArray {
    catch_unwind(AssertUnwindSafe(|| {
        let length = usize::try_from(env.get_array_length(&table).ok()?).ok()?;
        if !valid_length(length) {
            return None;
        }
        let mut input = Vec::new();
        input.try_reserve_exact(length).ok()?;
        input.resize(length, 0);
        env.get_long_array_region(&table, 0, &mut input).ok()?;
        let plan = plan(&input)?;
        let output = env.new_long_array(i32::try_from(plan.len()).ok()?).ok()?;
        env.set_long_array_region(&output, 0, &plan).ok()?;
        Some(output.into_raw())
    }))
    .ok()
    .flatten()
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeAvcSequence_planFragment(
    env: JNIEnv,
    _class: JClass,
    table: JLongArray,
    transport_sps: JByteArray,
) -> jlongArray {
    if transport_sps.is_null() {
        return plan_longs(
            env,
            table,
            crate::avc_fragment::valid_length,
            crate::avc_fragment::plan,
        );
    }
    if !matches!(env.get_array_length(&transport_sps), Ok(5..=4100)) {
        return std::ptr::null_mut();
    }
    let Ok(csd) = env.convert_byte_array(&transport_sps) else {
        return std::ptr::null_mut();
    };
    plan_longs(env, table, crate::avc_fragment::valid_length, |input| {
        crate::avc_fragment::plan_transport(input, &csd)
    })
}

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeAvcSequence_planPhasedRows(
    env: JNIEnv,
    _class: JClass,
    table: JLongArray,
    max_detached_bytes: jlong,
) -> jlongArray {
    if max_detached_bytes <= 0 {
        return std::ptr::null_mut();
    }
    plan_longs(env, table, crate::avc_phase::valid_length, |input| {
        crate::avc_phase::plan(input, max_detached_bytes)
    })
}

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeAvcSequence_copyI420(
    env: JNIEnv,
    _class: JClass,
    y_plane: JByteBuffer,
    u_plane: JByteBuffer,
    v_plane: JByteBuffer,
    dst: JByteBuffer,
    x: i32,
    y: i32,
    width: i32,
    height: i32,
    y_row: i32,
    y_pixel: i32,
    u_row: i32,
    u_pixel: i32,
    v_row: i32,
    v_pixel: i32,
    y_position: i32,
    y_limit: i32,
    u_position: i32,
    u_limit: i32,
    v_position: i32,
    v_limit: i32,
) -> jni::sys::jboolean {
    catch_unwind(AssertUnwindSafe(|| {
        let direct = |buffer: &JByteBuffer<'_>| {
            Some((
                env.get_direct_buffer_address(buffer).ok()?,
                env.get_direct_buffer_capacity(buffer).ok()?,
            ))
        };
        let sources = [direct(&y_plane)?, direct(&u_plane)?, direct(&v_plane)?];
        let (output, capacity) = direct(&dst)?;
        let planes = crate::avc_plane::plan_i420(
            [x, y, width, height],
            [[y_row, y_pixel], [u_row, u_pixel], [v_row, v_pixel]],
            [
                [y_position, y_limit],
                [u_position, u_limit],
                [v_position, v_limit],
            ],
            sources.map(|(p, n)| (p as usize, n)),
            (output as usize, capacity),
        )?;
        // SAFETY: the package-private caller holds an open Image and an
        // exclusive writable direct buffer through this synchronous call.
        // All input windows, address ranges, exact output size and separation
        // were checked together. No pointer escapes the call.
        let mut remaining = unsafe { std::slice::from_raw_parts_mut(output, capacity) };
        for (plane, (input, _)) in planes.into_iter().zip(sources) {
            let (target, tail) = remaining.split_at_mut(plane.size);
            // SAFETY: the planned absolute offsets stay inside the input's
            // position..limit. The final visible row may lack padding.
            let visible = unsafe {
                std::slice::from_raw_parts(input.add(plane.start), plane.end - plane.start)
            };
            plane.write(visible, target)?;
            remaining = tail;
        }
        Some(())
    }))
    .ok()
    .flatten()
    .is_some() as u8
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
        let mut rejection = 0;
        let Some(output) = crate::avc_wire::pack_traced(
            input,
            base as u64,
            race as u64,
            budget as u64,
            &mut rejection,
        ) else {
            return Some(rejection);
        };
        let written = i32::try_from(output.len()).ok()?;
        if output.len() > capacity {
            return Some(-8_000_000);
        }
        // SAFETY: input is no longer borrowed. Output owns a distinct allocation.
        unsafe { std::ptr::copy_nonoverlapping(output.as_ptr(), ptr, output.len()) };
        Some(written)
    }))
    .ok()
    .flatten()
    .unwrap_or(0)
}
