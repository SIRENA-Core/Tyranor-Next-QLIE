// Copyright (c) 2026 CrySirror contributors.
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. A copy is available at https://mozilla.org/MPL/2.0/.
//! Shared CPU image effects required by QLIE resource filters and rules.
use crate::ImageSurface;
use anyhow::{Result, ensure};
use serde::{Deserialize, Serialize};

/// CPU pixel limit bounds scratch memory independently of the decoder budget.
pub const MAX_EFFECT_PIXELS: u64 = 12 * 1024 * 1024;

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(tag = "kind", rename_all = "snake_case", deny_unknown_fields)]
pub enum ImageEffect {
    DualTexture {
        spec: crate::dual_texture::DualTextureByte128,
    },
    AffineBlend {
        spec: crate::affine_blend::AffineBlendByte128,
    },
    GradientOverlay {
        spec: crate::gradient_overlay::GradientOverlayByte,
    },
    MaskedBlur {
        spec: crate::masked_blur::MaskedBlur,
    },
    BoxBlurClamped {
        spec: crate::box_blur_clamped::BoxBlurClamped,
    },
    WaveDisplace {
        spec: crate::wave_displace::WaveDisplaceByte128,
    },
    ResizeByte {
        spec: crate::resize_byte::ResizeByte128,
    },
    ShapeMask {
        spec: crate::shape_mask::ShapeMask,
    },
    RectResample {
        spec: crate::rect_resample::RectResample1024,
    },
    CosineLens {
        spec: crate::cosine_lens::CosineLensByte128,
    },
    IntegerColorMatrix {
        spec: crate::integer_color::ColorMatrixFixed,
    },
    IntegerColorModulation {
        spec: crate::integer_color::IntegerColorModulation,
    },
    LumaLookup {
        spec: crate::luma_lookup::LumaLookup,
    },
    RgbLookup {
        spec: crate::rgb_lut::RgbLookup,
    },
    TiledTransform {
        spec: crate::tiled_transform::TiledTransform,
    },
    ChannelRangeStretch {
        spec: crate::tiled_transform::ChannelRangeStretch,
    },
    BlockAverage {
        cell: [u16; 2],
    },
    CanvasMargins {
        margins: [i32; 4],
        fill: [u8; 4],
    },
    Flip {
        horizontal: bool,
        vertical: bool,
    },
}

impl ImageEffect {
    pub fn validate(&self) -> Result<()> {
        match self {
            Self::DualTexture { spec } => spec.validate()?,
            Self::AffineBlend { spec } => spec.validate()?,
            Self::GradientOverlay { spec } => spec.validate()?,
            Self::MaskedBlur { spec } => spec.validate()?,
            Self::BoxBlurClamped { spec } => spec.validate()?,
            Self::WaveDisplace { spec } => spec.validate()?,
            Self::ResizeByte { spec } => spec.validate()?,
            Self::ShapeMask { spec } => spec.validate()?,
            Self::RectResample { spec } => spec.validate()?,
            Self::CosineLens { spec } => spec.validate()?,
            Self::IntegerColorMatrix { spec } => spec.validate()?,
            Self::IntegerColorModulation { spec } => spec.validate()?,
            Self::LumaLookup { spec } => spec.validate()?,
            Self::RgbLookup { spec } => spec.validate()?,
            Self::TiledTransform { spec } => spec.validate()?,
            Self::ChannelRangeStretch { spec } => spec.validate()?,
            Self::BlockAverage { cell } => ensure!(
                cell.iter().all(|v| (1..=1024).contains(v)),
                "block average cell must be 1..1024"
            ),
            Self::CanvasMargins { margins, .. } => ensure!(
                margins.iter().all(|v| v.unsigned_abs() <= 8192),
                "canvas margin bounds"
            ),
            Self::Flip { .. } => (),
        }
        Ok(())
    }
}

impl ImageSurface {
    pub fn apply_effect(&self, effect: &ImageEffect) -> Result<Self> {
        self.apply_effect_cancellable(effect, &|| Ok(()))
    }

    pub fn apply_effect_cancellable(
        &self,
        effect: &ImageEffect,
        check: &dyn Fn() -> Result<()>,
    ) -> Result<Self> {
        self.validate()?;
        effect.validate()?;
        ensure!(
            u64::from(self.width) * u64::from(self.height) <= MAX_EFFECT_PIXELS,
            "image effect pixel budget"
        );
        check()?;
        match effect {
            ImageEffect::DualTexture { .. } | ImageEffect::AffineBlend { .. } => {
                anyhow::bail!("image effect requires its multi-image context")
            }
            ImageEffect::GradientOverlay { spec } => spec.apply(self, check),
            ImageEffect::MaskedBlur { spec } => spec.apply(self, check),
            ImageEffect::BoxBlurClamped { spec } => spec.apply(self, check),
            ImageEffect::WaveDisplace { spec } => spec.apply(self, check),
            ImageEffect::ResizeByte { spec } => spec.apply(self, check),
            ImageEffect::ShapeMask { spec } => spec.apply(self, check),
            ImageEffect::RectResample { spec } => spec.apply(self, check),
            ImageEffect::CosineLens { spec } => spec.apply(self, check),
            ImageEffect::IntegerColorMatrix { spec } => spec.apply(self, check),
            ImageEffect::IntegerColorModulation { spec } => spec.apply(self, check),
            ImageEffect::LumaLookup { spec } => spec.apply(self, check),
            ImageEffect::RgbLookup { spec } => spec.apply(self, check),
            ImageEffect::TiledTransform { spec } => spec.apply(self, check),
            ImageEffect::ChannelRangeStretch { spec } => spec.apply(self, check),
            ImageEffect::BlockAverage { cell } => self.block_average(*cell, check),
            ImageEffect::CanvasMargins { margins, fill } => {
                self.canvas_margins(*margins, *fill, check)
            }
            ImageEffect::Flip {
                horizontal,
                vertical,
            } => {
                let mut out = self.clone();
                let w = self.width as usize;
                let h = self.height as usize;
                for y in 0..h {
                    check()?;
                    let sy = if *vertical { h - 1 - y } else { y };
                    for x in 0..w {
                        let sx = if *horizontal { w - 1 - x } else { x };
                        let from = (sy * w + sx) * 4;
                        let at = (y * w + x) * 4;
                        out.rgba[at..at + 4].copy_from_slice(&self.rgba[from..from + 4]);
                    }
                }
                Ok(out)
            }
        }
    }
}
