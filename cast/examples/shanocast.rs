//! Host check against a receiver double: sends 10 s of solid colour to
//! ADDR (e.g. shanocast on :8010), switching red/blue every 2 s.
//! cargo run --features unverified --example shanocast -- 172.18.0.2:8010
//! Set ALL_KEY=1 to make every frame a key frame: shanocast's ffmpeg parser
//! chokes on openh264's tiny solid-colour P frames and stops acking after
//! ~30 frames, while all-key runs the full 10 s with the colours switching.
//! Opus silence (20 ms CELT frames) goes alongside, on the same clock,
//! unless NO_AUDIO is set.
use std::time::Duration;

use openh264::encoder::{Encoder, FrameType};
use openh264::formats::{RgbSliceU8, YUVBuffer};
use tawc_cast::{Caster, Video};

fn main() -> Result<(), tawc_cast::Error> {
    tracing_subscriber::fmt().with_env_filter("chromiacast=debug").init();
    let addr = std::env::args().nth(1).ok_or("usage: shanocast ADDR:PORT")?.parse()?;
    let (w, h) = (1280usize, 720usize);
    let c = Caster::start_unverified_for_testing(
        addr,
        Video { width: w as u32, height: h as u32, fps: 30, bit_rate: 4_000_000 },
    )?;
    let frames: Vec<YUVBuffer> = [[255u8, 0, 0], [0, 0, 255]]
        .iter()
        .map(|rgb| YUVBuffer::from_rgb8_source(RgbSliceU8::new(&rgb.repeat(w * h), (w, h))))
        .collect();
    let mut enc = Encoder::new()?;
    let tick = Duration::from_millis(33);
    let (mut sent, mut keys) = (0, 0);
    let mut audio_at = Duration::ZERO;
    for i in 0..300u32 {
        if let Some(why) = c.ended() {
            return Err(format!("frame {i}: {why}").into());
        }
        // Startup probes every 15 frames, as chromiacast's README asks.
        if c.take_key_request() || i % 15 == 0 || std::env::var_os("ALL_KEY").is_some() {
            enc.force_intra_frame();
        }
        let bs = enc.encode(&frames[(i / 60) as usize % 2])?;
        let key = match bs.frame_type() {
            FrameType::IDR | FrameType::I => true,
            FrameType::Skip => continue,
            _ => false,
        };
        c.send_video(&bs.to_vec(), key, tick * i).map_err(|e| format!("frame {i}: {e} ({:?})", c.ended()))?;
        while std::env::var_os("NO_AUDIO").is_none() && audio_at < tick * (i + 1) {
            c.send_audio(&[0xfc, 0xff, 0xfe], audio_at).map_err(|e| format!("audio: {e}"))?;
            audio_at += Duration::from_millis(20);
        }
        sent += 1;
        keys += key as u32;
        std::thread::sleep(tick);
    }
    eprintln!("sent {sent} frames ({keys} key), ended={:?}", c.ended());
    c.stop();
    Ok(())
}
