// SPDX-License-Identifier: MPL-2.0
//! Validate project roots before constructing the QLIE runtime.
use anyhow::Result;
use crysirror_runtime::model::Project;
use std::path::Path;

pub fn bind(
    project: &mut Project,
    assets: &Path,
    state: &Path,
    font: Option<&Path>,
) -> Result<()> {
    bind_with_save_dir(project, assets, state, None, font)
}

pub fn bind_with_save_dir(
    project: &mut Project,
    _assets: &Path,
    _state: &Path,
    _save_dir: Option<&Path>,
    _font: Option<&Path>,
) -> Result<()> {
    project.validate()?;
    Ok(())
}
