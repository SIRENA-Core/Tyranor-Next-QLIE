// SPDX-License-Identifier: MPL-2.0
//! Host-independent QLIE player core: adapter registry, project loading,
//! direct archive mount bootstrap and renderer-side frame duties.
use crate::detect::Plan;
use anyhow::{ensure, Context, Result};
use crysirror_core::{
    Error,
    image_processing::RgbaImage,
    path::{Mount, VfsPath},
    service::{AssetReader, HostServices},
    state::ClientId,
};
use crysirror_resource::{ArchiveMount, DecodeContext, DecodeLimits, FormatRegistry};
use crysirror_runtime::{AdapterRegistry, Project, Runtime};
use crysirror_wgpu::Renderer;
use std::{
    collections::BTreeMap,
    io::Read,
    path::Path,
    sync::Arc,
    time::{Duration, Instant},
};

/// Host-owned runtime wrapper.
pub enum Core {
    Plain(Runtime),
}
impl Core {
    pub fn rt(&mut self) -> &mut Runtime {
        match self {
            Core::Plain(rt) => rt,
        }
    }
}

pub fn adapter_registry() -> Result<AdapterRegistry> {
    let mut registry = AdapterRegistry::default();
    crysirror_qlie::adapter::register(&mut registry)?;
    Ok(registry)
}

pub fn load_project(path: &Path) -> Result<Project> {
    Project::load(path)
}

pub fn bootstrap(rt: Runtime, plan: &Plan) -> Result<Core> {
    bootstrap_interruptible(rt, plan, || false)
}

fn decode_context_for_profile(
    client: ClientId,
    plan: &Plan,
    profile_name: Option<&str>,
    source_name: &str,
    storage: Arc<dyn crysirror_core::service::ClientStorage>,
) -> Result<DecodeContext> {
    let mut cx = DecodeContext::new(client);
    cx.source_name = Some(source_name.to_owned());
    if let Some(profile_name) = profile_name {
        let profile = plan
            .profiles
            .get(profile_name)
            .with_context(|| format!("missing archive profile {profile_name:?}"))?;
        if let Some(limits) = profile.get("limits") {
            cx.limits = serde_json::from_value::<DecodeLimits>(limits.clone())
                .with_context(|| format!("parse limits for archive profile {profile_name:?}"))?;
        }
        if let Some(parameters) = profile.get("parameters").and_then(|v| v.as_object()) {
            let mut map = BTreeMap::new();
            for (k, v) in parameters {
                map.insert(k.clone(), v.clone());
            }
            cx.parameters = map;
        }
    }
    cx.resolver = Some(Arc::new(move |dep: &str| -> Result<Arc<dyn AssetReader>> {
        let path = VfsPath::new(Mount::Asset, dep).map_err(|e| anyhow::anyhow!("{e}"))?;
        storage
            .open_read(&path)
            .map_err(|e| anyhow::anyhow!("{e}"))
    }));
    Ok(cx)
}

pub fn bootstrap_interruptible(
    mut rt: Runtime,
    plan: &Plan,
    cancelled: impl Fn() -> bool,
) -> Result<Core> {
    ensure!(!cancelled(), "native launch cancelled");
    if plan.mounts.is_empty() {
        return Ok(Core::Plain(rt));
    }
    let client = ClientId(1);
    let mut formats = FormatRegistry::default();
    crysirror_formats_arc::register(&mut formats)?;
    for mount in &plan.mounts {
        ensure!(!cancelled(), "native launch cancelled");
        let storage = rt
            .host
            .storage(client)
            .map_err(|e| anyhow::anyhow!("{e}"))?;
        let source_path = VfsPath::new(Mount::Asset, &mount.source)
            .map_err(|e| anyhow::anyhow!("{e}"))?;
        let source = storage
            .open_read(&source_path)
            .map_err(|e| anyhow::anyhow!("open archive {}: {e}", mount.source))?;
        let profile = mount.options["profile"].as_str();
        let format = mount.options["format"].as_str();
        let cx = decode_context_for_profile(client, plan, profile, &mount.source, storage)?;
        let (_id, archive) = formats
            .open(source, format, &cx)
            .with_context(|| format!("index archive {}", mount.source))?;
        let provider = Arc::new(ArchiveMount::new(archive, cx)?);
        if mount.fallback {
            rt.mount_fallback_provider(client, &mount.target, provider)?;
        } else {
            rt.mount_provider(client, &mount.target, provider)?;
        }
        log::info!("mounted {} at {}", mount.source, mount.target);
    }
    if plan.engine == "QLIE" {
        if let Some(files) = rt
            .project
            .clients
            .first()
            .and_then(|client| client.config.get("loose_overrides"))
        {
            let files: Vec<String> = serde_json::from_value(files.clone())?;
            if !files.is_empty() {
                rt.mount_loose_files(client, files)?;
            }
        }
    }
    ensure!(!cancelled(), "native launch cancelled");
    Ok(Core::Plain(rt))
}

