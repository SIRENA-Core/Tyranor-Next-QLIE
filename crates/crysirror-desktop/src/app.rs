// SPDX-License-Identifier: MPL-2.0
#[cfg(feature = "embedded-host")]
pub mod embedded;
pub(crate) use crysirror_launch::core::{load_fonts, materialize_canvases, Core};
use crate::audio::Audio;
use anyhow::{ensure, Result};
use crysirror_core::service::InputFrame;

pub(crate) trait CoreHost {
    fn frame_pending(&self, audio: &Audio) -> bool;
    fn begin_tick(&mut self, audio: &mut Audio, ms: u64, input: InputFrame) -> Result<()>;
    fn poll_tick(&mut self, audio: &mut Audio) -> Result<bool>;
    fn shutdown(&mut self, audio: &mut Audio) -> Result<()>;
    fn should_exit(&mut self) -> bool;
}

impl CoreHost for Core {
    fn frame_pending(&self, audio: &Audio) -> bool {
        match self {
            Core::Plain(_) => audio.frame_pending(),
        }
    }
    fn begin_tick(&mut self, audio: &mut Audio, ms: u64, input: InputFrame) -> Result<()> {
        ensure!(
            !self.frame_pending(audio) && !audio.device_opening(),
            "host frame/audio-output dependency pending before simulation"
        );
        match self {
            Core::Plain(rt) => {
                rt.tick_control(ms, input)?;
                audio.begin_frame(rt, ms)
            }
        }
    }
    fn poll_tick(&mut self, audio: &mut Audio) -> Result<bool> {
        audio.poll_device()?;
        match self {
            Core::Plain(rt) => audio.poll_frame(rt),
        }
    }
    fn shutdown(&mut self, audio: &mut Audio) -> Result<()> {
        let result = match self {
            Core::Plain(rt) => {
                audio.cancel_frame(rt);
                Ok(())
            }
        };
        audio.close_device();
        result
    }
    fn should_exit(&mut self) -> bool {
        let rt = self.rt();
        rt.project
            .clients
            .iter()
            .any(|client| client.adapter != "crysirror-script-v1")
            && rt.vm_sessions_halted()
    }
}
