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
