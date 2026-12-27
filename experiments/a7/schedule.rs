// Test-only admission before the single decoder. The Java caller retries a
// negative answer without advancing its sample index or consuming a request.
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_a7_Screen_admit(
    _env: *mut core::ffi::c_void, _class: *mut core::ffi::c_void,
    sample_us: i64, clock_us: i64, random_access: i32, installed: i32, wanted: i32,
) -> i32 {
    if sample_us > clock_us + 40_000 {
        -1
    } else if random_access != 0 {
        wanted
    } else {
        installed
    }
}

#[test]
fn entry_and_deadline_are_both_required() {
    let pick = |t, ra, want| Java_app_grandvisor_a7_Screen_admit(
        core::ptr::null_mut(), core::ptr::null_mut(), t, 20_000, ra, 1, want);
    assert_eq!(pick(60_001, 1, 2), -1);
    assert_eq!(pick(60_000, 0, 2), 1);
    assert_eq!(pick(60_000, 1, 2), 2);
    assert_eq!(pick(60_000, 1, 0), 0);
}
