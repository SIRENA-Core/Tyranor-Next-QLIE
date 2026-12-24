// SPDX-License-Identifier: MPL-2.0
//! JNI/C boundary only; engine ownership is in crysirror_player::embedded.
#![cfg_attr(not(target_os = "android"), allow(dead_code))]
use crysirror_player::embedded::{self, Options, Session};
use std::{
    collections::BTreeMap,
    sync::{
        atomic::{AtomicU64, Ordering},
        Arc, Mutex, OnceLock,
    },
};

/// Install the log facade once for the process.
#[cfg(target_os = "android")]
pub(crate) fn install_logger() {
    static ONCE: std::sync::Once = std::sync::Once::new();
    ONCE.call_once(|| {
        android_logger::init_once(
            android_logger::Config::default()
                .with_tag("crysirror")
                .with_max_level(log::LevelFilter::Info),
        );
    });
}
#[cfg(not(target_os = "android"))]
pub(crate) fn install_logger() {}

static NEXT: AtomicU64 = AtomicU64::new(1);
static SESSIONS: OnceLock<Mutex<BTreeMap<u64, Arc<Session>>>> = OnceLock::new();
fn sessions() -> &'static Mutex<BTreeMap<u64, Arc<Session>>> {
    SESSIONS.get_or_init(Default::default)
}

pub(crate) fn guarded_json(f: impl FnOnce() -> anyhow::Result<serde_json::Value>) -> String {
    match std::panic::catch_unwind(std::panic::AssertUnwindSafe(f)) {
        Ok(Ok(value)) => value.to_string(),
        Ok(Err(e)) => serde_json::json!({"error": format!("{e:#}")}).to_string(),
        Err(_) => serde_json::json!({"error": "Native host panicked"}).to_string(),
    }
}

pub(crate) fn session(id: u64) -> anyhow::Result<Arc<Session>> {
    sessions()
        .lock()
        .unwrap()
        .get(&id)
        .cloned()
        .ok_or_else(|| anyhow::anyhow!("unknown native session"))
}

pub(crate) fn insert_session(
    options: Options,
    size: [u32; 2],
    factory: embedded::SurfaceFactory,
) -> anyhow::Result<serde_json::Value> {
    let session = Session::start(options, size, None, factory)?;
    let id = NEXT.fetch_add(1, Ordering::Relaxed);
    sessions().lock().unwrap().insert(id, Arc::new(session));
    Ok(serde_json::json!({"session": id, "surface_generation": 1}))
}

#[cfg(target_os = "android")]
pub(crate) fn native_surface(
    instance: &wgpu::Instance,
    address: usize,
) -> anyhow::Result<wgpu::Surface<'static>> {
    let target = wgpu::SurfaceTargetUnsafe::RawHandle {
        raw_display_handle: Some(raw_window_handle::RawDisplayHandle::Android(
            raw_window_handle::AndroidDisplayHandle::new(),
        )),
        raw_window_handle: raw_window_handle::RawWindowHandle::AndroidNdk(
            raw_window_handle::AndroidNdkWindowHandle::new(
                std::ptr::NonNull::new(address as *mut std::ffi::c_void)
                    .ok_or_else(|| anyhow::anyhow!("native surface is null"))?,
            ),
        ),
    };
    // SAFETY: the factory retains the ANativeWindow lease until detach for this
    // generation or destroy returns.
    Ok(unsafe { instance.create_surface_unsafe(target) }?)
}

pub(crate) fn dispatch_command(id: u64, request: &str) -> anyhow::Result<serde_json::Value> {
    let q: serde_json::Value = serde_json::from_str(request)?;
    if q["op"] == "mobile_input" {
        return mobile_input(id, &q);
    }
    let s = session(id)?;
    match q["op"].as_str().unwrap_or("") {
        "status" => return Ok(serde_json::to_value(s.status())?),
        "menu_state" => return Ok(s.menu_state(q["revision"].as_u64().unwrap_or(0))),
        "menu_select" => {
            let field = |key: &str| {
                q[key]
                    .as_u64()
                    .and_then(|n| u32::try_from(n).ok())
                    .ok_or_else(|| anyhow::anyhow!("invalid menu {key}"))
            };
            let revision = q["revision"]
                .as_u64()
                .ok_or_else(|| anyhow::anyhow!("invalid menu revision"))?;
            return Ok(serde_json::json!({
                "queued": s.select_menu(revision, field("owner")?, field("bar")?, field("item")?)
            }));
        }
        "resize" => s.resize(
            q["width"].as_u64().unwrap_or(0).min(16384) as u32,
            q["height"].as_u64().unwrap_or(0).min(16384) as u32,
        ),
        "input" => s.input(
            q["x"].as_f64().unwrap_or(0.),
            q["y"].as_f64().unwrap_or(0.),
            q["down"].as_u64().unwrap_or(0),
        ),
        "text" => match q["text"].as_str() {
            Some(text) => s.text(text),
            None => anyhow::bail!("native text command needs a string"),
        },
        "backspace" => s.backspace(q["count"].as_u64().unwrap_or(1).min(256) as usize),
        "text_input_state" => return Ok(s.text_input_state()),
        "diagnostics" => return Ok(s.diagnostics()),
        "pause" => s.pause(q["paused"].as_bool().unwrap_or(true)),
        "close" => s.request_close(),
        _ => anyhow::bail!("unknown native host command"),
    }
    Ok(serde_json::json!({"ok": true}))
}

pub(crate) fn destroy_session(id: u64) {
    // Remove under lock, join outside it. A completed owner cannot retain its surface.
    let _ = std::panic::catch_unwind(|| {
        let session = sessions().lock().unwrap().remove(&id);
        drop(session);
    });
}

// All mobile frontend calls are serialized on the application main thread.
thread_local! {
    static MOBILE_INPUT: std::cell::RefCell<Option<crysirror_input_settings::mobile::MobileInput>> =
        const { std::cell::RefCell::new(None) };
}

fn mobile_input(id: u64, q: &serde_json::Value) -> anyhow::Result<serde_json::Value> {
    if q["kind"] == "touch_layout" {
        return crysirror_input_settings::mobile::touch_layout(q);
    }
    MOBILE_INPUT.with(|cell| {
        let mut slot = cell.borrow_mut();
        if slot.is_none() {
            let path = q["path"]
                .as_str()
                .ok_or_else(|| anyhow::anyhow!("mobile input requires app-private settings path"))?;
            *slot = Some(crysirror_input_settings::mobile::MobileInput::load(path.into())?);
        }
        let output = slot.as_mut().unwrap().command(q)?;
        if id != 0 {
            let session = session(id)?;
            if matches!(q["kind"].as_str(), Some("show" | "close" | "reset")) {
                session.clear_host_input();
            }
            session.host_input(output.frame, output.sources, output.events)?;
        }
        Ok(output.view)
    })
}

#[cfg(target_os = "android")]
mod android;
