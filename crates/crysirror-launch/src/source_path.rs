// SPDX-License-Identifier: MPL-2.0
//! Host launch/detection paths over a local directory capability.
//! This facade is not visible to VMs; runtime reads use the shared VFS directly.
use anyhow::{ensure, Result};
use crysirror_core::service::AssetReader;
use std::{
    borrow::Cow,
    fmt,
    io::{self, Read, Seek, SeekFrom},
    path::{Path, PathBuf},
    sync::{Arc, Mutex},
};

#[derive(Clone)]
pub struct SourcePath {
    path: PathBuf,
}
impl AsRef<SourcePath> for SourcePath {
    fn as_ref(&self) -> &Self {
        self
    }
}
impl fmt::Display for SourcePath {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        self.path.display().fmt(f)
    }
}
impl fmt::Debug for SourcePath {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        fmt::Display::fmt(self, f)
    }
}
impl SourcePath {
    pub fn local(path: impl AsRef<Path>) -> Self {
        Self {
            path: path.as_ref().into(),
        }
    }
    pub fn from_input(path: &Path) -> Result<Self> {
        let text = path.to_string_lossy();
        ensure!(
            !text.contains("://"),
            "unsupported game source protocol; only local paths are supported"
        );
        Ok(Self::local(path))
    }
    pub fn local_path(&self) -> Option<&Path> {
        Some(self.path.as_path())
    }
    pub fn is_remote(&self) -> bool {
        false
    }
    pub fn file_name(&self) -> Option<&std::ffi::OsStr> {
        self.path.file_name()
    }
    pub fn join(&self, path: impl AsRef<Path>) -> Self {
        Self {
            path: self.path.join(path),
        }
    }
    pub fn to_path_buf(&self) -> Self {
        self.clone()
    }
    pub fn parent(&self) -> Option<Self> {
        Some(Self {
            path: self.path.parent()?.into(),
        })
    }
    pub fn display(&self) -> &Self {
        self
    }
    pub fn to_string_lossy(&self) -> Cow<'_, str> {
        self.path.to_string_lossy()
    }
    pub fn canonicalize(&self) -> Result<Self> {
        Ok(Self::local(self.path.canonicalize()?))
    }
    pub fn starts_with(&self, other: impl AsRef<SourcePath>) -> bool {
        self.path.starts_with(&other.as_ref().path)
    }
    pub fn strip_prefix(&self, other: impl AsRef<SourcePath>) -> Result<&Path> {
        ensure!(
            self.starts_with(other.as_ref()),
            "source path is outside selected directory"
        );
        Ok(self.path.strip_prefix(&other.as_ref().path)?)
    }
    pub fn metadata(&self) -> io::Result<Metadata> {
        let m = std::fs::metadata(&self.path)?;
        Ok(Metadata {
            file: m.is_file(),
            directory: m.is_dir(),
            len: m.len(),
        })
    }
    pub fn is_file(&self) -> bool {
        self.metadata().is_ok_and(|m| m.is_file())
    }
    pub fn is_dir(&self) -> bool {
        self.metadata().is_ok_and(|m| m.is_dir())
    }
    pub fn exists(&self) -> bool {
        self.metadata().is_ok()
    }
    pub fn read(&self) -> io::Result<Vec<u8>> {
        let file = SourceFile::open(self)?;
        let limit = 64 * 1024 * 1024;
        if file.metadata()?.len() > limit {
            return Err(io::Error::other("detection whole-file budget"));
        }
        let mut bytes = Vec::new();
        file.take(limit + 1).read_to_end(&mut bytes)?;
        if bytes.len() as u64 > limit {
            return Err(io::Error::other("detection whole-file budget"));
        }
        Ok(bytes)
    }
    pub fn read_dir(&self) -> io::Result<std::vec::IntoIter<io::Result<SourceEntry>>> {
        let names = std::fs::read_dir(&self.path)?
            .map(|entry| entry.map(|entry| entry.file_name()))
            .collect::<io::Result<Vec<_>>>()?;
        Ok(names
            .into_iter()
            .map(|name| {
                Ok(SourceEntry {
                    path: self.join(&name),
                    name,
                })
            })
            .collect::<Vec<_>>()
            .into_iter())
    }
}
#[derive(Clone, Copy)]
pub struct Metadata {
    file: bool,
    directory: bool,
    len: u64,
}
impl Metadata {
    pub fn is_file(&self) -> bool {
        self.file
    }
    pub fn is_dir(&self) -> bool {
        self.directory
    }
    pub fn len(&self) -> u64 {
        self.len
    }
}
pub struct SourceEntry {
    path: SourcePath,
    name: std::ffi::OsString,
}
impl SourceEntry {
    pub fn path(&self) -> SourcePath {
        self.path.clone()
    }
    pub fn file_name(&self) -> std::ffi::OsString {
        self.name.clone()
    }
    pub fn metadata(&self) -> io::Result<Metadata> {
        self.path.metadata()
    }
    pub fn file_type(&self) -> io::Result<Metadata> {
        self.metadata()
    }
}
pub struct SourceFile {
    source: Arc<dyn AssetReader>,
    position: u64,
}
impl SourceFile {
    pub fn open(path: impl AsRef<SourcePath>) -> io::Result<Self> {
        let file = std::fs::File::open(&path.as_ref().path)?;
        let len = file.metadata()?.len();
        Ok(Self {
            source: Arc::new(LocalFile {
                file: Mutex::new(file),
                len,
            }),
            position: 0,
        })
    }
    pub fn metadata(&self) -> io::Result<Metadata> {
        Ok(Metadata {
            file: true,
            directory: false,
            len: self.source.len().map_err(|e| io::Error::other(e.to_string()))?,
        })
    }
}
impl Read for SourceFile {
    fn read(&mut self, out: &mut [u8]) -> io::Result<usize> {
        let count = self
            .source
            .read_at(self.position, out)
            .map_err(|e| io::Error::other(e.to_string()))?;
        self.position += count as u64;
        Ok(count)
    }
}
impl Seek for SourceFile {
    fn seek(&mut self, from: SeekFrom) -> io::Result<u64> {
        let at = match from {
            SeekFrom::Start(n) => i128::from(n),
            SeekFrom::Current(n) => i128::from(self.position) + i128::from(n),
            SeekFrom::End(n) => {
                i128::from(self.source.len().map_err(|e| io::Error::other(e.to_string()))?)
                    + i128::from(n)
            }
        };
        self.position =
            u64::try_from(at).map_err(|_| io::Error::from(io::ErrorKind::InvalidInput))?;
        Ok(self.position)
    }
}
pub struct LocalFile {
    file: Mutex<std::fs::File>,
    len: u64,
}
impl AssetReader for LocalFile {
    fn len(&self) -> crysirror_core::Result<u64> {
        Ok(self.len)
    }
    fn read_at(&self, offset: u64, out: &mut [u8]) -> crysirror_core::Result<usize> {
        let mut f = self
            .file
            .lock()
            .map_err(|_| crysirror_core::Error::Invalid("local file lock"))?;
        f.seek(SeekFrom::Start(offset))
            .and_then(|_| f.read(out))
            .map_err(|e| crysirror_core::Error::Io(e.to_string()))
    }
}
