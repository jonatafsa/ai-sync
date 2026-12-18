use crate::audio::AudioFeeder;
use crate::crypto::{MediaChannel, MediaHeader};
use crate::modules::{ModuleDescriptor, ModuleStatus, SyncModule};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::sync::atomic::{AtomicBool, AtomicU32, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Instant;

const FLAG_MUTED: u8 = 0x01;
const FLAG_END_OF_STREAM: u8 = 0x02;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct MicTelemetry {
    pub streaming: bool,
    pub muted: bool,
    pub gain: f32,
    pub target_latency_ms: u32,
    pub buffer_ms: f32,
    pub vu_level: f32,
    pub peak_level: f32,
    pub jitter_ms: f32,
    pub packets_received: u64,
    pub packets_lost: u64,
    pub packet_loss_pct: f32,
    pub underruns: u32,
    pub overruns: u32,
}

struct MicStreamStats {
    last_seq: u64,
    packets_received: u64,
    packets_lost: u64,
    last_arrival: Option<Instant>,
    last_sender_ts_us: u64,
    jitter_ms: f32,
    last_frame: Vec<f32>,
    last_packet_at: Option<Instant>,
    total_underruns: u32,
    total_overruns: u32,
}

impl Default for MicStreamStats {
    fn default() -> Self {
        Self {
            last_seq: 0,
            packets_received: 0,
            packets_lost: 0,
            last_arrival: None,
            last_sender_ts_us: 0,
            jitter_ms: 0.0,
            last_frame: Vec::new(),
            last_packet_at: None,
            total_underruns: 0,
            total_overruns: 0,
        }
    }
}

pub struct MicModule {
    feeder: Arc<AudioFeeder>,
    streaming: AtomicBool,
    muted: AtomicBool,
    gain_bits: AtomicU32,
    target_latency_ms: AtomicU32,
    vu_bits: AtomicU32,
    peak_bits: AtomicU32,
    stats: Mutex<MicStreamStats>,
}

impl MicModule {
    pub fn new(feeder: Arc<AudioFeeder>, initial_latency_ms: u32) -> Self {
        feeder.set_latency_profile_ms(initial_latency_ms);
        Self {
            feeder,
            streaming: AtomicBool::new(false),
            muted: AtomicBool::new(false),
            gain_bits: AtomicU32::new(1.0f32.to_bits()),
            target_latency_ms: AtomicU32::new(initial_latency_ms),
            vu_bits: AtomicU32::new(0.0f32.to_bits()),
            peak_bits: AtomicU32::new(0.0f32.to_bits()),
            stats: Mutex::new(MicStreamStats::default()),
        }
    }

    pub fn set_muted(&self, muted: bool) {
        self.muted.store(muted, Ordering::Relaxed);
        if muted {
            self.vu_bits.store(0.0f32.to_bits(), Ordering::Relaxed);
            self.peak_bits.store(0.0f32.to_bits(), Ordering::Relaxed);
        }
    }

    pub fn is_muted(&self) -> bool {
        self.muted.load(Ordering::Relaxed)
    }

    pub fn set_gain(&self, gain: f32) {
        let clamped = gain.clamp(0.0, 2.5);
        self.gain_bits.store(clamped.to_bits(), Ordering::Relaxed);
    }

    pub fn gain(&self) -> f32 {
        f32::from_bits(self.gain_bits.load(Ordering::Relaxed))
    }

    pub fn set_latency_ms(&self, ms: u32) {
        let clamped = ms.clamp(10, 60);
        self.target_latency_ms.store(clamped, Ordering::Relaxed);
        self.feeder.set_latency_profile_ms(clamped);
    }

    pub fn telemetry(&self) -> MicTelemetry {
        let (u, o) = self.feeder.take_xrun_counts();
        let mut st = self.stats.lock().unwrap();
        st.total_underruns = st.total_underruns.saturating_add(u);
        st.total_overruns = st.total_overruns.saturating_add(o);

        // If no UDP packet arrived in > 400ms, decay VU meter smoothly
        let active_recently = st
            .last_packet_at
            .map(|t| t.elapsed().as_millis() < 400)
            .unwrap_or(false);
        let streaming = self.streaming.load(Ordering::Relaxed) && active_recently;
        if !active_recently {
            self.vu_bits.store(0.0f32.to_bits(), Ordering::Relaxed);
            self.peak_bits.store(0.0f32.to_bits(), Ordering::Relaxed);
        }

        let total = st.packets_received + st.packets_lost;
        let loss_pct = if total > 0 {
            (st.packets_lost as f32 * 100.0) / total as f32
        } else {
            0.0
        };

        MicTelemetry {
            streaming,
            muted: self.is_muted(),
            gain: self.gain(),
            target_latency_ms: self.target_latency_ms.load(Ordering::Relaxed),
            buffer_ms: self.feeder.buffered_ms(),
            vu_level: f32::from_bits(self.vu_bits.load(Ordering::Relaxed)),
            peak_level: f32::from_bits(self.peak_bits.load(Ordering::Relaxed)),
            jitter_ms: st.jitter_ms,
            packets_received: st.packets_received,
            packets_lost: st.packets_lost,
            packet_loss_pct: loss_pct,
            underruns: st.total_underruns,
            overruns: st.total_overruns,
        }
    }

    fn reset_stats(&self) {
        let mut st = self.stats.lock().unwrap();
        *st = MicStreamStats::default();
        self.feeder.clear();
        self.vu_bits.store(0.0f32.to_bits(), Ordering::Relaxed);
        self.peak_bits.store(0.0f32.to_bits(), Ordering::Relaxed);
    }

    /// Convert raw PCM16 LE bytes to f32, apply gain & soft-clip limiter, return (samples, rms, peak)
    pub fn decode_pcm16_with_gain(payload: &[u8], gain: f32, muted: bool) -> (Vec<f32>, f32, f32) {
        let sample_count = payload.len() / 2;
        if muted || sample_count == 0 {
            return (vec![0.0f32; sample_count], 0.0, 0.0);
        }

        let mut samples = Vec::with_capacity(sample_count);
        let mut sum_sq = 0.0f32;
        let mut peak = 0.0f32;

        for chunk in payload.chunks_exact(2) {
            let raw = i16::from_le_bytes([chunk[0], chunk[1]]);
            let mut s = (raw as f32 / 32768.0) * gain;
            // Gentle soft-clipping above 0.92 prevents harsh distortion on loud voice peaks
            if s.abs() > 0.92 {
                s = s.tanh();
            }
            let a = s.abs();
            if a > peak {
                peak = a;
            }
            sum_sq += s * s;
            samples.push(s);
        }

        let rms = (sum_sq / sample_count as f32).sqrt();
        // Perceptual VU scaling (maps speech comfortably into 0.0..1.0)
        let vu = (rms * 2.8).min(1.0);
        (samples, vu, peak.min(1.0))
    }
}

impl SyncModule for MicModule {
    fn descriptor(&self) -> ModuleDescriptor {
        ModuleDescriptor {
            id: "mic".into(),
            name: "Microfone Wi-Fi".into(),
            description: "Áudio 48 kHz PCM16 de ultrabaixa latência via UDP criptografado (Canal 0x01).".into(),
            status: ModuleStatus::Active,
            channel_id: Some(MediaChannel::Mic as u8),
        }
    }

    fn handle_control(&self, cmd: &str, payload: &Value) -> Option<Value> {
        match cmd {
            "start" => {
                self.reset_stats();
                self.streaming.store(true, Ordering::Relaxed);
                Some(serde_json::json!({
                    "type": "module_event",
                    "module": "mic",
                    "event": "state",
                    "streaming": true,
                    "muted": self.is_muted()
                }))
            }
            "stop" => {
                self.streaming.store(false, Ordering::Relaxed);
                self.feeder.clear();
                self.vu_bits.store(0.0f32.to_bits(), Ordering::Relaxed);
                self.peak_bits.store(0.0f32.to_bits(), Ordering::Relaxed);
                Some(serde_json::json!({
                    "type": "module_event",
                    "module": "mic",
                    "event": "state",
                    "streaming": false,
                    "muted": self.is_muted()
                }))
            }
            "set_mute" => {
                if let Some(m) = payload.get("muted").and_then(|v| v.as_bool()) {
                    self.set_muted(m);
                }
                None
            }
            "set_gain" => {
                if let Some(g) = payload.get("gain").and_then(|v| v.as_f64()) {
                    self.set_gain(g as f32);
                }
                None
            }
            _ => None,
        }
    }

    fn handle_media_packet(&self, header: &MediaHeader, payload: &[u8]) {
        if (header.flags & FLAG_END_OF_STREAM) != 0 {
            self.streaming.store(false, Ordering::Relaxed);
            self.feeder.clear();
            return;
        }

        let now = Instant::now();
        self.streaming.store(true, Ordering::Relaxed);

        let is_muted = self.is_muted() || (header.flags & FLAG_MUTED) != 0;
        let gain = self.gain();
        let (samples, vu, peak) = Self::decode_pcm16_with_gain(payload, gain, is_muted);

        self.vu_bits.store(vu.to_bits(), Ordering::Relaxed);
        self.peak_bits.store(peak.to_bits(), Ordering::Relaxed);

        let mut st = self.stats.lock().unwrap();
        st.last_packet_at = Some(now);

        // RFC 3550-style inter-arrival jitter tracking + packet loss concealment
        if let Some(prev_arrival) = st.last_arrival {
            let arrival_diff_us = now.duration_since(prev_arrival).as_micros() as i64;
            let sender_diff_us = header.timestamp_us.saturating_sub(st.last_sender_ts_us) as i64;
            let transit_diff_ms = (arrival_diff_us - sender_diff_us).abs() as f32 / 1000.0;
            // Clamp extreme spikes (e.g., after mute pause) so jitter stays meaningful
            let clamped = transit_diff_ms.min(80.0);
            st.jitter_ms += (clamped - st.jitter_ms) / 16.0;
        }
        st.last_arrival = Some(now);
        st.last_sender_ts_us = header.timestamp_us;

        if st.last_seq > 0 && header.seq > st.last_seq + 1 {
            let gap = header.seq - st.last_seq - 1;
            st.packets_lost = st.packets_lost.saturating_add(gap);
            // Simple PLC for 1-2 dropped packets: replay attenuated previous frame to avoid audio click
            if gap <= 2 && !st.last_frame.is_empty() && !is_muted {
                for g in 0..gap {
                    let atten = if g == 0 { 0.65f32 } else { 0.35f32 };
                    let concealed: Vec<f32> = st.last_frame.iter().map(|s| s * atten).collect();
                    self.feeder.push_pcm_f32(&concealed);
                }
            }
        }
        if header.seq > st.last_seq {
            st.last_seq = header.seq;
        }
        st.packets_received = st.packets_received.saturating_add(1);
        st.last_frame.clear();
        st.last_frame.extend_from_slice(&samples);
        drop(st);

        self.feeder.push_pcm_f32(&samples);
    }

    fn on_session_connected(&self) {
        self.reset_stats();
    }

    fn on_session_disconnected(&self) {
        self.streaming.store(false, Ordering::Relaxed);
        self.reset_stats();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_pcm16_decode_and_soft_clip() {
        let mut bytes = Vec::new();
        // 0.5 amplitude (16384) and full scale (32767)
        bytes.extend_from_slice(&16384i16.to_le_bytes());
        bytes.extend_from_slice(&32767i16.to_le_bytes());
        bytes.extend_from_slice(&(-32768i16).to_le_bytes());

        let (samples, vu, peak) = MicModule::decode_pcm16_with_gain(&bytes, 1.5, false);
        assert_eq!(samples.len(), 3);
        assert!((samples[0] - 0.75).abs() < 0.01);
        assert!(samples[1] <= 1.0 && samples[1] > 0.9);
        assert!(samples[2] >= -1.0 && samples[2] < -0.9);
        assert!(vu > 0.5);
        assert!(peak <= 1.0);

        // Muted produces zeros
        let (muted_samples, m_vu, m_peak) = MicModule::decode_pcm16_with_gain(&bytes, 1.5, true);
        assert!(muted_samples.iter().all(|&s| s == 0.0));
        assert_eq!(m_vu, 0.0);
        assert_eq!(m_peak, 0.0);
    }
}
