//! Minimal HTTPS endpoint for file bytes. The phone is always the HTTP client:
//!
//! * `PUT /upload/<id>` with `X-Offset` and `Content-Length`: the phone sends a file. Bytes are
//!   appended to a `.part` file, so an interrupted transfer continues where the PC stopped.
//! * `GET /download?path=<pc path>` with an optional `Range: bytes=N-`: the phone fetches a file
//!   from the PC and can resume the same way.
//!
//! Every request needs `Authorization: Bearer <device token>` from an approved device.

use std::{collections::HashMap, error::Error, io::SeekFrom, sync::Arc, time::Duration};

use serde_json::{json, Value};
use tokio::{
    fs::{File, OpenOptions},
    io::{AsyncRead, AsyncReadExt, AsyncSeekExt, AsyncWrite, AsyncWriteExt},
    net::{TcpListener, TcpStream},
    time::timeout,
};
use tokio_rustls::TlsAcceptor;

use crate::server::Shared;

type BoxErr = Box<dyn Error + Send + Sync>;

struct Req {
    method: String,
    target: String,
    headers: HashMap<String, String>,
}

pub async fn run(shared: Arc<Shared>, listener: TcpListener, acceptor: TlsAcceptor) {
    loop {
        let (tcp, _) = match listener.accept().await {
            Ok(x) => x,
            Err(_) => {
                tokio::time::sleep(Duration::from_millis(200)).await;
                continue;
            }
        };
        let (shared, acceptor) = (shared.clone(), acceptor.clone());
        tokio::spawn(async move {
            if let Err(e) = handle(tcp, shared, acceptor).await {
                eprintln!("transfer ended: {e}");
            }
        });
    }
}

async fn handle(tcp: TcpStream, shared: Arc<Shared>, acceptor: TlsAcceptor) -> Result<(), BoxErr> {
    let mut tls = timeout(Duration::from_secs(10), acceptor.accept(tcp)).await??;
    let (head, leftover) = read_head(&mut tls).await?;
    let req = parse(&head);

    let authorised = req
        .headers
        .get("authorization")
        .and_then(|v| v.strip_prefix("Bearer "))
        .map(|t| shared.token_valid(t))
        .unwrap_or(false);

    let result = if !authorised {
        Ok((401, json!({ "error": "Unknown device" })))
    } else if req.method == "PUT" && req.target.starts_with("/upload/") {
        receive(&mut tls, &shared, &req, leftover).await
    } else if req.method == "GET" && req.target.starts_with("/download") {
        match send_file(&mut tls, &req).await {
            Ok(None) => {
                let _ = tls.shutdown().await;
                return Ok(());
            }
            Ok(Some(err)) => Ok(err),
            Err(e) => return Err(e),
        }
    } else {
        Ok((404, json!({ "error": "Not found" })))
    };

    let (code, body) = match result {
        Ok(r) => r,
        Err(e) => (500, json!({ "error": e.to_string() })),
    };
    respond(&mut tls, code, &body.to_string()).await?;
    let _ = tls.shutdown().await;
    Ok(())
}

fn parse(head: &str) -> Req {
    let mut lines = head.split("\r\n");
    let request_line = lines.next().unwrap_or("");
    let mut parts = request_line.split_whitespace();
    let method = parts.next().unwrap_or("").to_string();
    let target = parts.next().unwrap_or("").to_string();
    let mut headers = HashMap::new();
    for l in lines {
        if let Some((k, v)) = l.split_once(':') {
            headers.insert(k.trim().to_ascii_lowercase(), v.trim().to_string());
        }
    }
    Req { method, target, headers }
}

async fn read_head<R: AsyncRead + Unpin>(r: &mut R) -> Result<(String, Vec<u8>), BoxErr> {
    let mut buf: Vec<u8> = Vec::new();
    let mut tmp = [0u8; 4096];
    loop {
        let n = timeout(Duration::from_secs(15), r.read(&mut tmp)).await??;
        if n == 0 {
            return Err("closed before request".into());
        }
        buf.extend_from_slice(&tmp[..n]);
        if let Some(pos) = buf.windows(4).position(|w| w == b"\r\n\r\n") {
            let head = String::from_utf8_lossy(&buf[..pos]).into_owned();
            let leftover = buf[pos + 4..].to_vec();
            return Ok((head, leftover));
        }
        if buf.len() > 16 * 1024 {
            return Err("request header too large".into());
        }
    }
}

// ---------------------------------------------------------------- phone to PC

