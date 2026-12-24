// SPDX-License-Identifier: MPL-2.0
//! Canonical QLIE 2D/mesh/composite/wipe WGSL shader sources.
pub mod wgsl {
    include!(concat!(env!("OUT_DIR"), "/wgsl.rs"));
}

pub fn file(name: &str) -> &'static str {
    wgsl::FILES
        .iter()
        .find(|(n, _)| *n == name)
        .unwrap_or_else(|| panic!("unknown shader {name}"))
        .1
}
