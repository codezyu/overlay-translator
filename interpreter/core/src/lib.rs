fn active(bounds: &[i64], time: i64) -> i32 {
    let n = bounds.len() / 2;
    let mut lo = 0;
    let mut hi = n;
    while lo < hi {
        let m = (lo + hi) / 2;
        if bounds[2*m] <= time { lo = m + 1 } else { hi = m }
    }
    if lo > 0 && time < bounds[2*lo-1] { (lo - 1) as i32 } else { -1 }
}

#[cfg(target_os = "android")]
#[no_mangle]
pub extern "system" fn Java_app_interpreter_bili_MainActivity_active(
    env: jni::JNIEnv, _: jni::objects::JObject, array: jni::objects::JLongArray, time: i64,
) -> i32 {
    let Ok(size) = env.get_array_length(&array) else { return -1 };
    let mut values = vec![0; size as usize];
    if env.get_long_array_region(&array, 0, &mut values).is_err() { return -1 }
    active(&values, time)
}

#[test]
fn seek_and_gaps() {
    let a = [100, 300, 350, 500, 500, 700];
    for (time, expected) in [(500,2),(350,1),(300,-1),(100,0),(99,-1),(700,-1)] {
        assert_eq!(active(&a,time), expected);
    }
    assert_eq!(active(&[],0),-1);
}
