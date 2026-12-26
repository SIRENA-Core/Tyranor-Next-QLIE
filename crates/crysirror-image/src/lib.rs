// SPDX-License-Identifier: MPL-2.0
//! CPU-only image surfaces and decoder dispatch for QLIE. No GPU, window or VM policy.
#![forbid(unsafe_code)]

use anyhow::{Result, ensure};
use std::{collections::BTreeMap, io::Cursor, sync::Arc};

mod dds;
mod formats;
mod standard_encoding;
pub use formats::{ImageDecodeContext, ImageFormat, ImageSource};

pub mod affine_blend;
pub mod block_average;
pub mod box_blur_clamped;
pub mod box_downscale;
pub mod byte_sampling;
pub mod canvas_margins;
pub mod cosine_lens;
pub mod coverage_blur;
pub mod dual_texture;
pub mod effects;
pub mod gradient_overlay;
pub mod integer_color;
pub mod layer_ex;
pub mod luma_lookup;
pub mod masked_blur;
pub mod packed_yuv;
pub mod procedural_instances;
pub mod progress_curve;
pub mod rect_resample;
pub mod resize_byte;
pub mod rgb_lut;
pub mod shape_mask;
pub mod tiled_transform;
pub mod warp;
pub mod wave_displace;
pub mod wipe_mask;

pub mod buffer {
    pub use image::{
        DynamicImage, GenericImageView, GrayAlphaImage, ImageBuffer, LumaA, Rgb, Rgba, RgbaImage,
    };
}

pub const MAX_DECODED_BYTES: usize = 64 * 1024 * 1024;
pub const MAX_IMAGE_DIMENSION: u32 = 16384;

pub fn rgba_len(width: u32, height: u32) -> Result<usize> {
    ensure!(
        width > 0 && height > 0 && width <= MAX_IMAGE_DIMENSION && height <= MAX_IMAGE_DIMENSION,
        "image dimensions must be 1..{MAX_IMAGE_DIMENSION}"
    );
    let n = u64::from(width) * u64::from(height) * 4;
    ensure!(
        n <= MAX_DECODED_BYTES as u64,
        "decoded image exceeds 64 MiB"
    );
    Ok(n as usize)
}

pub fn swap_red_blue(bytes: &mut [u8]) -> Result<()> {
    ensure!(
        bytes.len().is_multiple_of(4),
        "invalid four-channel image length"
    );
    for pixel in bytes.as_chunks_mut::<4>().0 {
        pixel.swap(0, 2);
    }
    Ok(())
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ImageSurface {
    pub width: u32,
    pub height: u32,
    pub rgba: Vec<u8>,
}

impl ImageSurface {
    pub fn filled(width: u32, height: u32, color: [u8; 4]) -> Result<Self> {
        let len = rgba_len(width, height)?;
        let mut rgba = Vec::with_capacity(len);
        for _ in 0..(len / 4) {
            rgba.extend_from_slice(&color);
        }
        Ok(Self {
            width,
            height,
            rgba,
        })
    }

    pub fn validate(&self) -> Result<()> {
        ensure!(
            rgba_len(self.width, self.height)? == self.rgba.len(),
            "RGBA length mismatch"
        );
        Ok(())
    }

    /// Reverse stored scanlines in place without changing channels or alpha.
    pub fn flip_rows(&mut self) -> Result<()> {
        self.validate()?;
        let row = self.width as usize * 4;
        for y in 0..self.height as usize / 2 {
            let (first, last) = self.rgba.split_at_mut((self.height as usize - 1 - y) * row);
            first[y * row..][..row].swap_with_slice(&mut last[..row]);
        }
        Ok(())
    }
}

pub trait ImageDecoder: Send + Sync {
    fn decode(&self, bytes: &[u8]) -> Result<ImageSurface>;
}

pub fn decode_standard(bytes: &[u8]) -> Result<ImageSurface> {
    ensure!(
        bytes.len() <= MAX_DECODED_BYTES,
        "encoded image exceeds 64 MiB"
    );
    if bytes.starts_with(b"DDS ") {
        if let Some(surface) = dds::decode(bytes)? {
            return Ok(surface);
        }
    }
    let mut reader = image::io::Reader::new(Cursor::new(bytes)).with_guessed_format()?;
    let mut limits = image::io::Limits::default();
    limits.max_image_width = Some(8192);
    limits.max_image_height = Some(8192);
    limits.max_alloc = Some(MAX_DECODED_BYTES as u64);
    reader.limits(limits);
    let image = reader.decode()?.to_rgba8();
    let surface = ImageSurface {
        width: image.width(),
        height: image.height(),
        rgba: image.into_raw(),
    };
    surface.validate()?;
    Ok(surface)
}

struct Standard;
impl ImageDecoder for Standard {
    fn decode(&self, bytes: &[u8]) -> Result<ImageSurface> {
        decode_standard(bytes)
    }
}

#[derive(Clone)]
pub struct DecoderRegistry {
    decoders: BTreeMap<String, Arc<dyn ImageDecoder>>,
    formats: BTreeMap<&'static str, Arc<dyn ImageFormat>>,
}

impl Default for DecoderRegistry {
    fn default() -> Self {
        let mut this = Self {
            decoders: BTreeMap::new(),
            formats: BTreeMap::new(),
        };
        for extension in ["png", "jpg", "jpeg", "bmp", "dds", "tga", "webp", "gif"] {
            this.decoders.insert(extension.into(), Arc::new(Standard));
        }
        this
    }
}

impl DecoderRegistry {
    pub fn register(&mut self, extension: &str, decoder: Arc<dyn ImageDecoder>) -> Result<()> {
        ensure!(
            !extension.is_empty()
                && extension
                    .bytes()
                    .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit()),
            "invalid decoder extension"
        );
        ensure!(
            !self.decoders.contains_key(extension),
            "duplicate image decoder"
        );
        self.decoders.insert(extension.into(), decoder);
        Ok(())
    }

    pub fn decode(&self, path: &str, bytes: &[u8]) -> Result<ImageSurface> {
        self.decode_with(path, bytes, None, None, None)
    }
}