async fn receive<R: AsyncRead + Unpin>(
    r: &mut R,
    shared: &Shared,
    req: &Req,
    leftover: Vec<u8>,
) -> Result<(u16, Value), BoxErr> {
    let id = req.target.strip_prefix("/upload/").unwrap_or("");
    let Some(meta) = shared.upload_meta(id) else {
        return Ok((404, json!({ "error": "Unknown upload" })));
    };
    let offset: u64 = req.headers.get("x-offset").and_then(|v| v.parse().ok()).unwrap_or(0);
    let Some(len) = req.headers.get("content-length").and_then(|v| v.parse::<u64>().ok()) else {
        return Ok((400, json!({ "error": "Missing Content-Length" })));
    };
    if offset.checked_add(len) != Some(meta.size) {
        return Ok((400, json!({ "error": "Offset and length do not add up to the file size" })));
    }

    let part = meta.part_path(id);
    let current = tokio::fs::metadata(&part).await.map(|m| m.len()).unwrap_or(0);
    if current != offset {
        return Ok((409, json!({ "error": "Offset mismatch", "offset": current })));
    }

    let mut file = OpenOptions::new().create(true).append(true).open(&part).await?;
    let mut remaining = len;
    let take = leftover.len().min(remaining as usize);
    file.write_all(&leftover[..take]).await?;
    remaining -= take as u64;

    let mut buf = vec![0u8; 64 * 1024];
    while remaining > 0 {
        let want = buf.len().min(remaining as usize);
        let n = match timeout(Duration::from_secs(30), r.read(&mut buf[..want])).await {
            Ok(Ok(n)) if n > 0 => n,
            other => {
                // The phone dropped or stalled. Keep what arrived so the next attempt can resume.
                file.flush().await?;
                let why = match other {
                    Ok(Ok(_)) => "phone closed the connection mid-transfer".to_string(),
                    Ok(Err(e)) => e.to_string(),
                    Err(_) => "phone stopped sending".to_string(),
                };
                return Err(why.into());
            }
        };
        file.write_all(&buf[..n]).await?;
        remaining -= n as u64;
    }
    file.flush().await?;
    drop(file);

    match shared.finish_upload(id) {
        Ok(final_path) => Ok((200, json!({ "done": true, "path": final_path }))),
        Err(e) => Ok((500, json!({ "error": e }))),
    }
}

// ---------------------------------------------------------------- PC to phone

fn pct_decode(s: &str) -> String {
    let b = s.as_bytes();
    let mut out = Vec::with_capacity(b.len());
    let mut i = 0;
    while i < b.len() {
        if b[i] == b'%' && i + 2 < b.len() {
            let hex = std::str::from_utf8(&b[i + 1..i + 3]).ok();
            if let Some(v) = hex.and_then(|h| u8::from_str_radix(h, 16).ok()) {
                out.push(v);
                i += 3;
                continue;
            }
        }
        out.push(b[i]);
        i += 1;
    }
    String::from_utf8_lossy(&out).into_owned()
}

fn query_param(target: &str, key: &str) -> Option<String> {
    let q = target.split_once('?')?.1;
    q.split('&')
        .filter_map(|kv| kv.split_once('='))
        .find(|(k, _)| *k == key)
        .map(|(_, v)| pct_decode(v))
}

/// Parse `bytes=START-` or `bytes=START-END` into an inclusive range.
fn parse_range(header: &str, total: u64) -> Option<(u64, u64)> {
    let spec = header.strip_prefix("bytes=")?;
    let (a, b) = spec.split_once('-')?;
    let start: u64 = a.trim().parse().ok()?;
    let end: u64 = if b.trim().is_empty() { total.checked_sub(1)? } else { b.trim().parse().ok()? };
    if start > end || end >= total {
        return None;
    }
    Some((start, end))
}

/// Stream a PC file to the phone. Returns `Ok(None)` when the response was fully written, or
/// `Ok(Some((code, json)))` when the caller should send an error response instead.
async fn send_file<W: AsyncWrite + Unpin>(
    w: &mut W,
    req: &Req,
) -> Result<Option<(u16, Value)>, BoxErr> {
    let Some(path) = query_param(&req.target, "path") else {
        return Ok(Some((400, json!({ "error": "Missing path" }))));
    };
    if let Err(msg) = crate::settings::check(std::path::Path::new(&path)) {
        return Ok(Some((403, json!({ "error": msg }))));
    }
    let mut file = match File::open(&path).await {
        Ok(f) => f,
        Err(e) => return Ok(Some((404, json!({ "error": format!("Cannot open file: {e}") })))),
    };
    let meta = file.metadata().await?;
    if !meta.is_file() {
        return Ok(Some((400, json!({ "error": "Not a file" }))));
    }
    let total = meta.len();

    let (status, start, end) = match req.headers.get("range") {
        Some(h) => match parse_range(h, total) {
            Some((s, e)) => ("206 Partial Content", s, e),
            None => return Ok(Some((416, json!({ "error": "Bad range", "size": total })))),
        },
        None => ("200 OK", 0, total.saturating_sub(1)),
    };
    let len = if total == 0 { 0 } else { end - start + 1 };

    let mut head = format!(
        "HTTP/1.1 {status}\r\nContent-Type: application/octet-stream\r\nAccept-Ranges: bytes\r\nContent-Length: {len}\r\nConnection: close\r\n"
    );
    if status.starts_with("206") {
        head.push_str(&format!("Content-Range: bytes {start}-{end}/{total}\r\n"));
    }
    head.push_str("\r\n");
    w.write_all(head.as_bytes()).await?;

    file.seek(SeekFrom::Start(start)).await?;
    let mut remaining = len;
    let mut buf = vec![0u8; 64 * 1024];
    while remaining > 0 {
        let want = buf.len().min(remaining as usize);
        let n = file.read(&mut buf[..want]).await?;
        if n == 0 {
            return Err("file shrank while sending".into());
        }
        timeout(Duration::from_secs(30), w.write_all(&buf[..n])).await??;
        remaining -= n as u64;
    }
    w.flush().await?;
    Ok(None)
}

async fn respond<W: AsyncWrite + Unpin>(w: &mut W, code: u16, body: &str) -> std::io::Result<()> {
    let text = match code {
        200 => "OK",
        400 => "Bad Request",
        401 => "Unauthorized",
        404 => "Not Found",
        405 => "Method Not Allowed",
        409 => "Conflict",
        403 => "Forbidden",
        416 => "Range Not Satisfiable",
        _ => "Internal Server Error",
    };
    let msg = format!(
        "HTTP/1.1 {code} {text}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
        body.len()
    );
    w.write_all(msg.as_bytes()).await
}
