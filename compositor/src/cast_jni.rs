//! JNI glue for "cast the Linux screen" (the `tawc_cast` crate). The
//! compositor draws into an H.264 encoder's input Surface (AMediaCodec, here)
//! and a thread sends its access units; what tawc-audio plays comes in as PCM
//! (`nativeCastFeed`) and goes out as AAC. The app (saya/SayaCastScreen.kt)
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

use tawc_cast::{AccessUnits, AudioCodec, Caster, SampleClock, Video};

/// The one cast of the process.
enum State {
    Idle,
    /// `start` is connecting (seconds), not under the lock.
    Connecting,
    Casting(Session),
}

struct Session {
    caster: Arc<Caster>,
    /// Stops the video encoder's thread.
    halt: Arc<AtomicBool>,
    pump: JoinHandle<()>,
    /// None when there is no AAC encoder: video only.
    audio: Option<Audio>,
}

static STATE: Mutex<State> = Mutex::new(State::Idle);

/// Why a cast did not start or ended; what the user reads, in Japanese.
#[derive(Debug)]
enum CastError {
    BadSize,
    BadAddress(String),
    Busy,
    Connect(String),
    Encoder(String),
    NoCompositor,
    Ended(String),
}

impl std::fmt::Display for CastError {
    fn fmt(&self, f: &mut std::fmt::Formatter) -> std::fmt::Result {
        match self {
            Self::BadSize => write!(f, "解像度が正しくありません"),
            Self::BadAddress(a) => write!(f, "受信機のアドレスが正しくありません（{a}）"),
            Self::Busy => write!(f, "すでにキャストしています"),
            Self::Connect(e) => write!(f, "受信機につながりませんでした（{e}）"),
            Self::Encoder(e) => write!(f, "エンコーダを使えませんでした（{e}）"),
            Self::NoCompositor => write!(f, "Linux の画面が開いていません"),
            Self::Ended(e) => write!(f, "受信機との送信が切れました（{e}）"),
        }
    }
}

const FLAG_KEY_FRAME: u32 = 1;
const FLAG_CODEC_CONFIG: u32 = 2;
/// MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface.
const COLOR_FORMAT_SURFACE: i32 = 0x7F00_0789;
const AUDIO_RATE: i32 = 48_000;

struct Codec(MediaCodec);
// SAFETY: AMediaCodec may be called from any thread; each one here is used
// by one thread at a time (the pump's, or under STATE's lock).
unsafe impl Send for Codec {}

struct Audio {
    codec: Codec,
    clock: SampleClock,
    origin: u64,
    /// now_us() of the last PCM in, real or silence
    fed: u64,
    /// Packets dropped to catch up with the present (SampleClock), logged
    dropped: u32,
    /// AAC goes out with an ADTS header: an LG webOS TV played raw AAC silent.
    /// shortcut: not yet heard on a Dongle R 4K, which played raw AAC; check it there.
    adts: bool,
}

/// The 7-byte ADTS header of one AAC-LC frame, 48 kHz stereo, `len` bytes.
fn adts(len: usize) -> [u8; 7] {
    let n = len + 7;
    [0xFF, 0xF1, 0x4C, 0x80 | (n >> 11) as u8, (n >> 3) as u8, ((n & 7) << 5) as u8 | 0x1F, 0xFC]
}

/// CLOCK_MONOTONIC in µs: System.nanoTime's, and a Surface's frame times'.
fn now_us() -> u64 {
    let mut t = libc::timespec { tv_sec: 0, tv_nsec: 0 };
    // SAFETY: a valid timespec to fill.
    unsafe { libc::clock_gettime(libc::CLOCK_MONOTONIC, &mut t) };
    t.tv_sec as u64 * 1_000_000 + t.tv_nsec as u64 / 1_000
}

/// What tawc-audio plays, as either codec takes it.
fn audio_format(f: &mut MediaFormat) {
    f.set_i32("sample-rate", AUDIO_RATE);
    f.set_i32("channel-count", 2);
    f.set_i32("bitrate", 128_000);
}

