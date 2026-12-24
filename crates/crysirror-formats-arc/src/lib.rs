// SPDX-License-Identifier: MPL-2.0
//! QLIE-focused archive and image format registry.
mod common;
mod images;
mod legacy;

pub use images::{image_format_ids, register_images};

use anyhow::Result;
use crysirror_resource::{ArchiveFormat, FormatRegistry};
use std::sync::Arc;

pub fn register(registry: &mut FormatRegistry) -> Result<()> {
    for format in legacy::formats() {
        registry.register(Arc::new(LegacyRef(format)))?;
    }
    Ok(())
}

pub fn legacy_archive_ids() -> Vec<&'static str> {
    legacy::formats().map(|format| format.id).collect()
}

pub fn legacy_archive(id: &str) -> Option<Arc<dyn ArchiveFormat>> {
    legacy::formats()
        .find(|format| format.id == id)
        .map(|format| Arc::new(LegacyRef(format)) as Arc<dyn ArchiveFormat>)
}

struct LegacyRef(&'static legacy::Legacy);
impl ArchiveFormat for LegacyRef {
    fn id(&self) -> &'static str {
        self.0.id()
    }
    fn probe(&self, source: &dyn crysirror_core::service::AssetReader) -> Result<crysirror_resource::Probe> {
        self.0.probe(source)
    }
    fn open(
        &self,
        source: Arc<dyn crysirror_core::service::AssetReader>,
        context: &crysirror_resource::DecodeContext,
    ) -> Result<Box<dyn crysirror_resource::Archive>> {
        self.0.open(source, context)
    }
}
