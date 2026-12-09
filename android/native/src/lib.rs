use jni::objects::{JByteArray, JClass, JString};
use jni::sys::{jboolean, jbyteArray, jint, jlong, jstring, JNI_FALSE};
use jni::JNIEnv;
use std::collections::HashMap;
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::{Mutex, OnceLock};

use vhsphys_core::frame::Frame;
use vhsphys_core::ntsc::consts::{ACTIVE_H, ACTIVE_W};
use vhsphys_core::ntsc::pipeline::{Params, Session};

const MAX_FRAMES_PER_CALL: usize = 16;

static NEXT_HANDLE: AtomicI64 = AtomicI64::new(1);
static SESSIONS: OnceLock<Mutex<HashMap<i64, Session>>> = OnceLock::new();

fn sessions() -> &'static Mutex<HashMap<i64, Session>> {
    SESSIONS.get_or_init(|| Mutex::new(HashMap::new()))
}

fn throw_illegal_argument(env: &mut JNIEnv, message: &str) {
    let _ = env.throw_new("java/lang/IllegalArgumentException", message);
}

fn throw_state_error(env: &mut JNIEnv, message: &str) {
    let _ = env.throw_new("java/lang/IllegalStateException", message);
}

/// Returns build information and confirms the physical simulation core is linked.
#[no_mangle]
pub extern "system" fn Java_com_tapebreak_android_NativeBridge_nativeEngineInfo(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    let info = format!(
        "vhsphys-core linked | NTSC {}x{} | streaming session API available",
        ACTIVE_W, ACTIVE_H,
    );
    env.new_string(info).map(|s| s.into_raw()).unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_tapebreak_android_NativeBridge_nativeCreateSession(
    _env: JNIEnv,
    _class: JClass,
) -> jlong {
    let handle = NEXT_HANDLE.fetch_add(1, Ordering::Relaxed);
    let session = Session::new(Params::default());
    sessions().lock().unwrap_or_else(|e| e.into_inner()).insert(handle, session);
    handle as jlong
}

/// Push tightly packed RGB24 frames. Input length must equal width * height * 3 * frame_count.
/// Set finish=true on the final batch to flush the simulator's look-ahead frames.
/// Returns zero or more tightly packed RGB24 output frames.
#[no_mangle]
pub extern "system" fn Java_com_tapebreak_android_NativeBridge_nativeProcessFrames(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    input: JByteArray,
    frame_count: jint,
    finish: jboolean,
) -> jbyteArray {
    if frame_count < 0 || frame_count as usize > MAX_FRAMES_PER_CALL {
        throw_illegal_argument(&mut env, "frame_count must be between 0 and 16");
        return std::ptr::null_mut();
    }
    let count = frame_count as usize;
    let expected = ACTIVE_W * ACTIVE_H * 3 * count;
    let bytes = match env.convert_byte_array(&input) {
        Ok(bytes) => bytes,
        Err(_) => return std::ptr::null_mut(),
    };
    if bytes.len() != expected {
        throw_illegal_argument(&mut env, "RGB24 input buffer has an unexpected length");
        return std::ptr::null_mut();
    }

    let mut all_sessions = sessions().lock().unwrap_or_else(|e| e.into_inner());
    let Some(session) = all_sessions.get_mut(&(handle as i64)) else {
        throw_state_error(&mut env, "Unknown or closed VHS session");
        return std::ptr::null_mut();
    };

    let frame_bytes = ACTIVE_W * ACTIVE_H * 3;
    if count == 1 {
        // The common live-preview path can transfer the JNI input allocation straight into
        // the session instead of copying it into a Frame and cloning it again in Session::push.
        session.push_owned(Frame { w: ACTIVE_W, h: ACTIVE_H, rgb: bytes });
    } else {
        for chunk in bytes.chunks_exact(frame_bytes) {
            session.push_owned(Frame { w: ACTIVE_W, h: ACTIVE_H, rgb: chunk.to_vec() });
        }
    }
    if finish != JNI_FALSE {
        session.finish();
    }

    let frames = session.process(MAX_FRAMES_PER_CALL);
    let output_len: usize = frames.iter().map(|f| f.rgb.len()).sum();
    let mut output = Vec::with_capacity(output_len);
    for frame in frames {
        output.extend_from_slice(&frame.rgb);
    }
    env.byte_array_from_slice(&output)
        .map(|array| array.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_tapebreak_android_NativeBridge_nativeDestroySession(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    sessions().lock().unwrap_or_else(|e| e.into_inner()).remove(&(handle as i64));
}
