//! Cast Streaming sender for Saya: the app hands in H.264 access units
//! (Annex B, from MediaCodec) and AAC frames, and this mirrors them to
//! one Cast receiver.
//! Protocol, auth and RTP are chromiacast's; this is only the session's life.

use std::net::{IpAddr, SocketAddr};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use bytes::Bytes;
use chromiacast::*;
use tokio::runtime::Runtime;

pub type Error = Box<dyn std::error::Error + Send + Sync>;

pub struct Video {
    pub width: u32,
    pub height: u32,
    pub fps: u32,
    // shortcut: one fixed bitrate, no congestion control; upgrade when
    // statistics() shows frames piling up on real Wi-Fi.
    pub bit_rate: u32,
}

pub struct Caster {
    rt: Runtime,
    conn: CastConnection,
    app: CastApp,
    session: SenderSession,
    video: StreamHandle,
    audio: Option<StreamHandle>,
    origin: Instant,
    key_wanted: Arc<AtomicBool>,
    ended: Arc<Mutex<Option<String>>>,
}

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
        let (conn, app, session, video, audio, key_wanted, ended) = rt.block_on(async {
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
            let offer = Offer::builder()
                .video(VideoStreamConfig {
                    codec: VideoCodec::H264,
                    max_bit_rate: v.bit_rate,
                    max_frame_rate: Framerate::new(v.fps, 1)?,
                    resolutions: vec![Resolution::new(v.width, v.height)?],
                    target_delay: Duration::from_millis(400),
                })
                // What tawc-audio plays: 48 kHz stereo.
                .audio(AudioStreamConfig {
                    codec: AudioCodec::Aac,
                    bit_rate: 128_000,
                    sample_rate: 48_000,
                    channels: 2,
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
            let key_wanted = Arc::new(AtomicBool::new(true));
            let ended = Arc::new(Mutex::new(None));
            let (k, e) = (key_wanted.clone(), ended.clone());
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
                        SenderEvent::NeedsKeyFrame { .. } | SenderEvent::PictureLoss { .. } => {
                            k.store(true, Ordering::Release)
                        }
                        SenderEvent::FatalError(err) => end(&e, err.to_string()),
                        SenderEvent::ReceiverTimedOut => end(&e, "receiver stopped acknowledging".into()),
                        _ => {}
                    }
                }
                end(&e, "stream closed".into());
            });
            // diagnostics: what the receiver itself says (app stopped, connection closed)
            let mut control = conn.subscribe();
            tokio::spawn(async move {
                while let Ok(ev) = control.recv().await {
                    log::info!("cast: control {ev:?}");
                }
            });
            Ok((conn, app, session, video, audio, key_wanted, ended))
        })?;
        Ok(Self { rt, conn, app, session, video, audio, origin: Instant::now(), key_wanted, ended })
    }

    /// One complete access unit. `pts` counts from the moment `start`
    /// returned, on the clock audio uses too; the first frame must be a key
    /// frame.
    pub fn send_video(&self, data: &[u8], key: bool, pts: Duration) -> Result<(), Error> {
        let dep = if key { FrameDependency::KeyFrame } else { FrameDependency::Delta };
        self.send(&self.video, dep, data, pts)
    }

    /// One AAC frame, `pts` as for video. Dropped when the receiver took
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
                self.key_wanted.store(true, Ordering::Release);
                Ok(())
            }
            Err(e) => Err(e.into()),
        }
    }

    /// True once after the receiver asked for a key frame (PLI, loss, or
    /// startup): the app then sets MediaCodec's PARAMETER_KEY_REQUEST_SYNC_FRAME.
    pub fn take_key_request(&self) -> bool {
        self.key_wanted.swap(false, Ordering::AcqRel)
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
/// gap, so they only grow, and start over at the present after a pause.
pub struct SampleClock {
    rate: u64,
    next: u64,
}

impl SampleClock {
    const GAP_US: u64 = 100_000;

    pub fn new(rate: u32) -> Self {
        Self { rate: rate as u64, next: 0 }
    }

    /// The time of `frames` frames arriving at `now_us`.
    pub fn next(&mut self, now_us: u64, frames: u32) -> u64 {
        if now_us.saturating_sub(self.next) > Self::GAP_US {
            self.next = now_us;
        }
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
    fn packets_follow_each_other_and_start_over_after_a_pause() {
        let mut c = SampleClock::new(48_000);
        assert_eq!(c.next(1_000_000, 480), 1_000_000);
        // Came early or a bit late: right after the last, 10 ms on.
        assert_eq!(c.next(1_005_000, 480), 1_010_000);
        assert_eq!(c.next(1_050_000, 480), 1_020_000);
        // A pause longer than 100 ms: the present.
        assert_eq!(c.next(2_000_000, 480), 2_000_000);
    }
}
