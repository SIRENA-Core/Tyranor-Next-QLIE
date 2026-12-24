// SPDX-License-Identifier: MPL-2.0
//! Shared client bus sends and return routing for prepared late reverberation.
//! Implements an allocation-free 8-line Hadamard FDN stereo reverberator directly
//! without external acoustics/HRTF/raycasting dependencies.
use crate::mixer::Bus;
use anyhow::{ensure, Result};
use serde::{Deserialize, Serialize};
use std::{collections::BTreeSet, sync::Arc};

/// Authored late-reverb parameters.
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(default, deny_unknown_fields)]
pub struct ReverbSpec {
    /// FDN delay scale in metres, 1..50.
    pub room_size_metres: f64,
    /// Approximate time to -60 dB in seconds, 0.1..20.
    pub decay_seconds: f64,
    /// High-frequency damping, 0..1.
    pub damping: f64,
}
impl Default for ReverbSpec {
    fn default() -> Self {
        Self {
            room_size_metres: 10.,
            decay_seconds: 1.5,
            damping: 0.5,
        }
    }
}
impl ReverbSpec {
    pub fn validate(&self) -> Result<()> {
        ensure!(
            self.room_size_metres.is_finite() && (1. ..=50.).contains(&self.room_size_metres),
            "reverb room size must be 1..50 metres"
        );
        ensure!(
            self.decay_seconds.is_finite() && (0.1..=20.).contains(&self.decay_seconds),
            "reverb decay must be 0.1..20 seconds"
        );
        ensure!(
            self.damping.is_finite() && (0. ..=1.).contains(&self.damping),
            "reverb damping must be 0..1"
        );
        Ok(())
    }
}

/// 8-line Hadamard feedback delay network stereo late reverberator.
/// All delay lines allocate inside `prepare`; `process_frame` is allocation-free.
pub struct LateReverb {
    lines: [Vec<f32>; 8],
    pos: [usize; 8],
    gains: [f32; 8],
    lp_state: [f32; 8],
    damp: f32,
    rate: u32,
    spec: ReverbSpec,
    storage: Option<Arc<dyn Send + Sync>>,
}
impl LateReverb {
    pub fn prepare(rate: u32, spec: ReverbSpec) -> Result<Self> {
        spec.validate()?;
        ensure!((8000..=192000).contains(&rate), "reverb sample rate");
        // Mutually prime base delay times in ms scaled by room size (10m = 1.0x).
        const BASE_MS: [f64; 8] = [23.1, 29.3, 35.9, 41.7, 47.3, 53.1, 61.9, 71.3];
        let scale = (spec.room_size_metres / 10.0).clamp(0.25, 3.0);
        let mut lines: [Vec<f32>; 8] = Default::default();
        let mut gains = [0.0f32; 8];
        for i in 0..8 {
            let delay_s = (BASE_MS[i] * 0.001 * scale).max(0.001);
            let len = ((delay_s * f64::from(rate)).round() as usize).clamp(16, 65536);
            lines[i].try_reserve_exact(len)?;
            lines[i].resize(len, 0.0);
            let actual_s = len as f64 / f64::from(rate);
            // RT60 gain: 10^(-3 * delay / decay)
            gains[i] = 10.0_f64.powf(-3.0 * actual_s / spec.decay_seconds).clamp(0.0, 0.995) as f32;
        }
        Ok(Self {
            lines,
            pos: [0; 8],
            gains,
            lp_state: [0.0; 8],
            damp: (spec.damping as f32).clamp(0.0, 0.95),
            rate,
            spec,
            storage: None,
        })
    }
    pub fn sample_rate(&self) -> u32 {
        self.rate
    }
    pub fn spec(&self) -> &ReverbSpec {
        &self.spec
    }
    pub fn retain_storage(&mut self, receipt: Arc<dyn Send + Sync>) {
        self.storage = Some(receipt);
    }
    pub fn process_frame(&mut self, frame: [f32; 2]) -> Result<[f32; 2]> {
        ensure!(
            frame.iter().all(|x| x.is_finite()),
            "nonfinite reverb input"
        );
        let mut y = [0.0f32; 8];
        for i in 0..8 {
            let sample = self.lines[i][self.pos[i]];
            let filtered = sample * (1.0 - self.damp) + self.lp_state[i] * self.damp;
            self.lp_state[i] = filtered;
            y[i] = filtered * self.gains[i];
        }
        // Orthonormal 8x8 Walsh-Hadamard mixing (factor 1/sqrt(8)).
        let mut h = y;
        let mut step = 1;
        while step < 8 {
            let mut i = 0;
            while i < 8 {
                for j in 0..step {
                    let a = h[i + j];
                    let b = h[i + j + step];
                    h[i + j] = a + b;
                    h[i + j + step] = a - b;
                }
                i += step * 2;
            }
            step *= 2;
        }
        const INV_SQRT8: f32 = 0.35355339;
        let in_l = frame[0] * 0.5;
        let in_r = frame[1] * 0.5;
        for i in 0..8 {
            let inject = if i % 2 == 0 { in_l } else { in_r };
            let next = h[i] * INV_SQRT8 + inject;
            self.lines[i][self.pos[i]] = if next.abs() < 1e-24 { 0.0 } else { next };
            self.pos[i] += 1;
            if self.pos[i] >= self.lines[i].len() {
                self.pos[i] = 0;
            }
        }
        let l = (y[0] + y[2] + y[4] + y[6]) * 0.35;
        let r = (y[1] + y[3] + y[5] + y[7]) * 0.35;
        ensure!(l.is_finite() && r.is_finite(), "nonfinite reverb output");
        Ok([l, r])
    }
}

