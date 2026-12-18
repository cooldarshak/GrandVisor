//! Generation-scoped retained map pose JNI owner. Rust owns projection and
//! interpolation history between frames; direct buffers are synchronous,
//! bounded command ingress/egress only and are never retained.
use crate::jni_buffers::ranges_disjoint;
use crate::map_pose::{Command, Input, PoseOwner, Projection, MAX_DRIVERS};
use jni::{
    objects::{JByteBuffer, JClass, JFloatArray},
    sys::{jfloat, jint, jlong},
    JNIEnv,
};
use std::{
    collections::HashMap,
    panic::{catch_unwind, AssertUnwindSafe},
    slice,
    sync::atomic::{AtomicI64, Ordering},
    sync::{Mutex, OnceLock},
};

static NEXT_ID: AtomicI64 = AtomicI64::new(1);
const MAX_OWNERS: usize = 16;
struct RetainedPose {
    projection: Projection,
    owner: PoseOwner,
}
static OWNERS: OnceLock<Mutex<HashMap<i64, RetainedPose>>> = OnceLock::new();
fn owners() -> &'static Mutex<HashMap<i64, RetainedPose>> {
    OWNERS.get_or_init(|| Mutex::new(HashMap::new()))
}
fn read_i32(src: &[u8], at: usize) -> i32 {
    i32::from_le_bytes(src[at..at + 4].try_into().unwrap())
}
fn read_f32(src: &[u8], at: usize) -> f32 {
    f32::from_bits(read_i32(src, at) as u32)
}
fn write_f32(dst: &mut [u8], at: usize, value: f32) {
    dst[at..at + 4].copy_from_slice(&value.to_bits().to_le_bytes());
}

/// Apply a validated compact-position batch to the same generation-scoped
/// pose owner used by `nativeRetainedMapPoseFrame`. The output is borrowed and
/// never retained, so the fused JNI bridge can keep one frame in Rust without
/// rebuilding an interleaved Kotlin packet.
pub(crate) fn retained_pose_frame(
    id: i64,
    time: i64,
    epoch: u64,
    lag: f32,
    inputs: &[Input],
    output: &mut [Command],
    probe:&mut crate::a3_boundary_metrics::Scope,
) -> Option<usize> {
    if id <= 0 || inputs.len() > MAX_DRIVERS {
        return None;
    }
    let mut table = probe.lock(owners()).ok()?;
    let owner = table.get_mut(&id)?;
    owner.owner.frame(time, epoch, lag, inputs, output)
}

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeCreateRetainedMapPose(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
    values: JFloatArray<'_>,
) -> jlong {
    catch_unwind(AssertUnwindSafe(|| -> Option<jlong> {
        if env.get_array_length(&values).ok()? != 7 {
            return None;
        }
        let mut v = [0.0f32; 7];
        env.get_float_array_region(&values, 0, &mut v).ok()?;
        let owner = PoseOwner::new(Projection {
            cos: v[0],
            sin: v[1],
            scale: v[2],
            left: v[3],
            top: v[4],
            min_x: v[5],
            max_y: v[6],
        })?;
        let id = NEXT_ID.fetch_add(1, Ordering::Relaxed);
        if id <= 0 || id == i64::MAX {
            return None;
        }
        let mut table = owners().lock().ok()?;
        if table.len() >= MAX_OWNERS {
            return None;
        }
        table.insert(
            id,
            RetainedPose {
                projection: Projection {
                    cos: v[0],
                    sin: v[1],
                    scale: v[2],
                    left: v[3],
                    top: v[4],
                    min_x: v[5],
                    max_y: v[6],
                },
                owner,
            },
        );
        Some(id)
    }))
    .ok()
    .flatten()
    .unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeRetainedMapPoseFrame(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    id: jlong,
    time: jlong,
    epoch: jlong,
    lag: jfloat,
    count: jint,
    input: JByteBuffer<'_>,
    output: JByteBuffer<'_>,
) -> jint {
    let result = catch_unwind(AssertUnwindSafe(|| -> Option<()> {
        let n = usize::try_from(count).ok()?;
        if id <= 0 || n > MAX_DRIVERS || time < 0 || epoch < 0 {
            return None;
        }
        let in_len = env.get_direct_buffer_capacity(&input).ok()?;
        let out_len = env.get_direct_buffer_capacity(&output).ok()?;
        if in_len != MAX_DRIVERS * 12
            || out_len != MAX_DRIVERS * 8
            || env
                .call_method(&input, "isReadOnly", "()Z", &[])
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
        let in_ptr = env.get_direct_buffer_address(&input).ok()?;
        let out_ptr = env.get_direct_buffer_address(&output).ok()?;
        if in_ptr.is_null()
            || out_ptr.is_null()
            || !ranges_disjoint(in_ptr as usize, in_len, out_ptr as usize, out_len)
        {
            return None;
        }
        // SAFETY: private buffers owned by the synchronized Kotlin frame owner;
        // exact capacities checked above; neither pointer escapes this call.
        let src = unsafe { slice::from_raw_parts(in_ptr, in_len) };
        let dst = unsafe { slice::from_raw_parts_mut(out_ptr, out_len) };
        let mut inputs = [Input {
            slot: 0,
            active: false,
            x: 0.0,
            y: 0.0,
        }; MAX_DRIVERS];
        let mut commands = [Command::default(); MAX_DRIVERS];
        for i in 0..n {
            let at = i * 12;
            inputs[i] = Input {
                slot: u8::try_from(read_i32(src, at)).ok()?,
                active: true,
                x: read_f32(src, at + 4),
                y: read_f32(src, at + 8),
            };
        }
        let mut table = owners().lock().ok()?;
        let retained = table.get_mut(&id)?;
        if retained
            .owner
            .frame(time, epoch as u64, lag, &inputs[..n], &mut commands)?
            != n
        {
            return None;
        }
        for (i, command) in commands[..n].iter().enumerate() {
            let at = i * 8;
            write_f32(dst, at, command.x);
            write_f32(dst, at + 4, command.y);
        }
        Some(())
    }));
    match result {
        Ok(Some(())) => 1,
        _ => 0,
    }
}

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeResetRetainedMapPose(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    id: jlong,
) -> jint {
    if id <= 0 {
        return 0;
    }
    catch_unwind(AssertUnwindSafe(|| {
        let mut table = owners().lock().ok()?;
        let retained = table.get_mut(&id)?;
        retained.owner = PoseOwner::new(retained.projection)?;
        Some(())
    }))
    .ok()
    .flatten()
    .map_or(0, |_| 1)
}

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeDestroyRetainedMapPose(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    id: jlong,
) -> jint {
    if id <= 0 {
        return 0;
    }
    catch_unwind(AssertUnwindSafe(|| {
        owners().lock().ok()?.remove(&id).map(|_| ())
    }))
    .ok()
    .flatten()
    .map_or(0, |_| 1)
}
