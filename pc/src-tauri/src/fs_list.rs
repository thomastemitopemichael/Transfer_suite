//! Folder listing for the "list" operation, used when the phone browses the PC.

use std::{
    fs::{self, Metadata},
    path::{Path, PathBuf},
    time::UNIX_EPOCH,
};

use serde::Serialize;

#[derive(Serialize)]
pub struct Entry {
    pub name: String,
    pub path: String,
    pub dir: bool,
    pub size: u64,
    /// Milliseconds since the Unix epoch (0 when unknown).
    pub mtime: u64,
}

pub struct Listing {
    pub path: String,
    pub parent: Option<String>,
    pub entries: Vec<Entry>,
}

pub fn entry_from(path: &Path, meta: &Metadata) -> Entry {
    Entry {
        name: path
            .file_name()
            .map(|n| n.to_string_lossy().into_owned())
            .unwrap_or_else(|| path.to_string_lossy().into_owned()),
        path: path.to_string_lossy().into_owned(),
        dir: meta.is_dir(),
        size: if meta.is_dir() { 0 } else { meta.len() },
        mtime: meta
            .modified()
            .ok()
            .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
            .map(|d| d.as_millis() as u64)
            .unwrap_or(0),
    }
}

pub fn sort_entries(entries: &mut [Entry]) {
    entries.sort_by(|a, b| {
        b.dir
            .cmp(&a.dir)
            .then_with(|| a.name.to_lowercase().cmp(&b.name.to_lowercase()))
    });
}

/// An empty `path` means the user's home folder.
pub fn resolve(path: &str) -> Result<PathBuf, String> {
    let dir: PathBuf = if path.is_empty() {
        dirs::home_dir().ok_or("No home folder found")?
    } else {
        PathBuf::from(path)
    };
    let real = dunce::canonicalize(&dir).map_err(|e| format!("Cannot open folder: {e}"))?;
    crate::settings::check(&real)?;
    Ok(real)
}

pub fn list(path: &str) -> Result<Listing, String> {
    let dir = resolve(path)?;
    let rd = fs::read_dir(&dir).map_err(|e| format!("Cannot read folder: {e}"))?;

    let mut entries = Vec::new();
    for item in rd.flatten() {
        let Ok(meta) = item.metadata() else { continue };
        // Protected folders are hidden completely.
        if crate::settings::is_blocked(&item.path()) {
            continue;
        }
        entries.push(entry_from(&item.path(), &meta));
    }
    sort_entries(&mut entries);

    Ok(Listing {
        path: dir.to_string_lossy().into_owned(),
        parent: dir.parent().map(|p| p.to_string_lossy().into_owned()),
        entries,
    })
}
