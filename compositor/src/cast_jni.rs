//! JNI glue for "cast the Linux screen" (the `tawc_cast` crate): the app's
//! MediaCodecs hand H.264 access units and Opus packets here (saya/SayaCastScreen.kt).
//! One cast per process. `nativeCastStart` blocks while it connects.

use std::sync::Mutex;
use std::time::Duration;

use jni::objects::{JByteArray, JClass, JObject, JString};
use jni::sys::{jboolean, jint, jlong, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;

use tawc_cast::{Caster, Video};

static CASTER: Mutex<Option<Caster>> = Mutex::new(None);

fn start(env: &mut JNIEnv, host: &JString, port: jint, v: Video) -> Result<(), String> {
    if CASTER.lock().unwrap().is_some() {
        return Err("already casting".into());
    }
    let host: String = env.get_string(host).map_err(|e| e.to_string())?.into();
    let ip = host.parse().map_err(|_| format!("bad address {host}"))?;
    // Not under the lock: connecting takes seconds.
    let caster = Caster::start(std::net::SocketAddr::new(ip, port as u16), v).map_err(|e| e.to_string())?;
    let mut slot = CASTER.lock().unwrap();
    if slot.is_some() {
        caster.stop();
        return Err("already casting".into());
    }
    *slot = Some(caster);
    Ok(())
}

/// Connect to the receiver at host:port and open the video stream. Null
/// when casting, else why not.
#[unsafe(no_mangle)]
pub extern "system" fn Java_me_phie_tawc_compositor_NativeBridge_nativeCastStart(
    mut env: JNIEnv,
    _class: JClass,
    host: JString,
    port: jint,
    width: jint,
    height: jint,
    fps: jint,
    bit_rate: jint,
) -> jstring {
    crate::init_native_logging();
    let v = Video { width: width as u32, height: height as u32, fps: fps as u32, bit_rate: bit_rate as u32 };
    match start(&mut env, &host, port, v) {
        Ok(()) => std::ptr::null_mut(),
        Err(e) => {
            log::warn!("cast: {e}");
            env.new_string(e).map(|s| s.into_raw()).unwrap_or(std::ptr::null_mut())
        }
    }
}

/// Have the compositor draw the visible windows into `surface` (the
/// encoder's input), width x height, sized 1280x720 logical; null stops it.
/// Returns once the compositor has taken it or let go: false when it will
/// not draw (no compositor, no EGL surface).
#[unsafe(no_mangle)]
pub extern "system" fn Java_me_phie_tawc_compositor_NativeBridge_nativeCastSurface(
    env: JNIEnv,
    _class: JClass,
    surface: JObject,
    width: jint,
    height: jint,
) -> jboolean {
    let window = if surface.is_null() {
        0
    } else if width <= 0 || height <= 0 {
        return JNI_FALSE;
    } else {
        // SAFETY: a live android.view.Surface; this takes a reference the compositor owns.
        let w = unsafe { ndk_sys::ANativeWindow_fromSurface(env.get_raw(), surface.as_raw()) };
        if w.is_null() {
            return JNI_FALSE;
        }
        w as usize
    };
    let (tx, rx) = std::sync::mpsc::channel();
    let event = crate::host::SurfaceEvent::Cast { native_window: window, width, height, response: tx };
    if !crate::host::send_surface_event(event) {
        if window != 0 {
            // SAFETY: the reference taken above, never handed over.
            unsafe { ndk_sys::ANativeWindow_release(window as *mut _) };
        }
        return JNI_FALSE;
    }
    // Waiting, so the encoder's Surface is not released while being drawn into.
    match rx.recv_timeout(Duration::from_secs(2)) {
        Ok(true) => JNI_TRUE,
        _ => JNI_FALSE,
    }
}

/// One access unit (Annex B, SPS/PPS before a key frame). False when the
/// cast has ended or failed: the app then stops.
#[unsafe(no_mangle)]
pub extern "system" fn Java_me_phie_tawc_compositor_NativeBridge_nativeCastSend(
    env: JNIEnv,
    _class: JClass,
    data: JByteArray,
    size: jint,
    key: jboolean,
    pts_us: jlong,
) -> jboolean {
    send(env, data, size, |c, bytes| c.send_video(bytes, key == JNI_TRUE, Duration::from_micros(pts_us.max(0) as u64)))
}

fn send(env: JNIEnv, data: JByteArray, size: jint, f: impl FnOnce(&Caster, &[u8]) -> Result<(), tawc_cast::Error>) -> jboolean {
    let slot = CASTER.lock().unwrap();
    let Some(c) = slot.as_ref() else { return JNI_FALSE };
    if let Some(why) = c.ended() {
        log::info!("cast: ended: {why}");
        return JNI_FALSE;
    }
    let mut buf = vec![0i8; size.max(0) as usize];
    if env.get_byte_array_region(&data, 0, &mut buf).is_err() {
        return JNI_FALSE;
    }
    // SAFETY: i8 and u8 have the same layout.
    let bytes = unsafe { std::slice::from_raw_parts(buf.as_ptr() as *const u8, buf.len()) };
    match f(c, bytes) {
        Ok(()) => JNI_TRUE,
        Err(e) => {
            log::warn!("cast: send: {e}");
            JNI_FALSE
        }
    }
}

/// One Opus packet. False when the cast has ended or failed.
#[unsafe(no_mangle)]
pub extern "system" fn Java_me_phie_tawc_compositor_NativeBridge_nativeCastSendAudio(
    env: JNIEnv,
    _class: JClass,
    data: JByteArray,
    size: jint,
    pts_us: jlong,
) -> jboolean {
    send(env, data, size, |c, bytes| c.send_audio(bytes, Duration::from_micros(pts_us.max(0) as u64)))
}

/// True once after the receiver asked for a key frame.
#[unsafe(no_mangle)]
pub extern "system" fn Java_me_phie_tawc_compositor_NativeBridge_nativeCastKeyRequest(_env: JNIEnv, _class: JClass) -> jboolean {
    match CASTER.lock().unwrap().as_ref() {
        Some(c) if c.take_key_request() => JNI_TRUE,
        _ => JNI_FALSE,
    }
}

/// Stop the receiver's mirroring app and close everything. Idempotent; blocks.
#[unsafe(no_mangle)]
pub extern "system" fn Java_me_phie_tawc_compositor_NativeBridge_nativeCastStop(_env: JNIEnv, _class: JClass) {
    let caster = CASTER.lock().unwrap().take();
    if let Some(c) = caster {
        c.stop();
    }
}
