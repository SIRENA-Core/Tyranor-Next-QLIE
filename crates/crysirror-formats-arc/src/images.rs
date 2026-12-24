// SPDX-License-Identifier: MPL-2.0
//! QLIE DPNG + standard image plugins (PNG with 16-bit strip, JPEG, WebP, BMP, DDS, TGA).
mod bitmap;
mod dds;
mod util;

use crate::common::Cursor;
use anyhow::{bail, ensure, Result};
use crysirror_image::{
    decode_standard, rgba_len, DecoderRegistry, ImageDecodeContext, ImageFormat, ImageSurface,
    MAX_DECODED_BYTES,
};
use std::sync::Arc;
use util::*;

const FORMATS: &[&str] = &[
    "qlie/dpng",
    "png/png",
    "jpeg/jpeg",
    "google/webp",
    "microsoft/bmp",
    "microsoft/dds",
    "truevision/tga",
];

struct Plugin {
    id: &'static str,
}

impl ImageFormat for Plugin {
    fn id(&self) -> &'static str {
        self.id
    }
    fn priority(&self) -> u8 {
        match self.id {
            "qlie/dpng" => 50,
            "truevision/tga" => 5,
            _ => 10,
        }
    }
    fn recognize(&self, path: &str, b: &[u8]) -> bool {
        match self.id {
            "qlie/dpng" => b.starts_with(b"DPNG"),
            "png/png" => b.starts_with(b"\x89PNG"),
            "jpeg/jpeg" => b.starts_with(b"\xff\xd8\xff"),
            "google/webp" => b.starts_with(b"RIFF") && b.get(8..12) == Some(b"WEBP"),
            "microsoft/bmp" => b.starts_with(b"BM") && b.get(6..10) == Some(&[0, 0, 0, 0]),
            "microsoft/dds" => b.starts_with(b"DDS "),
            "truevision/tga" => {
                path.rsplit_once('.')
                    .is_some_and(|(_, ext)| ext.eq_ignore_ascii_case("tga"))
                    && b.len() >= 18
            }
            _ => false,
        }
    }
    fn decode(&self, b: &[u8], ctx: &ImageDecodeContext<'_>) -> Result<ImageSurface> {
        ensure!(b.len() <= MAX_DECODED_BYTES, "encoded image exceeds 64 MiB");
        ensure!(self.recognize(ctx.path, b), "image does not match {}", self.id);
        match self.id {
            "qlie/dpng" => dpng(b, ctx),
            "png/png" => decode_png(b),
            "jpeg/jpeg" | "google/webp" => decode_standard(b),
            "microsoft/bmp" => bitmap::bmp(b),
            "microsoft/dds" => dds::decode(b),
            "truevision/tga" => bitmap::tga(b),
            _ => bail!("unknown image format {}", self.id),
        }
    }
}

pub fn image_format_ids() -> Vec<&'static str> {
    FORMATS.to_vec()
}

pub fn register_images(registry: &mut DecoderRegistry) -> Result<()> {
    for &id in FORMATS {
        registry.register_format(Arc::new(Plugin { id }))?;
    }
    Ok(())
}

fn dpng(b: &[u8], ctx: &ImageDecodeContext<'_>) -> Result<ImageSurface> {
    let mut c = Cursor::new(b);
    c.take(8)?;
    let count = c.le32()? as usize;
    ensure!(count <= 65536, "DPNG subimage count limit");
    let w = c.le32()?;
    let h = c.le32()?;
    let mut out = blank(w, h)?;
    for _ in 0..count {
        let x = c.le32()?;
        let y = c.le32()?;
        c.take(8)?;
        let size = bounded(c.le32()? as usize)?;
        c.take(8)?;
        if size > 0 {
            let image = ctx.decode_embedded("image.png", c.take(size)?)?;
            blit(&mut out, &image, x, y, false);
        }
    }
    Ok(out)
}

// Preserve libpng PNG_TRANSFORM_STRIP_16. image's generic to_rgba8 instead
// rescales/rounds all 16 bits; the original decoder discards the low byte.
fn decode_png(bytes: &[u8]) -> Result<ImageSurface> {
    if bytes.get(24) != Some(&16) {
        return decode_standard(bytes);
    }
    use image::ImageDecoder;
    let mut limits = image::io::Limits::default();
    limits.max_image_width = Some(8192);
    limits.max_image_height = Some(8192);
    limits.max_alloc = Some((2 * MAX_DECODED_BYTES) as u64);
    let decoder =
        image::codecs::png::PngDecoder::with_limits(std::io::Cursor::new(bytes), limits)?;
    let (w, h) = decoder.dimensions();
    let len = rgba_len(w, h)?;
    let channels = match decoder.color_type() {
        image::ColorType::L16 => 1,
        image::ColorType::La16 => 2,
        image::ColorType::Rgb16 => 3,
        image::ColorType::Rgba16 => 4,
        _ => bail!("unexpected PNG16 output layout"),
    };
    let size = usize::try_from(decoder.total_bytes())?;
    ensure!(
        size == len / 4 * channels * 2,
        "PNG16 decoder length mismatch"
    );
    let mut raw = vec![0; size];
    decoder.read_image(&mut raw)?;
    let mut rgba = Vec::with_capacity(len);
    for pixel in raw.chunks_exact(channels * 2) {
        let mut c = [0; 4];
        for (i, sample) in pixel.chunks_exact(2).enumerate() {
            c[i] = (u16::from_ne_bytes([sample[0], sample[1]]) >> 8) as u8;
        }
        rgba.extend(match channels {
            1 => [c[0], c[0], c[0], 255],
            2 => [c[0], c[0], c[0], c[1]],
            3 => [c[0], c[1], c[2], 255],
            _ => c,
        });
    }
    Ok(ImageSurface {
        width: w,
        height: h,
        rgba,
    })
}
