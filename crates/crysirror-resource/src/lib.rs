// SPDX-License-Identifier: MPL-2.0
//! Shared archive and transform contracts. No VM, window or device dependency.
#![forbid(unsafe_code)]

pub mod byte_pair;
pub mod checksum;
mod context;
mod file;
pub mod io;
mod jobs;
pub mod keys;
pub mod lane_feedback;
pub mod pe;
pub mod redirect;
pub mod registry;
mod retained_assets;
pub mod text_stream;
pub mod transforms;
mod wave;
pub mod word_run_length;

pub use context::{DecodeContext, DecodeLimits, PipelineRules, PipelineSelector};
pub use file::{DecodedFile, DependencyResolver, FileFormat, FileKind, FileRegistry};
pub use io::{concat, read_all, read_exact_at, subrange, AssetIo};
pub use jobs::{ResourceResult, ResourceTasks, MAX_RESOURCE_JOBS, MAX_RESOURCE_JOBS_PER_CLIENT};
pub use keys::{KeyMaterial, KeyProvider, MemoryKeyProvider};
pub use registry::{ArchiveMount, FormatRegistry, Probe};
pub use transforms::{ByteTransform, TransformRegistry, TransformSpec};
pub use wave::{wave_forward_loop, WaveLoop, WaveSpec};

use anyhow::Result;
use crysirror_core::service::AssetReader;
use serde::{Deserialize, Serialize};
use std::sync::Arc;

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct ArchiveEntry {
    pub id: u32,
    pub path: String,
    pub size: u64,
    pub stored_size: u64,
    #[serde(default)]
    pub metadata: serde_json::Value,
}
pub trait Archive: Send + Sync {
    fn entries(&self) -> &[ArchiveEntry];
    fn resolve(&self, _path: &str) -> Option<u32> {
        None
    }
    fn open(&self, entry_id: u32, context: &DecodeContext) -> Result<Arc<dyn AssetReader>>;
    fn entry_metadata(&self, entry_id: u32) -> serde_json::Value {
        self.entries()
            .iter()
            .find(|e| e.id == entry_id)
            .map(|e| e.metadata.clone())
            .unwrap_or_default()
    }
}
pub trait ArchiveFormat: Send + Sync {
    fn id(&self) -> &'static str;
    fn probe(&self, source: &dyn AssetReader) -> Result<Probe>;
    fn open(
        &self,
        source: Arc<dyn AssetReader>,
        context: &DecodeContext,
    ) -> Result<Box<dyn Archive>>;
}
