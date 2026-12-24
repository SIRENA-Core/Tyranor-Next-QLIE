// SPDX-License-Identifier: MPL-2.0
//! QLIE engine detection for launching an installed game in place.
mod qlie;

use crate::source_path::SourcePath;
use anyhow::{bail, ensure, Context, Result};
use serde_json::{json, Value};
use std::path::{Path, PathBuf};

/// What the host runs.
#[derive(Debug, serde::Serialize)]
pub struct Plan {
    pub engine: &'static str,
    pub project: Value,
    pub profiles: std::collections::BTreeMap<String, Value>,
    pub mounts: Vec<ArchiveMount>,
    pub evidence: Vec<Value>,
}

#[derive(Debug, serde::Serialize)]
pub struct ArchiveMount {
    #[serde(skip_serializing_if = "std::ops::Not::not")]
    pub fallback: bool,
    pub source: String,
    pub target: String,
    pub options: Value,
}

/// File names in `dir`, as found.
fn listing(dir: &SourcePath) -> Result<Vec<String>> {
    let mut names: Vec<String> = dir
        .read_dir()
        .with_context(|| format!("read {}", dir.display()))?
        .filter_map(|e| e.ok()?.file_name().into_string().ok())
        .collect();
    names.sort();
    Ok(names)
}

fn find<'a>(names: &'a [String], wanted: &str) -> Option<&'a String> {
    names.iter().find(|n| n.eq_ignore_ascii_case(wanted))
}

fn with_ext<'a>(names: &'a [String], ext: &str) -> impl Iterator<Item = &'a String> {
    let ext = ext.to_owned();
    names.iter().filter(move |n| {
        Path::new(n)
            .extension()
            .and_then(|e| e.to_str())
            .is_some_and(|e| e.eq_ignore_ascii_case(&ext))
    })
}

pub fn detect(dir: &Path) -> Result<Plan> {
    detect_source(&SourcePath::local(dir))
}

pub fn detect_source(dir: &SourcePath) -> Result<Plan> {
    detect_source_with_entry(dir, None)
}

pub fn detect_source_with_entry(dir: &SourcePath, entry: Option<&str>) -> Result<Plan> {
    let explicit_exe = entry.filter(|name| name.to_ascii_lowercase().ends_with(".exe"));
    if let Some(entry) = explicit_exe {
        ensure!(
            !entry.contains(['/', '\\', ':']) && !entry.contains('\0'),
            "invalid executable name"
        );
    }
    let names = listing(dir)?;
    let name = dir
        .file_name()
        .map(|n| n.to_string_lossy().into_owned())
        .unwrap_or_else(|| "game".into());
    let mut plan = match qlie::detect(dir, &names, &name, explicit_exe)? {
        Some(plan) => plan,
        None => bail!("no supported QLIE game recognized in {}", dir.display()),
    };
    if plan.project.get("background").is_none() {
        plan.project["background"] = json!([0, 0, 0, 255]);
    }
    let prefix = plan.project["clients"][0]["asset_prefix"]
        .as_str()
        .unwrap_or("");
    if !prefix.is_empty() {
        crysirror_core::path::VfsPath::new(crysirror_core::path::Mount::Asset, prefix)?;
    }
    let client_dir = dir.join(prefix).canonicalize()?;
    ensure!(
        client_dir.starts_with(dir.canonicalize()?),
        "detection asset prefix escapes game folder"
    );
    Ok(plan)
}

fn project(name: &str, canvas: [u32; 2], adapter: &str, config: Value) -> Value {
    json!({
        "schema": 2,
        "name": name,
        "content_revision": "1",
        "assets": "game",
        "canvas": canvas,
        "clients": [{"name": "game", "game": "local-installed", "adapter": adapter, "config": config}],
    })
}

pub fn system_font() -> Option<PathBuf> {
    let candidates: &[&str] = if cfg!(target_os = "macos") {
        &[
            "/System/Library/Fonts/ヒラギノ角ゴシック W3.ttc",
            "/System/Library/Fonts/Hiragino Sans GB.ttc",
        ]
    } else if cfg!(target_os = "ios") {
        &[
            "/System/Library/Fonts/LanguageSupport/PingFang.ttc",
            "/System/Library/Fonts/Core/PingFang.ttc",
        ]
    } else if cfg!(target_os = "android") {
        &[
            "/system/fonts/NotoSansCJK-Regular.ttc",
            "/system/fonts/Roboto-Regular.ttf",
        ]
    } else if cfg!(target_os = "windows") {
        &[
            "C:\\Windows\\Fonts\\msgothic.ttc",
            "C:\\Windows\\Fonts\\YuGothR.ttc",
            "C:\\Windows\\Fonts\\meiryo.ttc",
        ]
    } else {
        &[
            "/usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc",
            "/usr/share/fonts/noto-cjk/NotoSansCJK-Regular.ttc",
        ]
    };
    candidates.iter().map(PathBuf::from).find(|p| p.is_file())
}
