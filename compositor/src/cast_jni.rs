//! JNI glue for "cast the Linux screen" (the `tawc_cast` crate). The
//! compositor draws into an H.264 encoder's input Surface (AMediaCodec, here)
//! and a thread sends its access units; what tawc-audio plays comes in as PCM
//! (`nativeCastFeed`) and goes out as Opus. The app (saya/SayaCastScreen.kt)
//! only starts, stops and hears when the cast ended by itself (`castEnded`).
//! One cast per process. `nativeCastStart` blocks while it connects.

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::thread::JoinHandle;
use std::time::Duration;

use jni::objects::{JByteArray, JClass, JString};
use jni::sys::{jint, jstring};
use jni::JNIEnv;
use ndk::media::media_codec::{
    DequeuedInputBufferResult, DequeuedOutputBufferInfoResult, MediaCodec, MediaCodecDirection,
};
use ndk::media::media_format::MediaFormat;

use tawc_cast::{AccessUnits, Caster, SampleClock, Video};

static CASTER: Mutex<Option<Caster>> = Mutex::new(None);
/// The video encoder's thread and what stops it.
static PUMP: Mutex<Option<(Arc<AtomicBool>, JoinHandle<()>)>> = Mutex::new(None);
static AUDIO: Mutex<Option<Audio>> = Mutex::new(None);

const FLAG_KEY_FRAME: u32 = 1;
const FLAG_CODEC_CONFIG: u32 = 2;
/// MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface.
const COLOR_FORMAT_SURFACE: i32 = 0x7F00_0789;
const AUDIO_RATE: i32 = 48_000;

struct Codec(MediaCodec);
// SAFETY: AMediaCodec may be called from any thread; each one here is used
// by one thread at a time (the pump's, or under AUDIO's lock).
unsafe impl Send for Codec {}

struct Audio {
    codec: Codec,
    clock: SampleClock,
    origin: u64,
}

/// CLOCK_MONOTONIC in µs: System.nanoTime's, and a Surface's frame times'.
fn now_us() -> u64 {
    let mut t = libc::timespec { tv_sec: 0, tv_nsec: 0 };
    // SAFETY: a valid timespec to fill.
    unsafe { libc::clock_gettime(libc::CLOCK_MONOTONIC, &mut t) };
    t.tv_sec as u64 * 1_000_000 + t.tv_nsec as u64 / 1_000
}

fn encoder(mime: &str, set: impl FnOnce(&mut MediaFormat)) -> Result<Codec, String> {
    let codec = MediaCodec::from_encoder_type(mime).ok_or_else(|| format!("no {mime} encoder"))?;
    let mut format = MediaFormat::new();
    format.set_str("mime", mime);
    set(&mut format);
    codec.configure(&format, None, MediaCodecDirection::Encoder).map_err(|e| format!("{mime}: {e}"))?;
    Ok(Codec(codec))
}

/// Hand to the casting session: `f` on the live Caster, or why there is none.
fn with_caster(f: impl FnOnce(&Caster) -> Result<(), tawc_cast::Error>) -> Result<(), String> {
    let slot = CASTER.lock().unwrap();
    let Some(c) = slot.as_ref() else { return Err("stopped".into()) };
    if let Some(why) = c.ended() {
        return Err(why);
    }
    f(c).map_err(|e| e.to_string())
}

/// Have the compositor draw the visible windows into `window` (owned; 0
/// stops), width x height. Returns once it has taken it or let go: false
/// when it will not draw (no compositor, no EGL surface).
fn draw_into(window: usize, width: i32, height: i32) -> bool {
    let (tx, rx) = std::sync::mpsc::channel();
    let event = crate::host::SurfaceEvent::Cast { native_window: window, width, height, response: tx };
    if !crate::host::send_surface_event(event) {
        if window != 0 {
            // SAFETY: the reference handed in, never handed over.
            unsafe { ndk_sys::ANativeWindow_release(window as *mut _) };
        }
        return false;
    }
    // Waiting, so the encoder's Surface is not released while being drawn into.
    rx.recv_timeout(Duration::from_secs(2)).unwrap_or(false)
}

