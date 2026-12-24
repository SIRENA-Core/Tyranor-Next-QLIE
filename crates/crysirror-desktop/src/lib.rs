// SPDX-License-Identifier: MPL-2.0
#![deny(unsafe_code)]
mod app;
mod audio;
mod launch;
pub(crate) use crysirror_launch::{
    core::{adapter_registry, load_project},
    detect, integrated_roots, source_path,
};
pub use crysirror_launch::nls;
#[cfg(feature = "embedded-host")]
pub use app::embedded;
