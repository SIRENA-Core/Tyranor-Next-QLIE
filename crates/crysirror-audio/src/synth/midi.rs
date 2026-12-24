// SPDX-License-Identifier: MPL-2.0
//! MIDI synthesis stub (excluded in QLIE-only builds).
use crate::decoder::AudioSource;
use anyhow::{bail, Result};
use crysirror_core::service::AssetReader;
use std::sync::Arc;

pub(crate) struct SoundFont;

pub(crate) struct Bank;

impl Bank {
    pub(crate) fn new(_storage: Arc<dyn crysirror_core::service::ClientStorage>) -> Self {
        Self
    }

    pub(crate) fn font(&self) -> Result<Arc<SoundFont>> {
        bail!("MIDI synthesis is not available in this build")
    }
}

impl crysirror_core::service::MidiBankPreparation for Bank {
    fn prepare(&self) -> crysirror_core::Result<()> {
        Err(crysirror_core::Error::Unsupported("MIDI synthesis"))
    }
}

pub(crate) fn read_bank(
    _storage: &dyn crysirror_core::service::ClientStorage,
) -> Result<Arc<SoundFont>> {
    bail!("MIDI synthesis is not available in this build")
}

pub(crate) fn open(
    _score: &dyn AssetReader,
    _font: Arc<SoundFont>,
) -> Result<Box<dyn AudioSource>> {
    bail!("MIDI synthesis is not available in this build")
}

#[derive(Default)]
pub struct LiveMidiQueue;

impl LiveMidiQueue {
    pub(crate) fn push(&self, _messages: Vec<Vec<u8>>) -> Result<()> {
        bail!("MIDI synthesis is not available in this build")
    }
}

pub(crate) fn live(
    _font: Arc<SoundFont>,
    _queue: Arc<LiveMidiQueue>,
) -> Result<Box<dyn AudioSource>> {
    bail!("MIDI synthesis is not available in this build")
}
