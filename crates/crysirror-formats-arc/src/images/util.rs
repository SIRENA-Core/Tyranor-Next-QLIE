use anyhow::{ensure, Context, Result};
use crysirror_image::{rgba_len, ImageSurface, MAX_DECODED_BYTES};
pub fn slice(b: &[u8], p: usize, n: usize) -> Result<&[u8]> {
    b.get(p..p.checked_add(n).context("image offset overflow")?)
        .context("truncated image")
}
pub fn u16le(b: &[u8], p: usize) -> Result<u16> {
    Ok(u16::from_le_bytes(slice(b, p, 2)?.try_into()?))
}
pub fn u32le(b: &[u8], p: usize) -> Result<u32> {
    Ok(u32::from_le_bytes(slice(b, p, 4)?.try_into()?))
}
pub fn u32be(b: &[u8], p: usize) -> Result<u32> {
    Ok(u32::from_be_bytes(slice(b, p, 4)?.try_into()?))
}
pub fn bounded(n: usize) -> Result<usize> {
    ensure!(n <= MAX_DECODED_BYTES, "image intermediate exceeds 64 MiB");
    Ok(n)
}
pub fn blank(w: u32, h: u32) -> Result<ImageSurface> {
    Ok(ImageSurface {
        width: w,
        height: h,
        rgba: vec![0; rgba_len(w, h)?],
    })
}
pub fn blit(
    dst: &mut ImageSurface,
    src: &ImageSurface,
    x: u32,
    y: u32,
    nontransparent: bool,
) {
    for sy in 0..src.height.min(dst.height.saturating_sub(y)) {
        for sx in 0..src.width.min(dst.width.saturating_sub(x)) {
            let a = ((sy * src.width + sx) * 4) as usize;
            let b = (((sy + y) * dst.width + sx + x) * 4) as usize;
            if !nontransparent || src.rgba[a + 3] != 0 {
                dst.rgba[b..b + 4].copy_from_slice(&src.rgba[a..a + 4]);
            }
        }
    }
}

pub fn raw(w: u32, h: u32, b: &[u8], channels: usize) -> Result<ImageSurface> {
    let len = rgba_len(w, h)?;
    let n = len / 4;
    ensure!([1, 2, 3, 4].contains(&channels), "unsupported pixel stride");
    let b = slice(b, 0, n * channels)?;
    let mut rgba = Vec::with_capacity(len);
    for p in b.chunks_exact(channels) {
        let c = match channels {
            1 => [p[0], p[0], p[0], 255],
            2 => color16(u16::from_le_bytes([p[0], p[1]]), false),
            3 => [p[2], p[1], p[0], 255],
            _ => [p[2], p[1], p[0], p[3]],
        };
        rgba.extend(c);
    }
    Ok(ImageSurface {
        width: w,
        height: h,
        rgba,
    })
}
pub fn color16(c: u16, alpha: bool) -> [u8; 4] {
    [
        ((c >> 7) & 248) as u8,
        ((c >> 2) & 248) as u8,
        ((c << 3) & 248) as u8,
        if !alpha || c & 0x8000 != 0 { 255 } else { 0 },
    ]
}
pub fn bits(b: &[u8], bit: &mut usize, n: usize) -> Result<u32> {
    let mut v = 0;
    for _ in 0..n {
        let byte = *b.get(*bit / 8).context("truncated image bitstream")?;
        v = (v << 1) | u32::from((byte >> (7 - *bit % 8)) & 1);
        *bit += 1;
    }
    Ok(v)
}