pub fn load_fonts(rt: &mut Runtime, override_font: Option<&Path>) -> Result<()> {
    for (alias, path) in &rt.project.fonts {
        let bytes = rt.assets.read(path)?;
        rt.assets.text.add_font(alias, bytes.to_vec())?;
        rt.host.text.add_font(alias, bytes.to_vec())?;
    }
    if let Some(path) = override_font {
        let mut bytes = Vec::new();
        std::fs::File::open(path)
            .with_context(|| format!("font {}", path.display()))?
            .take(32 * 1024 * 1024 + 1)
            .read_to_end(&mut bytes)?;
        ensure!(bytes.len() <= 32 * 1024 * 1024, "font exceeds 32 MiB");
        rt.host.text.add_font("default", bytes.clone())?;
        rt.assets.text.add_font("default", bytes)?;
    }
    Ok(())
}

/// Compacted canvases (scene compaction requests) are rasterized once by the
/// renderer and republished as immutable engine PNGs, so their frozen
/// snapshot trees stop nesting. A request whose images are still loading is
/// retried next frame.
pub fn materialize_canvases(renderer: &mut Renderer, rt: &mut Runtime) -> Result<()> {
    let profiler = rt.profiler.clone();
    let frame = profiler.frame();
    let _span = profiler.span(frame, "canvas.materialize");
    if rt.has_pending_target_images() {
        let _span = profiler.span(frame, "canvas.target_readback");
        let canvas = rt.project.canvas;
        renderer.set_engine_frame(rt.host.engine.frame(canvas)?)?;
        renderer.flush_target_writes(
            &rt.host.scene,
            &mut rt.assets,
            canvas,
            rt.project.background,
        )?;
        rt.prepare_target_images(|target, assets| renderer.render_target_readback(assets, target))?;
    }
    rt.prepare_frame_captures(|rt| {
        let _span = profiler.span(frame, "canvas.frame_capture");
        let snapshot = rt.schedule_render_snapshot()?.wait(rt)?;
        renderer.set_engine_frame(snapshot.layers)?;
        renderer.set_transition(snapshot.transition)?;
        let (canvas, background) = (rt.project.canvas, rt.project.background);
        let image = rt.assets.with_frame_surfaces(snapshot.surfaces, |assets| {
            renderer.capture(&snapshot.scene, assets, canvas, background)
        })?;
        Ok(image.into_raw())
    })?;
    rt.prepare_canvas_images(|request, assets| {
        let _span = profiler.span(frame, "canvas.region_readback");
        renderer.snapshot_readback(assets, request.client, request.size, &request.layers)
    })?;
    for request in rt.host.engine.canvases.live_materialize_requests() {
        let _span = profiler.span(frame, "canvas.compaction");
        let image = profiler.scope(frame, || {
            renderer.materialize_snapshot(
                &mut rt.assets,
                request.client,
                request.size,
                &request.layers,
            )
        })?;
        let Some(image) = image else {
            continue;
        };
        let _publish = profiler.span(frame, "canvas.compaction.publish");
        let client = ClientId(request.client);
        // A parked bitmap redraw often overwrites these pixels within a few
        // ticks. Keep its compacted surface as a bounded resident image rather
        // than encoding PNG on the presentation thread and decoding it again.
        if rt.presentation_pending() {
            let bytes = Arc::from(image.as_raw().as_slice());
            let resource = Arc::new(RgbaImage::new(client, request.size, bytes)?);
            match rt.host.publish_image_resource(client, request.surface, resource) {
                Ok(image) => {
                    let path = image.path.relative();
                    let engine = &mut rt.host.engine;
                    let resolved = engine
                        .canvases
                        .resolve_materialized(&request, path, &mut engine.layers);
                    let retired = rt.host.release_image_resource(client, path);
                    resolved?;
                    retired?;
                    continue;
                }
                // Keep the existing storage path when the resident-image
                // budget is full. Both paths preserve the same frozen pixels.
                Err(Error::Limit(_)) => {}
                Err(error) => return Err(error.into()),
            }
        }
        let mut png = Vec::new();
        image.write_to(
            &mut std::io::Cursor::new(&mut png),
            image::ImageFormat::Png,
        )?;
        let hash = image.as_raw().iter().fold(0xcbf2_9ce4_8422_2325u64, |h, b| {
            (h ^ u64::from(*b)).wrapping_mul(0x0000_0100_0000_01b3)
        });
        let path = format!(
            "__crysirror/canvas-{}-{}x{}-{hash:016x}.png",
            request.surface, request.size[0], request.size[1]
        );
        rt.assets.register_generated(client, &path, png)?;
        let engine = &mut rt.host.engine;
        engine
            .canvases
            .resolve_materialized(&request, &path, &mut engine.layers)?;
        log::debug!("canvas {} materialized as {path}", request.surface);
    }
    {
        let _span = profiler.span(frame, "layers.transition_history");
        renderer.advance_layer_histories(&mut rt.assets, &rt.host.engine.layers, rt.project.canvas)?;
    }
    Ok(())
}

pub fn settle_vm_preparations(rt: &mut Runtime) -> Result<()> {
    let started = Instant::now();
    while rt.poll_vm_preparations()? {
        ensure!(
            started.elapsed() < Duration::from_secs(120),
            "native startup preparation timeout"
        );
        std::thread::sleep(Duration::from_millis(1));
    }
    Ok(())
}
