// SPDX-License-Identifier: MPL-2.0
//! Launch policy only. QLIE retains native decoding, byte traversal and save semantics.
use anyhow::{bail, ensure, Result};
use serde_json::Value;

pub fn options(_adapter: &str) -> &'static [&'static str] {
    &[]
}

/// Validate every client before changing anything. None/auto preserves adapter defaults.
pub fn apply(project: &mut Value, selected: Option<&str>) -> Result<()> {
    let Some(selected) = selected.filter(|s| !s.is_empty() && *s != "auto") else {
        return Ok(());
    };
    let clients = project["clients"]
        .as_array()
        .ok_or_else(|| anyhow::anyhow!("project clients"))?;
    ensure!(!clients.is_empty(), "NLS requires a native client");
    for client in clients {
        let adapter = client["adapter"].as_str().unwrap_or("");
        ensure!(
            options(adapter).contains(&selected),
            "NLS {selected:?} is not supported by {adapter}; supported: {:?}",
            options(adapter)
        );
    }
    bail!("native NLS configuration unavailable")
}