/// One post-fader bus send. Muted input buses send silence; Master is excluded.
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct ReverbSend {
    pub bus: Bus,
    pub gain: f32,
}
/// Authored late-reverb routing. The return never feeds back into its own send.
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(default, deny_unknown_fields)]
pub struct ReverbSettings {
    pub room: ReverbSpec,
    pub sends: Vec<ReverbSend>,
    pub return_bus: Bus,
    pub wet_gain: f32,
}
impl Default for ReverbSettings {
    fn default() -> Self {
        Self {
            room: Default::default(),
            sends: vec![ReverbSend {
                bus: Bus::Sfx,
                gain: 0.2,
            }],
            return_bus: Bus::Ambient,
            wet_gain: 1.,
        }
    }
}
impl ReverbSettings {
    pub fn validate(&self) -> Result<()> {
        self.room.validate()?;
        ensure!(
            self.return_bus != Bus::Master
                && self.wet_gain.is_finite()
                && (0. ..=1.).contains(&self.wet_gain),
            "invalid reverb return"
        );
        ensure!(self.sends.len() <= 5, "reverb send limit");
        let mut seen = BTreeSet::new();
        for send in &self.sends {
            ensure!(
                send.bus != Bus::Master
                    && send.bus != self.return_bus
                    && seen.insert(send.bus)
                    && send.gain.is_finite()
                    && (0. ..=1.).contains(&send.gain),
                "invalid reverb send"
            );
        }
        Ok(())
    }
}

pub struct PreparedReverb {
    pub(crate) dsp: LateReverb,
    pub(crate) settings: ReverbSettings,
    pub(crate) input: [f32; 2],
}
impl PreparedReverb {
    pub fn prepare(rate: u32, settings: ReverbSettings) -> Result<Self> {
        settings.validate()?;
        Ok(Self {
            dsp: LateReverb::prepare(rate, settings.room.clone())?,
            settings,
            input: [0.; 2],
        })
    }
    pub fn sample_rate(&self) -> u32 {
        self.dsp.sample_rate()
    }
    pub fn settings(&self) -> &ReverbSettings {
        &self.settings
    }
    pub fn retain_storage(&mut self, receipt: Arc<dyn Send + Sync>) {
        self.dsp.retain_storage(receipt);
    }
    pub(crate) fn send(&self, bus: Bus) -> f32 {
        self.settings
            .sends
            .iter()
            .find(|s| s.bus == bus)
            .map_or(0., |s| s.gain)
    }
}
