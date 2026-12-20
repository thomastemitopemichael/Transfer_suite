//! File operations the phone (or the PC window) can ask for: new folder, rename, delete,
//! search, stat. Also name helpers shared with the upload code.

use std::{
    fs,
    path::{Path, PathBuf},
    time::{SystemTime, UNIX_EPOCH},
};

use serde_json::{json, Value};

use crate::fs_list::{entry_from, resolve, sort_entries, Entry};

/// Keep only a plain file name that is safe to create on Windows.
pub fn sanitize_name(name: &str) -> String {
    let base = name.rsplit(|c| c == '/' || c == '\\').next().unwrap_or("");
    let cleaned: String = base
        .chars()
        .map(|c| if c.is_control() || "<>:\"|?*".contains(c) { '_' } else { c })
        .collect();
    let cleaned = cleaned.trim_matches(|c| c == '.' || c == ' ').to_string();
    let cleaned: String = cleaned.chars().take(150).collect();
    if cleaned.is_empty() {
        "file".to_string()
    } else {
        cleaned
    }
}

/// Split a relative path such as "Photos/2024/a.jpg" into safe components.
pub fn sanitize_rel(name: &str) -> Vec<String> {
    let mut out: Vec<String> = name
        .split(|c| c == '/' || c == '\\')
        .filter(|p| !p.is_empty() && *p != "." && *p != "..")
        .map(sanitize_name)
        .collect();
    if out.is_empty() {
        out.push("file".to_string());
    }
    out
}

pub fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

pub fn unique_path(dir: &Path, name: &str) -> PathBuf {
    let first = dir.join(name);
    if !first.exists() {
        return first;
    }
    let p = Path::new(name);
    let stem = p.file_stem().and_then(|s| s.to_str()).unwrap_or("file");
    let ext = p.extension().and_then(|s| s.to_str());
    for i in 1..10_000 {
        let candidate = match ext {
            Some(e) => format!("{stem} ({i}).{e}"),
            None => format!("{stem} ({i})"),
        };
        let path = dir.join(candidate);
        if !path.exists() {
            return path;
        }
    }
    dir.join(format!("{stem}-{}", now_ms()))
}

pub fn stat(path: &str) -> Result<Value, String> {
    let p = PathBuf::from(path);
    crate::settings::check(&p)?;
    let meta = fs::metadata(&p).map_err(|e| format!("Cannot read this item: {e}"))?;
    let e = entry_from(&p, &meta);
    Ok(json!({ "name": e.name, "path": e.path, "dir": e.dir, "size": e.size, "mtime": e.mtime }))
}

pub fn mkdir(parent: &str, name: &str) -> Result<(), String> {
    let dir = resolve(parent)?;
    let target = dir.join(sanitize_name(name));
    if target.exists() {
        return Err("A file or folder with that name already exists".into());
    }
    fs::create_dir(&target).map_err(|e| format!("Cannot create folder: {e}"))
}

pub fn rename(path: &str, new_name: &str) -> Result<(), String> {
    let src = PathBuf::from(path);
    crate::settings::check_not_touching(&src)?;
    let parent = src.parent().ok_or("Cannot rename this item")?;
    let dst = parent.join(sanitize_name(new_name));
    if dst.exists() {
        return Err("A file or folder with that name already exists".into());
    }
    fs::rename(&src, &dst).map_err(|e| format!("Cannot rename: {e}"))
}

pub fn delete(paths: &[String]) -> Result<(), String> {
    let home = dirs::home_dir();
    for p in paths {
        let pb = PathBuf::from(p);
        crate::settings::check_not_touching(&pb)?;
        if pb.parent().is_none() || home.as_deref() == Some(pb.as_path()) {
            return Err("Refusing to delete this folder".into());
        }
        let meta = fs::symlink_metadata(&pb).map_err(|e| format!("Cannot find {p}: {e}"))?;
        let res = if meta.is_dir() { fs::remove_dir_all(&pb) } else { fs::remove_file(&pb) };
        res.map_err(|e| format!("Cannot delete {}: {e}", pb.display()))?;
    }
    Ok(())
}

pub fn search(root: &str, query: &str) -> Result<Vec<Entry>, String> {
    const LIMIT: usize = 300;
    const MAX_DEPTH: usize = 10;
    let q = query.trim().to_lowercase();
    if q.is_empty() {
        return Ok(Vec::new());
    }
    let start = resolve(root)?;
    let mut out: Vec<Entry> = Vec::new();
    let mut stack: Vec<(PathBuf, usize)> = vec![(start, 0)];
    while let Some((dir, depth)) = stack.pop() {
        let Ok(rd) = fs::read_dir(&dir) else { continue };
        for item in rd.flatten() {
            let Ok(meta) = item.metadata() else { continue };
            let path = item.path();
            if crate::settings::is_blocked(&path) {
                continue;
            }
            let name = item.file_name().to_string_lossy().to_lowercase();
            if name.contains(&q) {
                out.push(entry_from(&path, &meta));
                if out.len() >= LIMIT {
                    sort_entries(&mut out);
                    return Ok(out);
                }
            }
            if meta.is_dir() && depth < MAX_DEPTH {
                stack.push((path, depth + 1));
            }
        }
    }
    sort_entries(&mut out);
    Ok(out)
}
