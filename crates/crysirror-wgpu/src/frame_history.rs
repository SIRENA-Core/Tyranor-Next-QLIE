// SPDX-License-Identifier: MPL-2.0
//! GPU texture readback helper and unsupported mesh frame-history stub for QLIE-only builds.
use super::*;
use crysirror_core::service::{MeshFrameHistory, MeshFrameHistoryProvider};
use std::sync::mpsc;

pub(super) struct UnsupportedHistory;
impl MeshFrameHistoryProvider for UnsupportedHistory {
    fn client(
        self: Arc<Self>,
        _: ClientId,
    ) -> crysirror_core::Result<Arc<dyn MeshFrameHistory>> {
        Err(crysirror_core::Error::Unsupported(
            "mesh frame-history is not enabled in QLIE build",
        ))
    }
    fn registered(&self, _: ClientId, _: u32) -> bool {
        false
    }
}

pub(super) fn read_texture(
    gpu: &Gpu,
    texture: &wgpu::Texture,
    width: u32,
    height: u32,
) -> Result<image::RgbaImage> {
    let format = texture.format();
    ensure!(
        matches!(
            format,
            wgpu::TextureFormat::Rgba8UnormSrgb
                | wgpu::TextureFormat::Bgra8UnormSrgb
                | wgpu::TextureFormat::Rgba8Unorm
                | wgpu::TextureFormat::Bgra8Unorm
        ),
        "unsupported RGBA8 readback source format: {format:?}"
    );
    crysirror_image::rgba_len(width, height)?;
    let stride = (width * 4).div_ceil(wgpu::COPY_BYTES_PER_ROW_ALIGNMENT)
        * wgpu::COPY_BYTES_PER_ROW_ALIGNMENT;
    let buffer = gpu.device.create_buffer(&wgpu::BufferDescriptor {
        label: Some("capture readback"),
        size: u64::from(stride) * u64::from(height),
        usage: wgpu::BufferUsages::COPY_DST | wgpu::BufferUsages::MAP_READ,
        mapped_at_creation: false,
    });
    let mut enc = gpu.device.create_command_encoder(&Default::default());
    enc.copy_texture_to_buffer(
        texture.as_image_copy(),
        wgpu::TexelCopyBufferInfo {
            buffer: &buffer,
            layout: wgpu::TexelCopyBufferLayout {
                offset: 0,
                bytes_per_row: Some(stride),
                rows_per_image: Some(height),
            },
        },
        wgpu::Extent3d {
            width,
            height,
            depth_or_array_layers: 1,
        },
    );
    let submission = gpu.queue.submit([enc.finish()]);
    let slice = buffer.slice(..);
    let (tx, rx) = mpsc::channel();
    slice.map_async(wgpu::MapMode::Read, move |result| {
        let _ = tx.send(result);
    });
    gpu.device
        .poll(wgpu::PollType::Wait {
            submission_index: Some(submission),
            timeout: Some(std::time::Duration::from_secs(20)),
        })
        .context("GPU readback completion timeout")?;
    rx.recv_timeout(std::time::Duration::from_secs(5))
        .context("GPU readback callback missing")??;
    let data = slice.get_mapped_range()?;
    let mut pixels = Vec::with_capacity(width as usize * height as usize * 4);
    for row in data.chunks_exact(stride as usize).take(height as usize) {
        pixels.extend_from_slice(&row[..width as usize * 4]);
    }
    drop(data);
    buffer.unmap();
    if matches!(
        format,
        wgpu::TextureFormat::Bgra8UnormSrgb | wgpu::TextureFormat::Bgra8Unorm
    ) {
        for p in pixels.chunks_exact_mut(4) {
            p.swap(0, 2);
        }
    }
    image::RgbaImage::from_raw(width, height, pixels).context("invalid GPU readback dimensions")
}
