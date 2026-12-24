// SPDX-License-Identifier: MPL-2.0
//! Device-free TQMO/MQO binary model importer for QLIE.
#![forbid(unsafe_code)]

pub mod tqmo;

pub const MAX_IMPORT_BYTES: usize = 1 << 30;
pub const MAX_TRIANGLES: usize = 1_000_000 / 3;
