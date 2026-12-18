use anyhow::{anyhow, Result};
use cpal::traits::{DeviceTrait, HostTrait, StreamTrait};
use cpal::{BufferSize, SampleFormat, SampleRate, Stream, StreamConfig};
use ringbuf::traits::{Consumer, Observer, Producer, Split};
use ringbuf::{HeapCons, HeapProd, HeapRb};
use serde::{Deserialize, Serialize};
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use tracing::{info, warn};

pub const SOURCE_SAMPLE_RATE: u32 = 48_000;
const RINGBUF_CAPACITY_SAMPLES: usize = 48_000; // 1 second max safety capacity

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AudioDeviceInfo {
    pub name: String,
    pub sample_rate: u32,
    pub channels: u16,
    pub is_virtual_cable: bool,
    pub is_default: bool,
    pub is_optimal_rate: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AudioSinkStatus {
    pub active_device: Option<String>,
    pub device_sample_rate: u32,
    pub device_channels: u16,
    pub is_virtual_cable: bool,
    pub is_optimal_rate: bool,
    pub vb_cable_installed: bool,
    pub stream_running: bool,
    pub error: Option<String>,
}

fn is_virtual_cable_name(name: &str) -> bool {
    let lower = name.to_lowercase();
    lower.contains("cable input")
        || lower.contains("vb-audio")
        || lower.contains("virtual audio")
        || lower.contains("voicemeeter")
        || lower.contains("virtual mic")
}

pub fn list_output_devices() -> Result<Vec<AudioDeviceInfo>> {
    let host = cpal::default_host();
    let default_name = host
        .default_output_device()
        .and_then(|d| d.name().ok());

    let mut out = Vec::new();
    let devices = host
        .output_devices()
        .map_err(|e| anyhow!("Failed to enumerate audio output devices: {}", e))?;

    for dev in devices {
        let Ok(name) = dev.name() else {
            continue;
        };
        let cfg = match dev.default_output_config() {
            Ok(c) => c,
            Err(_) => continue,
        };
        let sr = cfg.sample_rate().0;
        let ch = cfg.channels();
        let is_default = default_name.as_deref() == Some(name.as_str());
        let is_virtual = is_virtual_cable_name(&name);
        out.push(AudioDeviceInfo {
            name,
            sample_rate: sr,
            channels: ch,
            is_virtual_cable: is_virtual,
            is_default,
            is_optimal_rate: sr == SOURCE_SAMPLE_RATE,
        });
    }

    // Sort virtual cables to the top so VB-Cable is immediately visible & preferred
    out.sort_by(|a, b| {
        b.is_virtual_cable
            .cmp(&a.is_virtual_cable)
            .then_with(|| a.name.cmp(&b.name))
    });
    Ok(out)
}

/// Shared producer side used by the network/mic module to feed 48kHz mono f32 audio
pub struct AudioFeeder {
    prod: Mutex<HeapProd<f32>>,
    target_buffer_samples: Arc<AtomicUsize>,
    max_buffer_samples: Arc<AtomicUsize>,
    underruns: Arc<AtomicU32>,
    overruns: Arc<AtomicU32>,
    primed: Arc<AtomicBool>,
    buffered_samples: Arc<AtomicUsize>,
}

impl AudioFeeder {
    pub fn set_latency_profile_ms(&self, target_ms: u32) {
        let clamped = target_ms.clamp(5, 100);
        let target_samples = (SOURCE_SAMPLE_RATE as usize * clamped as usize) / 1000;
        // Allow up to 2.5x target before trimming excess drift
        let max_samples = (target_samples * 5) / 2 + 480;
        self.target_buffer_samples
            .store(target_samples, Ordering::Relaxed);
        self.max_buffer_samples
            .store(max_samples, Ordering::Relaxed);
    }

    pub fn push_pcm_f32(&self, samples: &[f32]) {
        if let Ok(mut prod) = self.prod.lock() {
            let occupied = prod.occupied_len();
            let max_allowed = self.max_buffer_samples.load(Ordering::Relaxed);

            // Prevent unbounded latency buildup if phone sends slightly faster than PC clock
            if occupied > max_allowed {
                self.overruns.fetch_add(1, Ordering::Relaxed);
                // Drop this frame cleanly to re-anchor latency to target
                self.buffered_samples.store(occupied, Ordering::Relaxed);
                return;
            }

            let pushed = prod.push_slice(samples);
            if pushed < samples.len() {
                self.overruns.fetch_add(1, Ordering::Relaxed);
            }
            let now_occ = prod.occupied_len();
            self.buffered_samples.store(now_occ, Ordering::Relaxed);
            if now_occ >= self.target_buffer_samples.load(Ordering::Relaxed) {
                self.primed.store(true, Ordering::Release);
            }
        }
    }

    pub fn clear(&self) {
        self.primed.store(false, Ordering::Release);
        self.buffered_samples.store(0, Ordering::Relaxed);
    }

    pub fn buffered_ms(&self) -> f32 {
        let samples = self.buffered_samples.load(Ordering::Relaxed);
        (samples as f32 * 1000.0) / SOURCE_SAMPLE_RATE as f32
    }

    pub fn target_ms(&self) -> f32 {
        let samples = self.target_buffer_samples.load(Ordering::Relaxed);
        (samples as f32 * 1000.0) / SOURCE_SAMPLE_RATE as f32
    }

    pub fn take_xrun_counts(&self) -> (u32, u32) {
        (
            self.underruns.swap(0, Ordering::Relaxed),
            self.overruns.swap(0, Ordering::Relaxed),
        )
    }
}

/// Extensible Windows AudioSink (currently WASAPI via cpal; future custom WaveRT driver plugs here)
pub struct WasapiAudioSink {
    stream: Option<Stream>,
    feeder: Arc<AudioFeeder>,
    status: AudioSinkStatus,
}

// SAFETY: Stream is only accessed behind Mutex on the managing thread/commands
unsafe impl Send for WasapiAudioSink {}

impl WasapiAudioSink {
    pub fn new(initial_target_ms: u32) -> (Self, Arc<AudioFeeder>) {
        let rb = HeapRb::<f32>::new(RINGBUF_CAPACITY_SAMPLES);
        let (prod, _cons) = rb.split();
        let target_samples = (SOURCE_SAMPLE_RATE as usize * initial_target_ms.clamp(5, 100) as usize) / 1000;
        let max_samples = (target_samples * 5) / 2 + 480;

        let feeder = Arc::new(AudioFeeder {
            prod: Mutex::new(prod),
            target_buffer_samples: Arc::new(AtomicUsize::new(target_samples)),
            max_buffer_samples: Arc::new(AtomicUsize::new(max_samples)),
            underruns: Arc::new(AtomicU32::new(0)),
            overruns: Arc::new(AtomicU32::new(0)),
            primed: Arc::new(AtomicBool::new(false)),
            buffered_samples: Arc::new(AtomicUsize::new(0)),
        });

        let devices = list_output_devices().unwrap_or_default();
        let vb_installed = devices.iter().any(|d| d.is_virtual_cable);

        let mut sink = Self {
            stream: None,
            feeder: feeder.clone(),
            status: AudioSinkStatus {
                active_device: None,
                device_sample_rate: SOURCE_SAMPLE_RATE,
                device_channels: 2,
                is_virtual_cable: false,
                is_optimal_rate: true,
                vb_cable_installed: vb_installed,
                stream_running: false,
                error: None,
            },
        };

        // Auto-select VB-Cable if present, otherwise leave ready on default output
        if let Some(vb) = devices.iter().find(|d| d.is_virtual_cable) {
            let _ = sink.select_device(Some(&vb.name));
        } else if let Some(def) = devices.iter().find(|d| d.is_default) {
            let _ = sink.select_device(Some(&def.name));
        }

        (sink, feeder)
    }

    pub fn status(&self) -> AudioSinkStatus {
        self.status.clone()
    }

    pub fn refresh_devices(&mut self) -> Result<Vec<AudioDeviceInfo>> {
        let devices = list_output_devices()?;
        self.status.vb_cable_installed = devices.iter().any(|d| d.is_virtual_cable);
        Ok(devices)
    }

    pub fn select_device(&mut self, device_name: Option<&str>) -> Result<AudioSinkStatus> {
        // Stop any existing stream first
        self.stream = None;
        self.status.stream_running = false;
        self.status.error = None;

        let host = cpal::default_host();
        let devices = list_output_devices().unwrap_or_default();
        self.status.vb_cable_installed = devices.iter().any(|d| d.is_virtual_cable);

        let target_device = if let Some(wanted) = device_name {
            host.output_devices()?
                .find(|d| d.name().ok().as_deref() == Some(wanted))
                .ok_or_else(|| anyhow!("Audio device '{}' not found", wanted))?
        } else {
            host.default_output_device()
                .ok_or_else(|| anyhow!("No default audio output device found"))?
        };

        let resolved_name = target_device.name()?;
        let default_cfg = target_device.default_output_config()?;
        let sample_format = default_cfg.sample_format();
        let dev_rate = default_cfg.sample_rate().0;
        let dev_channels = default_cfg.channels();

        // Create a fresh lock-free ring buffer and swap producer into feeder
        let rb = HeapRb::<f32>::new(RINGBUF_CAPACITY_SAMPLES);
        let (prod, cons) = rb.split();
        {
            let mut guard = self.feeder.prod.lock().unwrap();
            *guard = prod;
        }
        self.feeder.primed.store(false, Ordering::Release);
        self.feeder.buffered_samples.store(0, Ordering::Relaxed);

        // Request low-latency 5ms fixed buffer first (240 frames @ 48kHz), fallback to default
        let fixed_frames = ((dev_rate as f32 * 0.005).round() as u32).max(128);
        let low_lat_cfg = StreamConfig {
            channels: dev_channels,
            sample_rate: SampleRate(dev_rate),
            buffer_size: BufferSize::Fixed(fixed_frames),
        };
        let fallback_cfg = StreamConfig {
            channels: dev_channels,
            sample_rate: SampleRate(dev_rate),
            buffer_size: BufferSize::Default,
        };

        let stream = match self.build_stream(
            &target_device,
            sample_format,
            &low_lat_cfg,
            cons,
        ) {
            Ok(s) => {
                info!(
                    "WASAPI low-latency stream opened on '{}' ({} Hz, {} ch, {} frames)",
                    resolved_name, dev_rate, dev_channels, fixed_frames
                );
                s
            }
            Err(first_err) => {
                warn!(
                    "Fixed buffer failed on '{}' ({}), falling back to default WASAPI period",
                    resolved_name, first_err
                );
                // Re-create ringbuf since `cons` was moved
                let rb2 = HeapRb::<f32>::new(RINGBUF_CAPACITY_SAMPLES);
                let (prod2, cons2) = rb2.split();
                {
                    let mut guard = self.feeder.prod.lock().unwrap();
                    *guard = prod2;
                }
                self.build_stream(&target_device, sample_format, &fallback_cfg, cons2)?
            }
        };

        stream.play()?;
        self.stream = Some(stream);
        self.status = AudioSinkStatus {
            active_device: Some(resolved_name.clone()),
            device_sample_rate: dev_rate,
            device_channels: dev_channels,
            is_virtual_cable: is_virtual_cable_name(&resolved_name),
            is_optimal_rate: dev_rate == SOURCE_SAMPLE_RATE,
            vb_cable_installed: self.status.vb_cable_installed,
            stream_running: true,
            error: None,
        };

        Ok(self.status.clone())
    }

    fn build_stream(
        &self,
        device: &cpal::Device,
        sample_format: SampleFormat,
        config: &StreamConfig,
        cons: HeapCons<f32>,
    ) -> Result<Stream> {
        let channels = config.channels as usize;
        let dev_rate = config.sample_rate.0;
        let primed = self.feeder.primed.clone();
        let underruns = self.feeder.underruns.clone();
        let buffered_samples = self.feeder.buffered_samples.clone();

        let err_fn = |err| {
            warn!("Audio output stream error: {}", err);
        };

        let stream = match sample_format {
            SampleFormat::F32 => {
                let mut reader = ResamplingReader::new(cons, dev_rate, primed, underruns, buffered_samples);
                device.build_output_stream(
                    config,
                    move |data: &mut [f32], _| {
                        for frame in data.chunks_mut(channels) {
                            let s = reader.next_sample();
                            for ch in frame.iter_mut() {
                                *ch = s;
                            }
                        }
                    },
                    err_fn,
                    None,
                )?
            }
            SampleFormat::I16 => {
                let mut reader = ResamplingReader::new(cons, dev_rate, primed, underruns, buffered_samples);
                device.build_output_stream(
                    config,
                    move |data: &mut [i16], _| {
                        for frame in data.chunks_mut(channels) {
                            let s = (reader.next_sample().clamp(-1.0, 1.0) * 32767.0) as i16;
                            for ch in frame.iter_mut() {
                                *ch = s;
                            }
                        }
                    },
                    err_fn,
                    None,
                )?
            }
            SampleFormat::U16 => {
                let mut reader = ResamplingReader::new(cons, dev_rate, primed, underruns, buffered_samples);
                device.build_output_stream(
                    config,
                    move |data: &mut [u16], _| {
                        for frame in data.chunks_mut(channels) {
                            let s = ((reader.next_sample().clamp(-1.0, 1.0) * 0.5 + 0.5) * 65535.0) as u16;
                            for ch in frame.iter_mut() {
                                *ch = s;
                            }
                        }
                    },
                    err_fn,
                    None,
                )?
            }
            other => return Err(anyhow!("Unsupported audio sample format: {:?}", other)),
        };

        Ok(stream)
    }
}

/// Real-time audio reader with zero-latency pass-through at 48kHz,
/// linear resampling if device runs at another rate (e.g. 44.1kHz),
/// and smooth fade-to-zero on underrun (no clicks/pops).
struct ResamplingReader {
    cons: HeapCons<f32>,
    same_rate: bool,
    step: f64,
    phase: f64,
    prev: f32,
    curr: f32,
    last_out: f32,
    primed: Arc<AtomicBool>,
    underruns: Arc<AtomicU32>,
    buffered_samples: Arc<AtomicUsize>,
    was_active: bool,
}

impl ResamplingReader {
    fn new(
        cons: HeapCons<f32>,
        device_rate: u32,
        primed: Arc<AtomicBool>,
        underruns: Arc<AtomicU32>,
        buffered_samples: Arc<AtomicUsize>,
    ) -> Self {
        Self {
            cons,
            same_rate: device_rate == SOURCE_SAMPLE_RATE,
            step: SOURCE_SAMPLE_RATE as f64 / device_rate.max(8000) as f64,
            phase: 0.0,
            prev: 0.0,
            curr: 0.0,
            last_out: 0.0,
            primed,
            underruns,
            buffered_samples,
            was_active: false,
        }
    }

    #[inline]
    fn pop_or_fade(&mut self) -> Option<f32> {
        if !self.primed.load(Ordering::Acquire) {
            return None;
        }
        match self.cons.try_pop() {
            Some(s) => {
                self.was_active = true;
                self.buffered_samples
                    .store(self.cons.occupied_len(), Ordering::Relaxed);
                Some(s)
            }
            None => {
                if self.was_active {
                    self.underruns.fetch_add(1, Ordering::Relaxed);
                    self.was_active = false;
                }
                self.primed.store(false, Ordering::Release);
                self.buffered_samples.store(0, Ordering::Relaxed);
                None
            }
        }
    }

    #[inline]
    fn next_sample(&mut self) -> f32 {
        if self.same_rate {
            match self.pop_or_fade() {
                Some(s) => {
                    self.last_out = s;
                    s
                }
                None => {
                    // Smooth exponential decay to silence prevents audible clicks
                    self.last_out *= 0.92;
                    if self.last_out.abs() < 1e-5 {
                        self.last_out = 0.0;
                    }
                    self.last_out
                }
            }
        } else {
            self.phase += self.step;
            while self.phase >= 1.0 {
                self.phase -= 1.0;
                self.prev = self.curr;
                match self.pop_or_fade() {
                    Some(s) => self.curr = s,
                    None => {
                        self.curr *= 0.92;
                        if self.curr.abs() < 1e-5 {
                            self.curr = 0.0;
                        }
                    }
                }
            }
            let frac = self.phase as f32;
            let out = self.prev + (self.curr - self.prev) * frac;
            self.last_out = out;
            out
        }
    }
}
