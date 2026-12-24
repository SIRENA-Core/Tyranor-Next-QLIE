// SPDX-License-Identifier: MPL-2.0
//! QLIE (FilePack 1.0-3.1, ABMP7/10/11/12) and EVB archive plugins.
use crate::common::*;
use anyhow::{ensure, Context, Result};
use crysirror_core::service::AssetReader;
use crysirror_resource::{
    Archive, ArchiveEntry, ArchiveFormat, DecodeContext, Probe,
};
use std::sync::Arc;

mod abmp;
mod evb;
mod qlie_pack;

pub(crate) enum Plan {
    Raw,
    Decode(DecodeFn),
    Unsupported(&'static str),
}
pub(crate) struct Row {
    pub path: String,
    pub offset: u64,
    pub stored: u64,
    pub size: u64,
    pub plan: Plan,
    pub meta: serde_json::Value,
}
impl Row {
    pub fn raw(path: String, offset: u64, size: u64) -> Self {
        Self {
            path,
            offset,
            stored: size,
            size,
            plan: Plan::Raw,
            meta: serde_json::Value::Null,
        }
    }
    pub fn packed(path: String, offset: u64, stored: u64, size: u64, plan: Plan) -> Self {
        Self {
            path,
            offset,
            stored,
            size,
            plan,
            meta: serde_json::Value::Null,
        }
    }
    pub fn meta(mut self, meta: serde_json::Value) -> Self {
        self.meta = meta;
        self
    }
}
type OpenFn = fn(&dyn AssetReader, &DecodeContext) -> Result<Vec<Row>>;
type ProbeFn = fn(&dyn AssetReader) -> Result<bool>;
pub(crate) struct Legacy {
    pub id: &'static str,
    pub probe: Option<ProbeFn>,
    pub open: OpenFn,
}
impl ArchiveFormat for Legacy {
    fn id(&self) -> &'static str {
        self.id
    }
    fn probe(&self, source: &dyn AssetReader) -> Result<Probe> {
        let Some(probe) = self.probe else {
            return Ok(Probe::NO);
        };
        Ok(if probe(source).unwrap_or(false) {
            Probe::YES
        } else {
            Probe::NO
        })
    }
    fn open(
        &self,
        source: Arc<dyn AssetReader>,
        context: &DecodeContext,
    ) -> Result<Box<dyn Archive>> {
        let rows = (self.open)(source.as_ref(), context)?;
        finish(self.id, source, context, rows)
    }
}
fn finish(
    format: &'static str,
    source: Arc<dyn AssetReader>,
    context: &DecodeContext,
    rows: Vec<Row>,
) -> Result<Box<dyn Archive>> {
    limits(context, rows.len())?;
    let source_size = length(source.as_ref())?;
    let mut entries = Vec::with_capacity(rows.len());
    let mut plans = Vec::with_capacity(rows.len());
    for (id, row) in rows.into_iter().enumerate() {
        range(source_size, row.offset, row.stored)?;
        ensure!(
            matches!(row.plan, Plan::Raw) || row.size <= context.limits.max_entry_size,
            "{format} entry byte limit"
        );
        let mut metadata = serde_json::json!({"format": format, "offset": row.offset});
        if let serde_json::Value::Object(extra) = row.meta {
            metadata.as_object_mut().unwrap().extend(extra);
        }
        plans.push(match row.plan {
            Plan::Raw => {
                ensure!(row.stored == row.size, "{format} stored size mismatch");
                EntryPlan::Raw { offset: row.offset }
            }
            Plan::Decode(decode) => EntryPlan::Decode {
                offset: row.offset,
                decode,
            },
            Plan::Unsupported(reason) => EntryPlan::Unsupported(reason),
        });
        entries.push(ArchiveEntry {
            id: id as u32,
            path: row.path,
            size: row.size,
            stored_size: row.stored,
            metadata,
        });
    }
    Ok(Box::new(ParsedArchive {
        format,
        source,
        entries,
        plans,
    }))
}

static FORMATS: &[Legacy] = &[
    Legacy {
        id: "evb/container",
        probe: Some(evb::probe),
        open: evb::open,
    },
    Legacy {
        id: "qlie/abmp7",
        probe: Some(|s| magic(s, 0, b"ABMP7")),
        open: abmp::abmp7,
    },
    Legacy {
        id: "qlie/abmp10",
        probe: Some(|s| {
            Ok(magic(s, 0, b"abmp10\0\0\0\0\0\0\0\0\0\0")?
                || magic(s, 0, b"abmp11\0\0\0\0\0\0\0\0\0\0")?
                || magic(s, 0, b"abmp12\0\0\0\0\0\0\0\0\0\0")?)
        }),
        open: abmp::abmp10,
    },
    Legacy {
        id: "qlie/pack",
        probe: Some(qlie_pack::probe_pack),
        open: qlie_pack::pack,
    },
];

pub(crate) fn formats() -> impl Iterator<Item = &'static Legacy> {
    FORMATS.iter()
}

pub(crate) fn magic(source: &dyn AssetReader, at: u64, expected: &[u8]) -> Result<bool> {
    let end = at + expected.len() as u64;
    Ok(length(source)? >= end && bytes(source, at, expected.len() as u64, 64)? == expected)
}
pub(crate) fn index(
    source: &dyn AssetReader,
    context: &DecodeContext,
    offset: u64,
    size: u64,
) -> Result<Vec<u8>> {
    bytes(source, offset, size, context.limits.max_index_size)
}
pub(crate) fn zstr(raw: &[u8]) -> &[u8] {
    &raw[..raw.iter().position(|b| *b == 0).unwrap_or(raw.len())]
}
pub(crate) fn decode(
    f: impl Fn(&[u8], &ArchiveEntry) -> Result<Vec<u8>> + Send + Sync + 'static,
) -> Plan {
    Plan::Decode(Arc::new(move |data, entry, _| f(data, entry)))
}
pub(crate) fn le32(b: &[u8], at: usize) -> Result<u32> {
    Ok(u32::from_le_bytes(
        b.get(at..at + 4)
            .context("truncated archive field")?
            .try_into()?,
    ))
}
pub(crate) fn u32_at(s: &dyn AssetReader, at: u64) -> Result<u32> {
    le32(&bytes(s, at, 4, 4)?, 0)
}
pub(crate) fn u16_at(s: &dyn AssetReader, at: u64) -> Result<u16> {
    Ok(u16::from_le_bytes(bytes(s, at, 2, 2)?.try_into().unwrap()))
}
