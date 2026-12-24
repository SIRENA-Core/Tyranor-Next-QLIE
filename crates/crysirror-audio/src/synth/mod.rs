// SPDX-License-Identifier: MPL-2.0
//! Synth stub (OPNA/PMD/MIDI synthesis excluded in QLIE-only builds).
pub(crate) mod midi;
use crate::decoder::AudioSource;
use anyhow::Result;
use std::sync::Arc;

pub fn is_extension(_ext: Option<&str>) -> bool {
    false
}

pub fn open(_bytes: Arc<[u8]>, _ext: Option<&str>) -> Result<Option<Box<dyn AudioSource>>> {
    Ok(None)
}
