// SPDX-License-Identifier: MPL-2.0
//! Shared desktop runtime. Native engine adapters are registered explicitly.
#![forbid(unsafe_code)]
pub mod assets;
pub mod frame;
pub mod layer_presenter;
pub mod font_resources;
pub mod media;
pub mod model;
#[cfg(target_os = "macos")]
pub mod monotonic_time;
pub mod runtime;
pub mod script;
#[cfg(not(target_arch = "wasm32"))]
pub mod vfs;
pub mod storage;
pub use model::Project;
pub use runtime::{AdapterRegistry, Runtime};

mod image_processing;
mod image_encoding;
mod audio_replacement;

pub mod text_storage;
pub mod text_input;
pub mod translation;

pub mod published_images;

mod civil_time;
mod session_seed;

pub mod canvas_images;
mod detached_layers;

mod media_image;

mod scene_checkpoint;
