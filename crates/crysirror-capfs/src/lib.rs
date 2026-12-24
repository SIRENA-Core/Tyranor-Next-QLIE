// SPDX-License-Identifier: MPL-2.0
//! Capability-rooted file access backed by `cap-std`.
#![forbid(unsafe_code)]

pub use cap_std::{AmbientAuthority, ambient_authority, fs, time};