fn start(env: &mut JNIEnv, host: &JString, port: jint, v: Video) -> Result<(), String> {
    if CASTER.lock().unwrap().is_some() {
        return Err("already casting".into());
    }
    let host: String = env.get_string(host).map_err(|e| e.to_string())?.into();
    let ip = host.parse().map_err(|_| format!("bad address {host}"))?;
    let (width, height) = (v.width as i32, v.height as i32);
    let (fps, bit_rate) = (v.fps as i32, v.bit_rate as i32);
    // Not under the lock: connecting takes seconds.
    let caster = Caster::start(std::net::SocketAddr::new(ip, port as u16), v).map_err(|e| e.to_string())?;
    let origin = now_us();
    {
        let mut slot = CASTER.lock().unwrap();
        if slot.is_some() {
            caster.stop();
            return Err("already casting".into());
        }
        *slot = Some(caster);
    }
    let video = encoder("video/avc", |f| {
        f.set_i32("width", width);
        f.set_i32("height", height);
        f.set_i32("color-format", COLOR_FORMAT_SURFACE);
        f.set_i32("bitrate", bit_rate);
        f.set_i32("frame-rate", fps);
        // A key frame a second until the receiver catches up; Cast can't take B frames.
        f.set_i32("i-frame-interval", 1);
        f.set_i32("max-bframes", 0);
        f.set_i32("priority", 0);
        // A still screen makes no frames; repeat so the receiver doesn't time out.
        f.set_i64("repeat-previous-frame-after", 100_000);
    });
    let video = video.and_then(|c| {
        let surface = c.0.create_input_surface().map_err(|e| format!("encoder surface: {e}"))?;
        c.0.start().map_err(|e| format!("encoder: {e}"))?;
        Ok((c, surface))
    });
    let (video, surface) = match video {
        Ok(v) => v,
        Err(e) => {
            stop();
            return Err(e);
        }
    };
    let window = surface.ptr().as_ptr() as usize;
    // The compositor owns this reference now (host::Cast).
    std::mem::forget(surface);
    if !draw_into(window, width, height) {
        draw_into(0, 0, 0);
        let _ = video.0.stop();
        stop();
        return Err("no compositor".into());
    }
    let halt = Arc::new(AtomicBool::new(false));
    let h = halt.clone();
    let thread = std::thread::Builder::new()
        .name("saya-cast-enc".into())
        .spawn(move || pump(video, origin, h))
        .map_err(|e| {
            draw_into(0, 0, 0);
            stop();
            e.to_string()
        })?;
    *PUMP.lock().unwrap() = Some((halt, thread));
    let audio = encoder("audio/opus", |f| {
        f.set_i32("sample-rate", AUDIO_RATE);
        f.set_i32("channel-count", 2);
        f.set_i32("bitrate", 128_000);
    })
    .and_then(|c| c.0.start().map(|()| c).map_err(|e| e.to_string()));
    match audio {
        Ok(codec) => *AUDIO.lock().unwrap() = Some(Audio { codec, clock: SampleClock::new(AUDIO_RATE as u32), origin }),
        Err(e) => log::warn!("cast: video only: {e}"),
    }
    Ok(())
}

/// The video encoder's thread: each access unit to the receiver until
/// `halt`, or until the cast ends by itself, which the app then hears.
fn pump(video: Codec, origin: u64, halt: Arc<AtomicBool>) {
    let mut units = AccessUnits::default();
    let why = loop {
        if halt.load(Ordering::Acquire) {
            break None;
        }
        let b = match video.0.dequeue_output_buffer(Duration::from_millis(100)) {
            Ok(DequeuedOutputBufferInfoResult::Buffer(b)) => b,
            Ok(_) => continue,
            Err(e) => break Some(format!("encoder: {e}")),
        };
        let info = *b.info();
        let key = info.flags() & FLAG_KEY_FRAME != 0;
        let at = info.offset().max(0) as usize;
        let data = &b.buffer()[at..at + info.size().max(0) as usize];
        let unit = units.take(data, info.flags() & FLAG_CODEC_CONFIG != 0, key);
        let pts = Duration::from_micros((info.presentation_time_us().max(0) as u64).saturating_sub(origin));
        let _ = video.0.release_output_buffer(b, false);
        let Some(unit) = unit else { continue };
        if let Err(why) = with_caster(|c| c.send_video(unit, key, pts)) {
            break Some(why);
        }
        let wanted = CASTER.lock().unwrap().as_ref().is_some_and(|c| c.take_key_request());
        if wanted {
            let mut p = MediaFormat::new();
            p.set_i32("request-sync", 0);
            let _ = video.0.set_parameters(p);
        }
    };
    // Before the encoder goes: the compositor stops drawing into its Surface.
    draw_into(0, 0, 0);
    let _ = video.0.stop();
    if let Some(why) = why {
        log::info!("cast: ended: {why}");
        crate::cast_ended_from_native(&why);
    }
}

