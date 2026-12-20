//! User settings kept in `settings.json` next to the pairing key, and the protected-folder guard.
//!
//! A protected folder (and everything inside it) cannot be listed, searched, opened, downloaded,
//! written to, renamed or deleted through Transfer, whether the request comes from the phone or from
//! this PC's own window. The check lives here so that every file operation goes through one place.

use std::{
    fs,
    path::{Component, Path, PathBuf},
    sync::{OnceLock, RwLock},
};

use serde::{Deserialize, Serialize};

#[derive(Clone, Serialize, Deserialize)]
#[serde(default)]
pub struct Settings {
    /// Ask "Close Transfer?" before the window closes.
    pub confirm_close: bool,
    /// Keep technical details (addresses, ports, raw error text) out of the window.
    pub hide_debug: bool,
    /// Protected folders, stored as full paths.
    pub blocked: Vec<String>,
}

impl Default for Settings {
    fn default() -> Self {
        Self { confirm_close: true, hide_debug: true, blocked: Vec::new() }
    }
}

static CURRENT: OnceLock<RwLock<Settings>> = OnceLock::new();
static FILE: OnceLock<PathBuf> = OnceLock::new();

fn cell() -> &'static RwLock<Settings> {
    CURRENT.get_or_init(|| RwLock::new(Settings::default()))
}

pub fn init(dir: &Path) {
    let file = dir.join("settings.json");
    let loaded: Settings = fs::read_to_string(&file)
        .ok()
        .and_then(|t| serde_json::from_str(&t).ok())
        .unwrap_or_default();
    *cell().write().unwrap() = loaded;
    let _ = FILE.set(file);
}

pub fn get() -> Settings {
    cell().read().unwrap().clone()
}

/// Change settings and write them to disk.
pub fn update(change: impl FnOnce(&mut Settings)) -> Result<Settings, String> {
    let snapshot = {
        let mut g = cell().write().unwrap();
        change(&mut g);
        g.clone()
    };
    if let Some(file) = FILE.get() {
        let text = serde_json::to_string_pretty(&snapshot).map_err(|e| e.to_string())?;
        fs::write(file, text).map_err(|e| format!("Cannot save settings: {e}"))?;
    }
    Ok(snapshot)
}

/// Folder separators unified, trailing slash removed, lower-cased on Windows, so paths compare reliably.
fn norm(p: &str) -> String {
    let mut s = p.replace('\\', "/");
    while s.len() > 1 && s.ends_with('/') {
        s.pop();
    }
    if cfg!(windows) {
        s = s.to_lowercase();
    }
    s
}

/// The real location of `path`: symlinks and short names resolved when it exists, and `..` removed
/// when it does not, so a crafted path cannot slip past the check.
fn real(path: &Path) -> String {
    if let Ok(c) = dunce::canonicalize(path) {
        return norm(&c.to_string_lossy());
    }
    let mut out = PathBuf::new();
    for comp in path.components() {
        match comp {
            Component::ParentDir => {
                out.pop();
            }
            Component::CurDir => {}
            other => out.push(other.as_os_str()),
        }
    }
    // The folder may not exist yet (new folder, new upload): resolve the part that does.
    if let (Some(parent), Some(name)) = (out.parent(), out.file_name()) {
        if let Ok(c) = dunce::canonicalize(parent) {
            return norm(&c.join(name).to_string_lossy());
        }
    }
    norm(&out.to_string_lossy())
}

fn blocked_list() -> Vec<String> {
    cell().read().unwrap().blocked.iter().map(|b| norm(b)).collect()
}

/// True when `path` is a protected folder or lies inside one.
pub fn is_blocked(path: &Path) -> bool {
    let list = blocked_list();
    if list.is_empty() {
        return false;
    }
    let target = real(path);
    list.iter().any(|b| target == *b || target.starts_with(&format!("{b}/")))
}

/// True when `path` is inside a protected folder, or is a folder that has one inside it.
/// Renaming or deleting such a folder would change or remove the protected one.
pub fn touches_blocked(path: &Path) -> bool {
    let list = blocked_list();
    if list.is_empty() {
        return false;
    }
    let target = real(path);
    list.iter().any(|b| {
        target == *b || target.starts_with(&format!("{b}/")) || b.starts_with(&format!("{target}/"))
    })
}

const MESSAGE: &str = "This folder is protected in Transfer's settings";

pub fn check(path: &Path) -> Result<(), String> {
    if is_blocked(path) {
        Err(MESSAGE.into())
    } else {
        Ok(())
    }
}

pub fn check_not_touching(path: &Path) -> Result<(), String> {
    if touches_blocked(path) {
        Err("This item is, or contains, a protected folder".into())
    } else {
        Ok(())
    }
}

/// Start protecting a folder. Returns the updated settings.
pub fn block(path: &str) -> Result<Settings, String> {
    let canon = dunce::canonicalize(path).map_err(|e| format!("Cannot open that folder: {e}"))?;
    if !canon.is_dir() {
        return Err("Choose a folder, not a file".into());
    }
    if canon.parent().is_none() {
        return Err("Choose a folder inside a drive, not the whole drive".into());
    }
    let text = canon.to_string_lossy().into_owned();
    update(|s| {
        if !s.blocked.iter().any(|b| norm(b) == norm(&text)) {
            s.blocked.push(text.clone());
        }
    })
}

pub fn unblock(path: &str) -> Result<Settings, String> {
    let key = norm(path);
    update(|s| s.blocked.retain(|b| norm(b) != key))
}
