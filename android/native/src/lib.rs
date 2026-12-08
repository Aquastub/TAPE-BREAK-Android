use jni::objects::{JClass, JString};
use jni::sys::jstring;
use jni::JNIEnv;

/// Returns build information and touches the real core crate so the Android
/// shared library is linked against the simulator, not a placeholder filter.
#[no_mangle]
pub extern "system" fn Java_com_tapebreak_android_NativeBridge_nativeEngineInfo(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    let condition = vhsphys_core::condition::Condition::default();
    let info = format!(
        "vhsphys-core linked | NTSC {}x{} | PAL {}x{} | default tape: {:?}",
        vhsphys_core::ntsc::consts::ACTIVE_W,
        vhsphys_core::ntsc::consts::ACTIVE_H,
        vhsphys_core::pal::consts::ACTIVE_W,
        vhsphys_core::pal::consts::ACTIVE_H,
        condition.tape_speed,
    );
    let output = env.new_string(info).expect("could not allocate JNI string");
    output.into_raw()
}