/// Encode a checked CPU surface as baseline JPEG; alpha is dropped.
pub fn encode_jpeg(surface: &ImageSurface, quality: u8) -> Result<Vec<u8>> {
    surface.validate()?;
    let rgb: Vec<u8> = surface
        .rgba
        .chunks_exact(4)
        .flat_map(|pixel| [pixel[0], pixel[1], pixel[2]])
        .collect();
    let mut out = Vec::new();
    image::codecs::jpeg::JpegEncoder::new_with_quality(&mut out, quality).encode(
        &rgb,
        surface.width,
        surface.height,
        image::ColorType::Rgb8,
    )?;
    Ok(out)
}

/// Encode a checked CPU surface for the shared immutable resource store.
pub fn encode_png(surface: &ImageSurface) -> Result<Vec<u8>> {
    encode_png_pixels(surface.width, surface.height, &surface.rgba)
}

/// Encode top-down RGBA8 pixels without materializing an owned image surface.
pub fn encode_png_pixels(width: u32, height: u32, pixels: &[u8]) -> Result<Vec<u8>> {
    use image::{ColorType, ImageEncoder};
    ensure!(rgba_len(width, height)? == pixels.len(), "RGBA length mismatch");
    let mut out = Vec::new();
    image::codecs::png::PngEncoder::new(&mut out)
        .write_image(pixels, width, height, ColorType::Rgba8)?;
    Ok(out)
}

#[derive(Clone, Copy)]
pub enum PngChannels {
    RedAsGray,
    Rgb,
    Rgba,
}

pub fn encode_png_channels(surface: &ImageSurface, channels: PngChannels) -> Result<Vec<u8>> {
    use image::{ColorType, ImageEncoder};
    use std::borrow::Cow;
    surface.validate()?;
    let (pixels, color): (Cow<'_, [u8]>, _) = match channels {
        PngChannels::Rgba => (Cow::Borrowed(&surface.rgba), ColorType::Rgba8),
        PngChannels::Rgb => (
            Cow::Owned(
                surface
                    .rgba
                    .chunks_exact(4)
                    .flat_map(|p| [p[0], p[1], p[2]])
                    .collect(),
            ),
            ColorType::Rgb8,
        ),
        PngChannels::RedAsGray => (
            Cow::Owned(surface.rgba.chunks_exact(4).map(|p| p[0]).collect()),
            ColorType::L8,
        ),
    };
    let mut out = Vec::new();
    image::codecs::png::PngEncoder::new(&mut out)
        .write_image(&pixels, surface.width, surface.height, color)?;
    Ok(out)
}

/// Header-only allocation hint for built-in image encodings.
pub fn encoded_dimensions_hint(bytes: &[u8]) -> Option<[u32; 2]> {
    if bytes.len() >= 20 && &bytes[..4] == b"DPNG" {
        let word = |at: usize| u32::from_le_bytes(bytes[at..at + 4].try_into().unwrap());
        let (width, height) = (word(12), word(16));
        if width > 0 && height > 0 {
            return Some([width, height]);
        }
    }
    let reader = image::io::Reader::new(std::io::Cursor::new(bytes))
        .with_guessed_format()
        .ok()?;
    if reader.format().is_none() {
        return None;
    }
    let (width, height) = reader.into_dimensions().ok()?;
    Some([width, height])
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn invalid_surfaces_and_unknown_formats_fail() {
        assert!(rgba_len(u32::MAX, 2).is_err());
        assert!(rgba_len(MAX_IMAGE_DIMENSION + 1, 1).is_err());
        assert_eq!(rgba_len(1200, 12000).unwrap(), 1200 * 12000 * 4);
        assert!(rgba_len(MAX_IMAGE_DIMENSION, MAX_IMAGE_DIMENSION).is_err());
        assert!(
            ImageSurface {
                width: 1,
                height: 1,
                rgba: vec![0; 3]
            }
            .validate()
            .is_err()
        );
        assert!(DecoderRegistry::default().decode("native.g00", &[]).is_err());
    }
    #[test]
    fn channels_and_registration() {
        let mut p = [1, 2, 3, 4];
        swap_red_blue(&mut p).unwrap();
        assert_eq!(p, [3, 2, 1, 4]);
        assert!(swap_red_blue(&mut [0; 3]).is_err());
        assert!(
            DecoderRegistry::default()
                .register("png", Arc::new(Standard))
                .is_err()
        );
    }
}
