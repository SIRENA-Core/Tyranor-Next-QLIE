// SPDX-License-Identifier: MPL-2.0
use crate::{context::Resident, io::AssetIo, DecodeContext, KeyMaterial};
use anyhow::{bail, ensure, Context, Result};
use crysirror_core::service::{AssetReader, MemoryAssetReader};
use serde::{Deserialize, Serialize};
use std::{collections::BTreeMap, io::Read, sync::Arc};

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct TransformSpec {
    pub algorithm: String,
    #[serde(default)]
    pub key_id: Option<String>,
    #[serde(default)]
    pub parameters: serde_json::Value,
    #[serde(default)]
    pub expected_size: Option<u64>,
}
impl TransformSpec {
    pub fn new(id: impl Into<String>) -> Self {
        Self {
            algorithm: id.into(),
            key_id: None,
            parameters: serde_json::Value::Null,
            expected_size: None,
        }
    }
}
pub trait ByteTransform: Send + Sync {
    fn apply(
        &self,
        spec: &TransformSpec,
        input: Arc<dyn AssetReader>,
        metadata: &serde_json::Value,
        context: &DecodeContext,
    ) -> Result<Arc<dyn AssetReader>>;
}
pub struct TransformRegistry {
    transforms: BTreeMap<String, Arc<dyn ByteTransform>>,
}
impl Default for TransformRegistry {
    fn default() -> Self {
        let mut out = Self {
            transforms: BTreeMap::new(),
        };
        for id in ["identity", "zlib", "deflate", "xor"] {
            out.transforms.insert(id.into(), Arc::new(Builtin));
        }
        out
    }
}
impl TransformRegistry {
    pub fn register(&mut self, id: &str, transform: Arc<dyn ByteTransform>) -> Result<()> {
        ensure!(
            !id.is_empty()
                && id.len() <= 128
                && id
                    .bytes()
                    .all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || b"/_-".contains(&c)),
            "invalid transform identifier"
        );
        ensure!(
            !self.transforms.contains_key(id),
            "duplicate resource transform"
        );
        self.transforms.insert(id.into(), transform);
        Ok(())
    }
    pub fn names(&self) -> Vec<&str> {
        self.transforms.keys().map(String::as_str).collect()
    }
    pub fn apply(
        &self,
        spec: &TransformSpec,
        input: Arc<dyn AssetReader>,
        metadata: &serde_json::Value,
        context: &DecodeContext,
    ) -> Result<Arc<dyn AssetReader>> {
        self.transforms
            .get(&spec.algorithm)
            .with_context(|| format!("unsupported resource transform: {}", spec.algorithm))?
            .apply(spec, input, metadata, context)
    }
}
struct Builtin;
fn no_parameters(spec: &TransformSpec) -> Result<()> {
    ensure!(
        spec.key_id.is_none()
            && (spec.parameters.is_null()
                || spec.parameters.as_object().is_some_and(|v| v.is_empty())),
        "unexpected key or parameters for {}",
        spec.algorithm
    );
    Ok(())
}
impl ByteTransform for Builtin {
    fn apply(
        &self,
        spec: &TransformSpec,
        input: Arc<dyn AssetReader>,
        _: &serde_json::Value,
        context: &DecodeContext,
    ) -> Result<Arc<dyn AssetReader>> {
        match spec.algorithm.as_str() {
            "identity" => {
                no_parameters(spec)?;
                Ok(input)
            }
            "zlib" | "deflate" => {
                no_parameters(spec)?;
                let stream = AssetIo::new(input)?;
                if spec.algorithm == "zlib" {
                    inflate(flate2::read::ZlibDecoder::new(stream), spec, context)
                } else {
                    inflate(flate2::read::DeflateDecoder::new(stream), spec, context)
                }
            }
            "xor" => {
                #[derive(Deserialize, Default)]
                #[serde(default, deny_unknown_fields)]
                struct Params {
                    offset: u64,
                }
                let params: Params = if spec.parameters.is_null() {
                    Params::default()
                } else {
                    serde_json::from_value(spec.parameters.clone())?
                };
                let key = context.keys.key(
                    context.client,
                    spec.key_id.as_deref().context("xor requires key_id")?,
                )?;
                let len = input.len().map_err(|e| anyhow::anyhow!("{e}"))?;
                ensure!(
                    params.offset.checked_add(len).is_some(),
                    "xor offset overflow"
                );
                Ok(Arc::new(XorReader {
                    input,
                    key,
                    offset: params.offset,
                }))
            }
            _ => bail!("unsupported builtin transform"),
        }
    }
}
fn inflate(
    mut reader: impl Read,
    spec: &TransformSpec,
    context: &DecodeContext,
) -> Result<Arc<dyn AssetReader>> {
    let limit = spec.expected_size.unwrap_or(context.limits.max_entry_size);
    ensure!(
        limit <= context.limits.max_entry_size && limit <= usize::MAX as u64,
        "decoded entry size limit"
    );
    let mut reservation = context.reserve(limit)?;
    let mut out = Vec::new();
    let mut block = [0u8; 16 * 1024];
    loop {
        context.check_cancelled()?;
        if out.len() as u64 == limit {
            let mut extra = [0u8; 1];
            ensure!(
                reader.read(&mut extra)? == 0,
                "decompressed entry exceeds declared size or limit"
            );
            break;
        }
        let count = block.len().min((limit - out.len() as u64) as usize);
        let n = reader.read(&mut block[..count])?;
        if n == 0 {
            break;
        }
        if out.capacity() - out.len() < n {
            let target = out
                .capacity()
                .saturating_mul(2)
                .max(out.len() + n)
                .min(limit as usize);
            out.try_reserve_exact(target - out.len())?;
        }
        out.extend_from_slice(&block[..n]);
    }
    if let Some(size) = spec.expected_size {
        ensure!(out.len() as u64 == size, "decompressed entry size mismatch");
    }
    context.check_cancelled()?;
    reservation.shrink(out.len() as u64);
    Ok(Arc::new(Resident {
        reader: MemoryAssetReader(Arc::from(out)),
        _reservation: reservation,
    }))
}
pub fn xor_cycle_in_place(bytes: &mut [u8], key: &[u8], offset: u64) {
    if key.is_empty() {
        return;
    }
    let mut at = (offset % key.len() as u64) as usize;
    for byte in bytes {
        *byte ^= key[at];
        at += 1;
        if at == key.len() {
            at = 0;
        }
    }
}
struct XorReader {
    input: Arc<dyn AssetReader>,
    key: KeyMaterial,
    offset: u64,
}
impl AssetReader for XorReader {
    fn len(&self) -> crysirror_core::Result<u64> {
        self.input.len()
    }
    fn read_at(&self, offset: u64, out: &mut [u8]) -> crysirror_core::Result<usize> {
        let n = self.input.read_at(offset, out)?;
        if n > out.len() {
            return Err(crysirror_core::Error::Invalid(
                "transform source read length",
            ));
        }
        if n == 0 {
            return Ok(0);
        }
        let at = self
            .offset
            .checked_add(offset)
            .ok_or(crysirror_core::Error::Invalid("xor offset overflow"))?;
        self.key.with_bytes(|key| {
            xor_cycle_in_place(&mut out[..n], key, at);
        });
        Ok(n)
    }
}

#[cfg(test)]
mod cyclic_mask_tests {
    use super::*;
    #[test]
    fn split_reads_use_absolute_offsets_and_reapply_to_original_bytes() {
        let mut full = vec![11; 17];
        let mut split = full.clone();
        let key = [1, 4, 7];
        xor_cycle_in_place(&mut full, &key, 2);
        xor_cycle_in_place(&mut split[..5], &key, 2);
        xor_cycle_in_place(&mut split[5..], &key, 7);
        assert_eq!(full, split);
        xor_cycle_in_place(&mut full, &key, 2);
        assert_eq!(full, [11; 17]);
        xor_cycle_in_place(&mut full, &[], u64::MAX);
        assert_eq!(full, [11; 17]);
    }
}
