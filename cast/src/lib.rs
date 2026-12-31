//! Cast Streaming sender for Saya: the app hands in H.264 access units
//! (Annex B, from MediaCodec) and AAC frames, and this mirrors them to
//! one Cast receiver.
//! Protocol, auth and RTP are chromiacast's; this is only the session's life.

use std::net::{IpAddr, SocketAddr};
use std::sync::atomic::{AtomicU32, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use bytes::Bytes;
use chromiacast::*;
pub use chromiacast::AudioCodec;
use tokio::runtime::Runtime;

pub type Error = Box<dyn std::error::Error + Send + Sync>;

pub struct Video {
    pub width: u32,
    pub height: u32,
    pub fps: u32,
    /// The most it sends; [`RateControl`] goes below while the receiver falls behind.
    pub bit_rate: u32,
}

pub struct Caster {
    rt: Runtime,
    conn: CastConnection,
    app: CastApp,
    session: SenderSession,
    video: StreamHandle,
    audio: Option<StreamHandle>,
    audio_codec: Option<AudioCodec>,
    origin: Instant,
    key: Arc<Mutex<KeyGate>>,
    bit_rate: Arc<AtomicU32>,
    ended: Arc<Mutex<Option<String>>>,
}

/// Why a stream ends when the receiver stops acknowledging (Wi-Fi too slow a
/// while); the app connects again on it (SayaCastScreen.kt).
pub const ACK_TIMEOUT: &str = "receiver stopped acknowledging";

/// The audio offered, in order of preference; the receiver takes one (the
/// answer's sendIndexes; audio streams come first in the offer). AAC first,
/// as Android's own cast: a Dongle R 4K played Opus far quieter. An LG webOS
/// TV takes AAC whatever the order.
const AUDIO: [AudioCodec; 2] = [AudioCodec::Aac, AudioCodec::Opus];

fn end(slot: &Mutex<Option<String>>, why: String) {
    slot.lock().unwrap().get_or_insert(why);
}

impl Caster {
    /// Connects (Cast device auth), launches the mirroring app and opens
    /// the video stream. Blocks; call off the UI thread.
    pub fn start(addr: SocketAddr, v: Video) -> Result<Self, Error> {
        Self::start_with(addr, v, false)
    }

    #[cfg(feature = "unverified")]
    pub fn start_unverified_for_testing(addr: SocketAddr, v: Video) -> Result<Self, Error> {
        Self::start_with(addr, v, true)
    }

    fn start_with(addr: SocketAddr, v: Video, _unverified: bool) -> Result<Self, Error> {
        let rt = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .thread_name("saya-cast")
            .enable_all()
            .build()?;
        let (conn, app, session, video, audio, audio_codec, key, bit_rate, ended) = rt.block_on(async {
            #[cfg(feature = "unverified")]
            let conn = if _unverified {
                CastConnection::connect_address_unverified_for_testing(addr).await?
            } else {
                CastConnection::connect_address(addr).await?
            };
            #[cfg(not(feature = "unverified"))]
            let conn = CastConnection::connect_address(addr).await?;
            if conn.get_app_availability(APP_MIRRORING).await? != AppAvailability::Available {
                return Err::<_, Error>("receiver does not offer screen mirroring".into());
            }
            let app = conn.launch(APP_MIRRORING).await?;
            log::info!("cast: launched {app:?}");
            if let Ok(st) = conn.status().await {
                log::info!("cast: receiver volume {:?}, muted {:?}", st.volume_level(), st.is_muted());
            }
            let mut offer = Offer::builder();
            for codec in AUDIO {
                // What tawc-audio plays: 48 kHz stereo.
                offer = offer.audio(AudioStreamConfig {
                    codec,
                    bit_rate: 128_000,
                    sample_rate: 48_000,
                    channels: 2,
                    target_delay: Duration::from_millis(400),
                });
            }
            let offer = offer
                .video(VideoStreamConfig {
                    codec: VideoCodec::H264,
                    max_bit_rate: v.bit_rate,
                    max_frame_rate: Framerate::new(v.fps, 1)?,
                    resolutions: vec![Resolution::new(v.width, v.height)?],
                    target_delay: Duration::from_millis(400),
                })
                .build()?;
            let answer = conn.exchange_offer(&offer, &app).await?;
            log::info!("cast: answer {answer:?}");
            let bind: IpAddr = if addr.is_ipv6() { "::".parse()? } else { "0.0.0.0".parse()? };
            let transport = UdpTransport::bind(SocketAddr::new(bind, 0)).await?;
            let (session, mut events) =
                SenderSession::start_address(&offer, &answer, addr, transport).await?;
            let video = session.video().ok_or("receiver rejected the video stream")?;
            // A receiver without speakers may take the video alone.
            let audio = session.audio();
            let audio_codec = answer.send_indexes.iter().find_map(|&i| AUDIO.get(i).copied());
            log::info!("cast: audio as {audio_codec:?}");
            let key = Arc::new(Mutex::new(KeyGate::default()));
            let bit_rate = Arc::new(AtomicU32::new(v.bit_rate));
            let ended = Arc::new(Mutex::new(None));
            let (k, r, e) = (key.clone(), bit_rate.clone(), ended.clone());
            let mut rate = RateControl::new(v.bit_rate, Instant::now());
            let mut said = Instant::now();
            tokio::spawn(async move {
                while let Some(ev) = events.recv().await {
                    if !matches!(
                        ev,
                        SenderEvent::FrameAcked { .. }
                            | SenderEvent::StatisticsUpdated(_)
                            | SenderEvent::PacketRetransmission { .. }
                    ) {
                        log::debug!("cast: {ev:?}");
                    }
                    match ev {
                        SenderEvent::NeedsKeyFrame { .. } | SenderEvent::PictureLoss { .. } => k.lock().unwrap().ask(),
                        SenderEvent::StatisticsUpdated(s) => {
                            // diagnostics: whether the receiver takes the audio too, every 5 s
                            if said.elapsed() >= Duration::from_secs(5) {
                                said = Instant::now();
                                if let Some(a) = &s.audio {
                                    log::info!("cast: audio {} packets sent, {} frames acked, {} NACKs, {:?} in flight",
                                        a.packets_sent, a.frames_acked, a.nack_count, a.in_flight_media_duration);
                                }
                            }
                            if let Some(n) = s.video.as_ref().and_then(|v| rate.update(v, Instant::now())) {
                                log::info!("cast: video {n} bit/s ({:?} in flight of {:?}, loss {:?}/256)",
                                    s.video.as_ref().map(|v| v.in_flight_media_duration),
                                    s.video.as_ref().map(|v| v.max_acceptable_in_flight_duration),
                                    s.video.as_ref().and_then(|v| v.fraction_lost));
                                r.store(n, Ordering::Release);
                            }
                        }
                        SenderEvent::FatalError(err) => end(&e, err.to_string()),
                        SenderEvent::ReceiverTimedOut => end(&e, ACK_TIMEOUT.into()),
                        _ => {}
                    }
                }
                end(&e, "stream closed".into());
            });
            // What the receiver itself says (app stopped, connection closed): its own
            // stop (the TV's user, or another sender) ends the cast before the
            // acknowledgements time out, so the app does not connect again.
            let mut control = conn.subscribe();
            let (ours, e) = (app.clone(), ended.clone());
            tokio::spawn(async move {
                while let Ok(ev) = control.recv().await {
                    log::info!("cast: control {ev:?}");
                    if matches!(&ev, ControlEvent::ApplicationStopped(a) if *a == ours) {
                        end(&e, "the receiver closed the mirroring".into());
                    }
                }
            });
            Ok((conn, app, session, video, audio, audio_codec, key, bit_rate, ended))
        })?;
        Ok(Self { rt, conn, app, session, video, audio, audio_codec, origin: Instant::now(), key, bit_rate, ended })
    }

    /// One complete access unit. `pts` counts from the moment `start`
    /// returned, on the clock audio uses too; the first frame must be a key
    /// frame.
    pub fn send_video(&self, data: &[u8], key: bool, pts: Duration) -> Result<(), Error> {
        let dep = if key { FrameDependency::KeyFrame } else { FrameDependency::Delta };
        self.send(&self.video, dep, data, pts)
    }

    /// The audio codec the receiver took, None for video only.
    pub fn audio_codec(&self) -> Option<AudioCodec> {
        self.audio.as_ref().and(self.audio_codec)
    }

    /// One Opus packet or AAC frame (as `audio_codec`), `pts` as for video. Dropped when the receiver took
    /// no audio.
    pub fn send_audio(&self, data: &[u8], pts: Duration) -> Result<(), Error> {
        match &self.audio {
            Some(a) => self.send(a, FrameDependency::KeyFrame, data, pts),
            None => Ok(()),
        }
    }

    fn send(&self, stream: &StreamHandle, dep: FrameDependency, data: &[u8], pts: Duration) -> Result<(), Error> {
        let frame = EncodedFrame::new(dep, Bytes::copy_from_slice(data), pts, self.origin + pts);
        match self.rt.block_on(stream.send(frame)) {
            Ok(_) => Ok(()),
            // The receiver fell behind: restart the chain from a key frame.
            Err(EnqueueError::ReachedIdSpanLimit) => {
                self.key.lock().unwrap().ask();
                Ok(())
            }
            Err(e) => Err(e.into()),
        }
    }

    /// True once after the receiver asked for a key frame (PLI, loss, or
    /// startup), at most once a second ([`KeyGate`]): the app then sets
    /// MediaCodec's PARAMETER_KEY_REQUEST_SYNC_FRAME.
    pub fn take_key_request(&self) -> bool {
        self.key.lock().unwrap().take(Instant::now())
    }

    /// The video bitrate to encode at now ([`RateControl`]): the app passes a
    /// change on as MediaCodec's PARAMETER_KEY_VIDEO_BITRATE.
    pub fn bit_rate(&self) -> u32 {
        self.bit_rate.load(Ordering::Acquire)
    }

    /// Why the stream ended (receiver gone, failure), or None while it runs.
    pub fn ended(&self) -> Option<String> {
        self.ended.lock().unwrap().clone()
    }

    /// Stops the mirroring app on the receiver and closes everything.
    pub fn stop(self) {
        let Self { rt, conn, app, session, .. } = self;
        rt.block_on(async {
            let _ = session.shutdown().await;
            let _ = conn.stop(&app).await;
            let _ = conn.close().await;
        });
    }
}

/// The key frames the receiver asks for, at most one a second. On a weak
/// Wi-Fi each lost packet asks again, and big key frames answering every
/// request lose more, until the receiver stops acknowledging (84 key frames
/// in 5 s, 23 Mbit/s, before an LG TV did).
#[derive(Default)]
pub struct KeyGate {
    wanted: bool,
    last: Option<Instant>,
}

impl KeyGate {
    const EVERY: Duration = Duration::from_secs(1);

    pub fn ask(&mut self) {
        self.wanted = true;
    }

    /// True when a key frame is wanted and the last was a second or more ago;
    /// a request that comes sooner waits.
    pub fn take(&mut self, now: Instant) -> bool {
        if !self.wanted || self.last.is_some_and(|l| now.duration_since(l) < Self::EVERY) {
            return false;
        }
        self.wanted = false;
        self.last = Some(now);
        true
    }
}

/// The video bitrate, from the receiver's feedback: 30 % down while unacknowledged
/// frames go past what the playout delay allows, or more than 5 % of the
/// packets are lost; 5 % back up a second while neither, to the offered maximum.
pub struct RateControl {
    max: u32,
    rate: u32,
    changed: Instant,
}

impl RateControl {
    const MIN: u32 = 500_000;

    pub fn new(max: u32, now: Instant) -> Self {
        Self { max, rate: max, changed: now }
    }

    /// The new bitrate, when it changes.
    pub fn update(&mut self, s: &StreamStatistics, now: Instant) -> Option<u32> {
        let allowed = s.max_acceptable_in_flight_duration;
        // An LG TV allowed 66 ms: a frame or two in flight, at 30 a second, is no pile-up.
        let piling = !allowed.is_zero() && s.in_flight_media_duration > allowed;
        let lossy = s.fraction_lost.is_some_and(|f| f > 13);
        let since = now.duration_since(self.changed);
        let next = if piling || lossy {
            if since < Duration::from_millis(500) {
                return None;
            }
            self.rate / 10 * 7
        } else {
            if since < Duration::from_secs(1) {
                return None;
            }
            self.rate / 100 * 105
        }
        .clamp(Self::MIN.min(self.max), self.max);
        if next == self.rate {
            return None;
        }
        self.rate = next;
        self.changed = now;
        Some(next)
    }
}

/// The H.264 encoder's output as Cast wants it: every key frame carries the
/// SPS/PPS, which the encoder gives only once, as its codec-config buffer.
#[derive(Default)]
pub struct AccessUnits {
    config: Vec<u8>,
    out: Vec<u8>,
}

impl AccessUnits {
    /// The access unit to send, or None for a config buffer.
    pub fn take(&mut self, data: &[u8], config: bool, key: bool) -> Option<&[u8]> {
        if config {
            self.config = data.to_vec();
            return None;
        }
        self.out.clear();
        if key {
            self.out.extend_from_slice(&self.config);
        }
        self.out.extend_from_slice(data);
        Some(&self.out)
    }
}

/// Times for PCM that comes in packets: each follows the last without a
/// gap, starting over at the present once that is 100 ms past. A packet that
/// would be over 30 ms ahead of the present is dropped instead: sound that
/// came late in a burst after a stall stayed that much behind the picture,
/// and lips show 50 ms. Silence only fills up to the present.
pub struct SampleClock {
    rate: u64,
    next: u64,
}

impl SampleClock {
    const GAP_US: u64 = 100_000;
    const AHEAD_US: u64 = 30_000;

    pub fn new(rate: u32) -> Self {
        Self { rate: rate as u64, next: 0 }
    }

    /// The time of `frames` frames arriving at `now_us`; None: drop them.
    pub fn next(&mut self, now_us: u64, frames: u32) -> Option<u64> {
        if now_us.saturating_sub(self.next) > Self::GAP_US {
            self.next = now_us;
        }
        if self.next.saturating_sub(now_us) > Self::AHEAD_US {
            return None;
        }
        Some(self.take(frames))
    }

    /// Silence from the last packet up to `now_us`: its time and frames.
    /// After a long pause, none: the next packet starts over.
    pub fn silence(&mut self, now_us: u64) -> Option<(u64, u32)> {
        let behind = now_us.saturating_sub(self.next);
        if behind > 1_000_000 {
            self.next = now_us;
            return None;
        }
        let frames = (behind * self.rate / 1_000_000) as u32;
        (frames > 0).then(|| (self.take(frames), frames))
    }

    fn take(&mut self, frames: u32) -> u64 {
        let t = self.next;
        self.next += frames as u64 * 1_000_000 / self.rate;
        t
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn key_frames_carry_the_config() {
        let mut u = AccessUnits::default();
        let sps = [0, 0, 0, 1, 0x67, 1, 0, 0, 0, 1, 0x68, 2];
        assert_eq!(u.take(&sps, true, false), None);
        let idr = [0, 0, 0, 1, 0x65, 9, 9];
        assert_eq!(u.take(&idr, false, true).unwrap(), [&sps[..], &idr].concat());
        let p = [0, 0, 0, 1, 0x41, 7];
        assert_eq!(u.take(&p, false, false).unwrap(), p);
        // A later, smaller key frame is still whole.
        let idr2 = [0, 0, 0, 1, 0x65];
        assert_eq!(u.take(&idr2, false, true).unwrap(), [&sps[..], &idr2].concat());
    }

    #[test]
    fn key_frames_at_most_once_a_second() {
        let t = Instant::now();
        let mut g = KeyGate::default();
        assert!(!g.take(t), "nothing asked");
        g.ask();
        assert!(g.take(t));
        g.ask();
        assert!(!g.take(t + Duration::from_millis(300)), "too soon");
        // The request waited, and is answered once the second is up.
        assert!(g.take(t + Duration::from_millis(1000)));
        assert!(!g.take(t + Duration::from_millis(3000)), "answered already");
    }

    fn stats(in_flight_ms: u64, allowed_ms: u64, lost: Option<u8>) -> StreamStatistics {
        let mut s = StreamStatistics::default();
        s.in_flight_media_duration = Duration::from_millis(in_flight_ms);
        s.max_acceptable_in_flight_duration = Duration::from_millis(allowed_ms);
        s.fraction_lost = lost;
        s
    }

    #[test]
    fn bitrate_falls_while_frames_pile_up_and_climbs_back() {
        let t = Instant::now();
        let ms = |n| t + Duration::from_millis(n);
        let mut r = RateControl::new(4_000_000, t);
        assert_eq!(r.update(&stats(400, 400, None), ms(2000)), None, "within what is allowed");
        assert_eq!(r.update(&stats(500, 400, None), ms(2100)), Some(2_800_000), "piling up");
        assert_eq!(r.update(&stats(500, 400, None), ms(2300)), None, "half a second between cuts");
        assert_eq!(r.update(&stats(500, 400, None), ms(2600)), Some(1_960_000));
        assert_eq!(r.update(&stats(0, 400, Some(40)), ms(3100)), Some(1_372_000), "losing packets");
        for n in 0..10 {
            r.update(&stats(500, 400, None), ms(4000 + n * 500));
        }
        assert_eq!(r.rate, 500_000, "never below the minimum");
        assert_eq!(r.update(&stats(0, 400, Some(2)), ms(9500)), Some(525_000), "back up");
        assert_eq!(r.update(&stats(0, 400, None), ms(10_000)), None, "a second between steps up");
        assert_eq!(r.update(&stats(50, 0, None), ms(10_500)), Some(551_250), "no RTT yet is no pile-up");
    }

    #[test]
    fn packets_follow_each_other_and_start_over_after_a_pause() {
        let mut c = SampleClock::new(48_000);
        assert_eq!(c.next(1_000_000, 480), Some(1_000_000));
        // Came early or a bit late: right after the last, 10 ms on.
        assert_eq!(c.next(1_005_000, 480), Some(1_010_000));
        assert_eq!(c.next(1_050_000, 480), Some(1_020_000));
        // A pause longer than 100 ms: the present.
        assert_eq!(c.next(2_000_000, 480), Some(2_000_000));
        // Silence fills only up to the present, and the sound goes on from there.
        assert_eq!(c.silence(2_300_000), Some((2_010_000, 13_920)));
        assert_eq!(c.next(2_310_000, 480), Some(2_300_000));
        assert_eq!(c.silence(2_305_000), None, "nothing to fill");
        // A burst: up to 30 ms ahead goes out, past that is dropped until time catches up.
        assert_eq!(c.next(2_310_000, 960), Some(2_310_000));
        assert_eq!(c.next(2_310_000, 960), Some(2_330_000));
        assert_eq!(c.next(2_310_000, 960), None);
        assert_eq!(c.next(2_330_000, 480), Some(2_350_000));
        // A long pause: no silence, the next packet starts over.
        assert_eq!(c.silence(9_000_000), None);
        assert_eq!(c.next(9_000_500, 480), Some(9_000_000));
    }
}