fn encoder(mime: &str, set: impl FnOnce(&mut MediaFormat)) -> Result<Codec, CastError> {
    let codec = MediaCodec::from_encoder_type(mime).ok_or_else(|| CastError::Encoder(format!("no {mime}")))?;
    let mut format = MediaFormat::new();
    format.set_str("mime", mime);
    set(&mut format);
    codec
        .configure(&format, None, MediaCodecDirection::Encoder)
        .map_err(|e| CastError::Encoder(format!("{mime}: {e}")))?;
    Ok(Codec(codec))
}

/// `f` on the caster, unless the stream has already ended.
fn send(c: &Caster, f: impl FnOnce(&Caster) -> Result<(), tawc_cast::Error>) -> Result<(), CastError> {
    if let Some(why) = c.ended() {
        return Err(CastError::Ended(why));
    }
    f(c).map_err(|e| CastError::Ended(e.to_string()))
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

fn start(host: String, port: jint, v: Video) -> Result<(), CastError> {
    {
        let mut state = STATE.lock().unwrap();
        if !matches!(*state, State::Idle) {
            return Err(CastError::Busy);
        }
        *state = State::Connecting;
    }
    let r = connect(host, port, v);
    let mut state = STATE.lock().unwrap();
    match r {
        Ok(s) => {
            *state = State::Casting(s);
            Ok(())
        }
        Err(e) => {
            *state = State::Idle;
            Err(e)
        }
    }
}

/// Everything up to the frames flowing; undone again on failure.
fn connect(host: String, port: jint, v: Video) -> Result<Session, CastError> {
    let ip = host.parse().map_err(|_| CastError::BadAddress(host))?;
    let (width, height) = (v.width as i32, v.height as i32);
    let (fps, bit_rate) = (v.fps as i32, v.bit_rate as i32);
    #[cfg(feature = "cast-unverified")]
    let start = Caster::start_unverified_for_testing;
    #[cfg(not(feature = "cast-unverified"))]
    let start = Caster::start;
    let caster = start(std::net::SocketAddr::new(ip, port as u16), v)
        .map_err(|e| CastError::Connect(e.to_string()))?;
    let origin = now_us();
    let video = encoder("video/avc", |f| {
        f.set_i32("width", width);
        f.set_i32("height", height);
        f.set_i32("color-format", COLOR_FORMAT_SURFACE);
        f.set_i32("bitrate", bit_rate);
        f.set_i32("frame-rate", fps);
        // Scrolling made 50 frames a second of a 30 one: the encoder drops what is over.
        f.set_f32("max-fps-to-encoder", fps as f32);
        // A key frame a second until the receiver catches up; Cast can't take B frames.
        f.set_i32("i-frame-interval", 1);
        f.set_i32("max-bframes", 0);
        f.set_i32("priority", 0);
        // A still screen makes no frames; repeat so the receiver doesn't time out.
        f.set_i64("repeat-previous-frame-after", 100_000);
    });
    let video = video.and_then(|c| {
        let surface = c.0.create_input_surface().map_err(|e| CastError::Encoder(format!("surface: {e}")))?;
        c.0.start().map_err(|e| CastError::Encoder(e.to_string()))?;
        Ok((c, surface))
    });
    let (video, surface) = match video {
        Ok(v) => v,
        Err(e) => {
            caster.stop();
            return Err(e);
        }
    };
    let window = surface.ptr().as_ptr() as usize;
    // The compositor owns this reference now (host::Cast).
    std::mem::forget(surface);
    if !draw_into(window, width, height) {
        draw_into(0, 0, 0);
        let _ = video.0.stop();
        caster.stop();
        return Err(CastError::NoCompositor);
    }
    let caster = Arc::new(caster);
    let halt = Arc::new(AtomicBool::new(false));
    let (c, h) = (caster.clone(), halt.clone());
    let pump = match std::thread::Builder::new().name("saya-cast-enc".into()).spawn(move || pump(video, origin, c, h)) {
        Ok(t) => t,
        Err(e) => {
            // The closure, and with it the encoder and the clone, are gone.
            draw_into(0, 0, 0);
            if let Ok(c) = Arc::try_unwrap(caster) {
                c.stop();
            }
            return Err(CastError::Encoder(e.to_string()));
        }
    };
    // The codec the receiver took (tawc_cast's AUDIO).
    let aac = caster.audio_codec() == Some(AudioCodec::Aac);
    let audio = match caster.audio_codec() {
        Some(AudioCodec::Aac) => encoder("audio/mp4a-latm", |f| {
            f.set_i32("aac-profile", 2); // LC
            audio_format(f);
        }),
        Some(AudioCodec::Opus) => encoder("audio/opus", audio_format),
        // AudioCodec is non_exhaustive; AUDIO offers only these two.
        Some(c) => Err(CastError::Encoder(format!("{c:?} not offered"))),
        None => Err(CastError::Encoder("the receiver took no audio".into())),
    };
    let audio = audio
    .and_then(|c| c.0.start().map(|()| c).map_err(|e| CastError::Encoder(e.to_string())));
    let audio = match audio {
        Ok(codec) => Some(Audio { codec, clock: SampleClock::new(AUDIO_RATE as u32), origin, fed: now_us(), dropped: 0, adts: aac }),
        Err(e) => {
            log::warn!("cast: video only: {e}");
            None
        }
    };
    Ok(Session { caster, halt, pump, audio })
}

/// The video encoder's thread: each access unit to the receiver until
/// `halt`, or until the cast ends by itself, which the app then hears.
fn pump(video: Codec, origin: u64, caster: Arc<Caster>, halt: Arc<AtomicBool>) {
    let mut units = AccessUnits::default();
    // diagnostics: what went out, every 5 s
    let (mut sent, mut keys, mut bytes, mut last) = (0u32, 0u32, 0usize, std::time::Instant::now());
    let mut rate = caster.bit_rate();
    let why = loop {
        if last.elapsed() >= Duration::from_secs(5) {
            log::info!("cast: sent {sent} frames ({keys} key, {bytes} B) in 5 s at {rate} bit/s");
            (sent, keys, bytes, last) = (0, 0, 0, std::time::Instant::now());
        }
        if halt.load(Ordering::Acquire) {
            break None;
        }
        fill_silence();
        let b = match video.0.dequeue_output_buffer(Duration::from_millis(100)) {
            Ok(DequeuedOutputBufferInfoResult::Buffer(b)) => b,
            Ok(_) => continue,
            Err(e) => break Some(CastError::Encoder(e.to_string())),
        };
        let info = *b.info();
        let key = info.flags() & FLAG_KEY_FRAME != 0;
        let at = info.offset().max(0) as usize;
        let data = &b.buffer()[at..at + info.size().max(0) as usize];
        let unit = units.take(data, info.flags() & FLAG_CODEC_CONFIG != 0, key);
        let pts = Duration::from_micros((info.presentation_time_us().max(0) as u64).saturating_sub(origin));
        let _ = video.0.release_output_buffer(b, false);
        let Some(unit) = unit else { continue };
        (sent, keys, bytes) = (sent + 1, keys + key as u32, bytes + unit.len());
        if let Err(why) = send(&caster, |c| c.send_video(unit, key, pts)) {
            break Some(why);
        }
        if caster.take_key_request() {
            let mut p = MediaFormat::new();
            p.set_i32("request-sync", 0);
            let _ = video.0.set_parameters(p);
        }
        // What the receiver keeps up with (tawc_cast's RateControl).
        if caster.bit_rate() != rate {
            rate = caster.bit_rate();
            let mut p = MediaFormat::new();
            p.set_i32("video-bitrate", rate as i32);
            let _ = video.0.set_parameters(p);
        }
    };
    // Before the encoder goes: the compositor stops drawing into its Surface.
    draw_into(0, 0, 0);
    let _ = video.0.stop();
    if let Some(why) = why {
        log::info!("cast: ended: {why:?}");
        crate::cast_ended_from_native(&why.to_string());
    }
}

/// The receiver stops the mirroring app some 8 s after its audio stops
/// (a Dongle R 4K, when a song ended): while nothing plays, send silence.
fn fill_silence() {
    const QUIET_US: u64 = 200_000;
    let mut state = STATE.lock().unwrap();
    let State::Casting(Session { audio: Some(a), caster, .. }) = &mut *state else { return };
    let now = now_us();
    if now.saturating_sub(a.fed) > QUIET_US {
        if let Some((t, frames)) = a.clock.silence(now) {
            feed(a, caster, &vec![0u8; frames as usize * 4], t);
        }
    }
}

/// `pcm` timed from `t` (SampleClock), one buffer after another.
fn feed(a: &mut Audio, caster: &Caster, pcm: &[u8], t: u64) {
    a.fed = now_us();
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
        let t = t + (at / 4) as u64 * 1_000_000 / AUDIO_RATE as u64;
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
            if a.adts {
                let framed = [&adts(data.len())[..], data].concat();
                let _ = send(caster, |c| c.send_audio(&framed, pts));
            } else {
                let _ = send(caster, |c| c.send_audio(data, pts));
            }
        }
        let _ = a.codec.0.release_output_buffer(b, false);
    }
}