fn feed(a: &mut Audio, pcm: &[u8]) {
    let mut at = 0;
    while at < pcm.len() {
        // shortcut: the encoder fell behind; the rest of this packet is lost.
        let Ok(DequeuedInputBufferResult::Buffer(mut b)) = a.codec.0.dequeue_input_buffer(Duration::from_millis(10)) else {
            break;
        };
        let buf = b.buffer_mut();
        let n = (pcm.len() - at).min(buf.len()) & !3;
        for (d, s) in buf.iter_mut().zip(&pcm[at..at + n]) {
            d.write(*s);
        }
        let t = a.clock.next(now_us(), (n / 4) as u32);
        let _ = a.codec.0.queue_input_buffer(b, 0, n, t, 0);
        if n == 0 {
            break;
        }
        at += n;
    }
    loop {
        let b = match a.codec.0.dequeue_output_buffer(Duration::ZERO) {
            Ok(DequeuedOutputBufferInfoResult::Buffer(b)) => b,
            Ok(DequeuedOutputBufferInfoResult::TryAgainLater) | Err(_) => return,
            Ok(_) => continue, // format or buffers changed
        };
        let info = *b.info();
        if info.flags() & FLAG_CODEC_CONFIG == 0 && info.size() > 0 {
            let at = info.offset().max(0) as usize;
            let data = &b.buffer()[at..at + info.size() as usize];
            let pts = Duration::from_micros((info.presentation_time_us().max(0) as u64).saturating_sub(a.origin));
            // A failed send is the video's to notice.
            let _ = with_caster(|c| c.send_audio(data, pts));
        }
        let _ = a.codec.0.release_output_buffer(b, false);
    }
}

fn stop() {
    let pump = PUMP.lock().unwrap().take();
    if let Some((halt, thread)) = pump {
        halt.store(true, Ordering::Release);
        let _ = thread.join();
    }
    if let Some(a) = AUDIO.lock().unwrap().take() {
        let _ = a.codec.0.stop();
    }
    let caster = CASTER.lock().unwrap().take();
    if let Some(c) = caster {
        c.stop();
    }
}

/// Connect to the receiver at host:port, open the streams and have the
/// compositor draw the visible windows into the encoder, width x height
/// (1280x720 logical). Null when casting, else why not.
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
    if width <= 0 || height <= 0 {
        return env.new_string("bad size").map(|s| s.into_raw()).unwrap_or(std::ptr::null_mut());
    }
    let v = Video { width: width as u32, height: height as u32, fps: fps as u32, bit_rate: bit_rate as u32 };
    match start(&mut env, &host, port, v) {
        Ok(()) => std::ptr::null_mut(),
        Err(e) => {
            log::warn!("cast: {e}");
            env.new_string(e).map(|s| s.into_raw()).unwrap_or(std::ptr::null_mut())
        }
    }
}

/// What the speaker plays: 48 kHz stereo 16-bit PCM, `size` bytes from `offset`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_me_phie_tawc_compositor_NativeBridge_nativeCastFeed(
    env: JNIEnv,
    _class: JClass,
    data: JByteArray,
    offset: jint,
    size: jint,
) {
    let mut slot = AUDIO.lock().unwrap();
    let Some(a) = slot.as_mut() else { return };
    let mut buf = vec![0i8; size.max(0) as usize];
    if env.get_byte_array_region(&data, offset, &mut buf).is_err() {
        return;
    }
    // SAFETY: i8 and u8 have the same layout.
    let pcm = unsafe { std::slice::from_raw_parts(buf.as_ptr() as *const u8, buf.len()) };
    feed(a, pcm);
}

/// Stop the receiver's mirroring app and close everything. Idempotent; blocks.
#[unsafe(no_mangle)]
pub extern "system" fn Java_me_phie_tawc_compositor_NativeBridge_nativeCastStop(_env: JNIEnv, _class: JClass) {
    stop();
}