fn stop() {
    let session = {
        let mut state = STATE.lock().unwrap();
        // Connecting: that start finishes and is stopped by the next call.
        if !matches!(*state, State::Casting(_)) {
            return;
        }
        match std::mem::replace(&mut *state, State::Idle) {
            State::Casting(s) => s,
            _ => unreachable!(),
        }
    };
    let Session { caster, halt, pump, audio } = session;
    halt.store(true, Ordering::Release);
    let _ = pump.join();
    if let Some(a) = audio {
        let _ = a.codec.0.stop();
    }
    // The pump's clone went with its thread.
    if let Ok(c) = Arc::try_unwrap(caster) {
        c.stop();
    }
}

/// Connect to the receiver at host:port, open the streams and have the
/// compositor draw the visible windows into the encoder, width x height
/// (1280x720 logical). Null when casting, else why not, in Japanese.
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
    let r = if width <= 0 || height <= 0 {
        Err(CastError::BadSize)
    } else {
        let v = Video { width: width as u32, height: height as u32, fps: fps as u32, bit_rate: bit_rate as u32 };
        match env.get_string(&host) {
            Ok(h) => start(h.into(), port, v),
            Err(e) => Err(CastError::BadAddress(e.to_string())),
        }
    };
    match r {
        Ok(()) => std::ptr::null_mut(),
        Err(e) => {
            log::warn!("cast: {e:?}");
            env.new_string(e.to_string()).map(|s| s.into_raw()).unwrap_or(std::ptr::null_mut())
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
    let mut state = STATE.lock().unwrap();
    let State::Casting(Session { audio: Some(a), caster, .. }) = &mut *state else { return };
    let mut buf = vec![0i8; size.max(0) as usize];
    if env.get_byte_array_region(&data, offset, &mut buf).is_err() {
        return;
    }
    // SAFETY: i8 and u8 have the same layout.
    let pcm = unsafe { std::slice::from_raw_parts(buf.as_ptr() as *const u8, buf.len()) };
    match a.clock.next(now_us(), (pcm.len() / 4) as u32) {
        Some(t) => feed(a, caster, pcm, t),
        None => {
            a.dropped += 1;
            log::info!("cast: audio ahead of time, {} packets dropped so far", a.dropped);
        }
    }
}

/// Stop the receiver's mirroring app and close everything. Idempotent; blocks.
#[unsafe(no_mangle)]
pub extern "system" fn Java_me_phie_tawc_compositor_NativeBridge_nativeCastStop(_env: JNIEnv, _class: JClass) {
    stop();
}

/// Remote-control mode on or off for the cast that is on: the TV is the
/// screen and the phone a touchpad (host.rs's `Cast::remote`).
#[unsafe(no_mangle)]
pub extern "system" fn Java_me_phie_tawc_compositor_NativeBridge_nativeCastRemote(_env: JNIEnv, _class: JClass, on: bool) {
    crate::host::send_surface_event(crate::host::SurfaceEvent::CastRemote { on });
}
