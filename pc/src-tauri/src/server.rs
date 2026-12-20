//! TLS WebSocket server. A phone connects once; after the hello handshake either side can send
//! `req` messages (list, mkdir, rename, delete, search, ...) and gets a `res` with the same id.
//!
//! Security model: the QR code carries a pairing key. A phone that shows up with that key for
//! the first time must be approved by the user on the PC; it then receives its own token, which
//! it uses from then on. The user can revoke a device at any time.

use std::{
    collections::HashMap,
    error::Error,
    fs,
    path::{Path, PathBuf},
    sync::{
        atomic::{AtomicU16, AtomicU64, Ordering},
        Arc, Mutex,
    },
    time::Duration,
};

use futures_util::{SinkExt, StreamExt};
use rand::RngCore;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use tokio::{
    net::{TcpListener, TcpStream},
    sync::{mpsc, oneshot},
    time::timeout,
};
use tokio_rustls::TlsAcceptor;
use tokio_tungstenite::tungstenite::Message;

use crate::{fs_list, fs_ops};

type BoxErr = Box<dyn Error + Send + Sync>;

struct Conn {
    id: u64,
    device_id: String,
    device: String,
    tx: mpsc::UnboundedSender<Message>,
}

#[derive(Clone, Serialize, Deserialize)]
pub struct Device {
    pub id: String,
    pub name: String,
    pub token: String,
    pub added: u64,
    pub last_seen: u64,
}

#[derive(Serialize)]
pub struct DeviceView {
    pub id: String,
    pub name: String,
    pub added: u64,
    pub last_seen: u64,
    pub connected: bool,
}

#[derive(Serialize)]
pub struct PendingView {
    pub id: String,
    pub name: String,
}

struct Approval {
    name: String,
    tx: Option<oneshot::Sender<bool>>,
}

pub enum Auth {
    Known,
    New,
    Denied,
}

#[derive(Serialize)]
pub struct Status {
    pub connected: bool,
    pub device: Option<String>,
    pub device_id: Option<String>,
}

#[derive(Clone)]
pub struct UploadMeta {
    pub rel: Vec<String>,
    pub size: u64,
    pub root: PathBuf,
}

impl UploadMeta {
    pub fn part_path(&self, id: &str) -> PathBuf {
        self.root.join(format!(".{id}.part"))
    }
}

#[derive(Clone, Serialize)]
pub struct Received {
    pub name: String,
    pub path: String,
    pub size: u64,
    pub at: u64,
}

pub struct Shared {
    conn: Mutex<Option<Conn>>,
    pending: Mutex<HashMap<u64, oneshot::Sender<Value>>>,
    next_id: AtomicU64,
    uploads: Mutex<HashMap<String, UploadMeta>>,
    received: Mutex<Vec<Received>>,
    dest_dir: PathBuf,
    data_dir: PathBuf,
    pairing_key: String,
    devices: Mutex<Vec<Device>>,
    approvals: Mutex<HashMap<String, Approval>>,
    phone_transfers: Mutex<Value>,
    pub upload_port: AtomicU16,
}

fn valid_upload_id(id: &str) -> bool {
    id.len() == 16 && id.bytes().all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}

fn valid_device_id(id: &str) -> bool {
    !id.is_empty() && id.len() <= 64 && id.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-')
}

fn random_hex(bytes: usize) -> String {
    let mut buf = vec![0u8; bytes];
    rand::thread_rng().fill_bytes(&mut buf);
    hex::encode(buf)
}

pub(crate) fn ct_eq(a: &str, b: &str) -> bool {
    a.len() == b.len() && a.bytes().zip(b.bytes()).fold(0u8, |acc, (x, y)| acc | (x ^ y)) == 0
}

impl Shared {
    pub fn new(dest_dir: PathBuf, data_dir: PathBuf, pairing_key: String) -> Self {
        let devices: Vec<Device> = fs::read_to_string(data_dir.join("devices.json"))
            .ok()
            .and_then(|s| serde_json::from_str(&s).ok())
            .unwrap_or_default();
        Shared {
            conn: Mutex::new(None),
            pending: Mutex::new(HashMap::new()),
            next_id: AtomicU64::new(1),
            uploads: Mutex::new(HashMap::new()),
            received: Mutex::new(Vec::new()),
            dest_dir,
            data_dir,
            pairing_key,
            devices: Mutex::new(devices),
            approvals: Mutex::new(HashMap::new()),
            phone_transfers: Mutex::new(json!([])),
            upload_port: AtomicU16::new(0),
        }
    }

    // ---------- devices and approval ----------

    fn save_devices(&self, list: &[Device]) {
        if let Ok(text) = serde_json::to_string_pretty(list) {
            let _ = fs::write(self.data_dir.join("devices.json"), text);
        }
    }

    pub fn authenticate(&self, device_id: &str, secret: &str) -> Auth {
        if !valid_device_id(device_id) {
            return Auth::Denied;
        }
        let known = self
            .devices
            .lock()
            .unwrap()
            .iter()
            .any(|d| d.id == device_id && ct_eq(&d.token, secret));
        if known {
            Auth::Known
        } else if ct_eq(secret, &self.pairing_key) {
            Auth::New
        } else {
            Auth::Denied
        }
    }

    /// Is this bearer token one that belongs to an approved, non-revoked device?
    pub fn token_valid(&self, token: &str) -> bool {
        self.devices.lock().unwrap().iter().any(|d| ct_eq(&d.token, token))
    }

    fn touch_device(&self, id: &str, name: &str) {
        let mut g = self.devices.lock().unwrap();
        if let Some(d) = g.iter_mut().find(|d| d.id == id) {
            d.last_seen = fs_ops::now_ms();
            if !name.is_empty() {
                d.name = name.to_string();
            }
        }
        let snapshot = g.clone();
        drop(g);
        self.save_devices(&snapshot);
    }

    fn add_device(&self, id: &str, name: &str) -> String {
        let token = random_hex(32);
        let now = fs_ops::now_ms();
        let mut g = self.devices.lock().unwrap();
        g.retain(|d| d.id != id);
        g.push(Device { id: id.into(), name: name.into(), token: token.clone(), added: now, last_seen: now });
        let snapshot = g.clone();
        drop(g);
        self.save_devices(&snapshot);
        token
    }

    fn remove_device_record(&self, id: &str) {
        let mut g = self.devices.lock().unwrap();
        g.retain(|d| d.id != id);
        let snapshot = g.clone();
        drop(g);
        self.save_devices(&snapshot);
    }

    fn request_approval(&self, id: &str, name: &str) -> oneshot::Receiver<bool> {
        let (tx, rx) = oneshot::channel();
        self.approvals
            .lock()
            .unwrap()
            .insert(id.to_string(), Approval { name: name.to_string(), tx: Some(tx) });
        rx
    }

    fn clear_approval(&self, id: &str) {
        self.approvals.lock().unwrap().remove(id);
    }

    pub fn resolve_approval(&self, id: &str, allow: bool) {
        let tx = self.approvals.lock().unwrap().get_mut(id).and_then(|a| a.tx.take());
        if let Some(tx) = tx {
            let _ = tx.send(allow);
        }
    }

    /// Remove a paired device and drop its connection if it is online.
    pub fn revoke(&self, id: &str) {
        self.remove_device_record(id);
        let g = self.conn.lock().unwrap();
        if let Some(c) = g.as_ref() {
            if c.device_id == id {
                let _ = c.tx.send(Message::Close(None));
            }
        }
    }

    pub fn devices_view(&self) -> Vec<DeviceView> {
        let online = self.conn.lock().unwrap().as_ref().map(|c| c.device_id.clone());
        self.devices
            .lock()
            .unwrap()
            .iter()
            .map(|d| DeviceView {
                id: d.id.clone(),
                name: d.name.clone(),
                added: d.added,
                last_seen: d.last_seen,
                connected: online.as_deref() == Some(d.id.as_str()),
            })
            .collect()
    }

    pub fn pending_view(&self) -> Vec<PendingView> {
        self.approvals
            .lock()
            .unwrap()
            .iter()
            .map(|(id, a)| PendingView { id: id.clone(), name: a.name.clone() })
            .collect()
    }

    // ---------- connection ----------

    pub fn status(&self) -> Status {
        let g = self.conn.lock().unwrap();
        Status {
            connected: g.is_some(),
            device: g.as_ref().map(|c| c.device.clone()),
            device_id: g.as_ref().map(|c| c.device_id.clone()),
        }
    }

    fn set_conn(&self, conn: Conn) {
        let old = self.conn.lock().unwrap().replace(conn);
        if let Some(old) = old {
            // A newer connection wins; ask the old one to close.
            let _ = old.tx.send(Message::Close(None));
        }
    }

    fn clear_conn(&self, id: u64) {
        let mut g = self.conn.lock().unwrap();
        if g.as_ref().map(|c| c.id) == Some(id) {
            *g = None;
            // Dropping the senders makes every waiting request fail with "disconnected".
            self.pending.lock().unwrap().clear();
            *self.phone_transfers.lock().unwrap() = json!([]);
        }
    }

    fn take_pending(&self, id: u64) -> Option<oneshot::Sender<Value>> {
        self.pending.lock().unwrap().remove(&id)
    }

    pub fn set_phone_transfers(&self, items: Value) {
        *self.phone_transfers.lock().unwrap() = items;
    }

    pub fn phone_transfers(&self) -> Value {
        self.phone_transfers.lock().unwrap().clone()
    }

    /// Ask the phone to do something and wait for the answer. `fields` is merged into the request.
    pub async fn request_json(&self, op: &str, fields: Value) -> Result<Value, String> {
        let tx = self
            .conn
            .lock()
            .unwrap()
            .as_ref()
            .map(|c| c.tx.clone())
            .ok_or("Phone is not connected")?;
        let id = self.next_id.fetch_add(1, Ordering::Relaxed);
        let (otx, orx) = oneshot::channel();
        self.pending.lock().unwrap().insert(id, otx);
        let mut msg = json!({ "t": "req", "id": id, "op": op });
        if let Value::Object(m) = fields {
            for (k, v) in m {
                // Arguments must never overwrite the envelope fields.
                if !matches!(k.as_str(), "t" | "id" | "op") {
                    msg[k] = v;
                }
            }
        }
        if tx.send(Message::Text(msg.to_string())).is_err() {
            self.take_pending(id);
            return Err("Phone disconnected".into());
        }
        match timeout(Duration::from_secs(30), orx).await {
            Ok(Ok(v)) => {
                if v["ok"].as_bool() == Some(true) {
                    Ok(v)
                } else {
                    Err(v["error"].as_str().unwrap_or("Request failed").to_string())
                }
            }
            Ok(Err(_)) => Err("Phone disconnected".into()),
            Err(_) => {
                self.take_pending(id);
                Err("Phone did not respond".into())
            }
        }
    }

    // ---------- uploads (phone to PC) ----------

    pub fn received(&self) -> Vec<Received> {
        self.received.lock().unwrap().clone()
    }

    pub fn upload_meta(&self, id: &str) -> Option<UploadMeta> {
        if !valid_upload_id(id) {
            return None;
        }
        self.uploads.lock().unwrap().get(id).cloned()
    }

    /// Register an incoming file and say how many bytes of it the PC already has.
    /// `name` may contain folders ("Trip/day1/a.jpg"); `dest` is a PC folder or empty for the
    /// default Downloads/Transfer folder.
    pub fn begin_upload(&self, id: &str, name: &str, size: u64, dest: &str) -> Result<u64, String> {
        if !valid_upload_id(id) {
            return Err("Bad upload id".into());
        }
        let root = if dest.is_empty() {
            crate::settings::check(&self.dest_dir)
                .map_err(|_| "The folder for received files is protected in Transfer's settings".to_string())?;
            fs::create_dir_all(&self.dest_dir).map_err(|e| format!("Cannot create folder: {e}"))?;
            self.dest_dir.clone()
        } else {
            let p = fs_list::resolve(dest)?;
            if !p.is_dir() {
                return Err("The destination is not a folder".into());
            }
            p
        };
        let meta = UploadMeta { rel: fs_ops::sanitize_rel(name), size, root };
        let part = meta.part_path(id);
        let mut offset = fs::metadata(&part).map(|m| m.len()).unwrap_or(0);
        if offset > size {
            let _ = fs::remove_file(&part);
            offset = 0;
        }
        self.uploads.lock().unwrap().insert(id.to_string(), meta);
        Ok(offset)
    }

    pub fn abort_upload(&self, id: &str) {
        if let Some(meta) = self.uploads.lock().unwrap().remove(id) {
            let _ = fs::remove_file(meta.part_path(id));
        }
    }

    /// Called when all bytes arrived: give the file its final name and log it.
    pub fn finish_upload(&self, id: &str) -> Result<String, String> {
        let meta = self.upload_meta(id).ok_or("Unknown upload")?;
        let part = meta.part_path(id);
        let len = fs::metadata(&part).map(|m| m.len()).map_err(|e| e.to_string())?;
        if len != meta.size {
            return Err("File is incomplete".into());
        }
        let (file_name, folders) = meta.rel.split_last().ok_or("Empty name")?;
        let mut dir = meta.root.clone();
        for f in folders {
            dir.push(f);
        }
        crate::settings::check(&dir)?;
        fs::create_dir_all(&dir).map_err(|e| format!("Cannot create folder: {e}"))?;
        let dest = fs_ops::unique_path(&dir, file_name);
        fs::rename(&part, &dest).map_err(|e| format!("Cannot save file: {e}"))?;
        self.uploads.lock().unwrap().remove(id);
        let path = dest.to_string_lossy().into_owned();
        self.received.lock().unwrap().push(Received {
            name: meta.rel.join("/"),
            path: path.clone(),
            size: len,
            at: fs_ops::now_ms(),
        });
        Ok(path)
    }

    pub fn dest_dir(&self) -> &Path {
        &self.dest_dir
    }
}

pub async fn run(
    shared: Arc<Shared>,
    listener: TcpListener,
    acceptor: TlsAcceptor,
    pc_name: String,
) {
    let ids = Arc::new(AtomicU64::new(1));
    loop {
        let (tcp, _) = match listener.accept().await {
            Ok(x) => x,
            Err(e) => {
                eprintln!("accept failed: {e}");
                tokio::time::sleep(Duration::from_millis(200)).await;
                continue;
            }
        };
        let (shared, acceptor, name, ids) =
            (shared.clone(), acceptor.clone(), pc_name.clone(), ids.clone());
        tokio::spawn(async move {
            if let Err(e) = handle(tcp, shared, acceptor, name, ids).await {
                eprintln!("connection ended: {e}");
            }
        });
    }
}

async fn send_text<S>(sink: &mut S, v: Value) -> Result<(), BoxErr>
where
    S: futures_util::Sink<Message, Error = tokio_tungstenite::tungstenite::Error> + Unpin,
{
    sink.send(Message::Text(v.to_string())).await?;
    Ok(())
}

async fn handle(
    tcp: TcpStream,
    shared: Arc<Shared>,
    acceptor: TlsAcceptor,
    pc_name: String,
    ids: Arc<AtomicU64>,
) -> Result<(), BoxErr> {
    let tls = timeout(Duration::from_secs(10), acceptor.accept(tcp)).await??;
    let ws = timeout(Duration::from_secs(10), tokio_tungstenite::accept_async(tls)).await??;
    let (mut sink, mut stream) = ws.split();

    // The first message must be a hello carrying the device id and a key or token.
    let first = timeout(Duration::from_secs(10), stream.next())
        .await?
        .ok_or("closed before hello")??;
    let hello: Value = match first {
        Message::Text(t) => serde_json::from_str(&t)?,
        _ => return Err("expected a text hello".into()),
    };
    let device_id = hello["device_id"].as_str().unwrap_or("").to_string();
    let secret = hello["key"].as_str().unwrap_or("").to_string();
    let device = hello["device"].as_str().unwrap_or("Android phone").to_string();

    let auth = if hello["t"] == "hello" {
        shared.authenticate(&device_id, &secret)
    } else {
        Auth::Denied
    };

    let mut new_token: Option<String> = None;
    match auth {
        Auth::Denied => {
            let _ = send_text(&mut sink, json!({ "t": "hello_err", "reason": "Unknown device or wrong key" })).await;
            return Err("rejected unknown device".into());
        }
        Auth::Known => shared.touch_device(&device_id, &device),
        Auth::New => {
            let mut rx = shared.request_approval(&device_id, &device);
            send_text(&mut sink, json!({ "t": "hello_pending" })).await?;
            let deadline = tokio::time::sleep(Duration::from_secs(120));
            tokio::pin!(deadline);
            // Keep reading while we wait, so the phone's keep-alive pings are answered.
            let allowed = loop {
                tokio::select! {
                    r = &mut rx => break r.unwrap_or(false),
                    _ = &mut deadline => break false,
                    m = stream.next() => match m {
                        None | Some(Err(_)) | Some(Ok(Message::Close(_))) => {
                            shared.clear_approval(&device_id);
                            return Err("phone left while waiting for approval".into());
                        }
                        _ => {}
                    },
                }
            };
            shared.clear_approval(&device_id);
            if !allowed {
                let _ = send_text(&mut sink, json!({ "t": "hello_err", "reason": "The PC did not allow this phone" })).await;
                return Err("device not approved".into());
            }
            new_token = Some(shared.add_device(&device_id, &device));
        }
    }

    let mut ok_msg = json!({
        "t": "hello_ok", "pc": pc_name,
        "upload_port": shared.upload_port.load(Ordering::Relaxed)
    });
    if let Some(tok) = &new_token {
        ok_msg["token"] = json!(tok);
    }
    if let Err(e) = send_text(&mut sink, ok_msg).await {
        if new_token.is_some() {
            shared.remove_device_record(&device_id);
        }
        return Err(e);
    }

    let id = ids.fetch_add(1, Ordering::Relaxed);
    let (tx, mut rx) = mpsc::unbounded_channel::<Message>();
    shared.set_conn(Conn { id, device_id: device_id.clone(), device, tx: tx.clone() });

    let mut writer = tokio::spawn(async move {
        while let Some(m) = rx.recv().await {
            let closing = matches!(m, Message::Close(_));
            if sink.send(m).await.is_err() || closing {
                break;
            }
        }
    });

    loop {
        // Also stop as soon as the writer has sent a Close (revoked or replaced), instead of
        // waiting for the phone to acknowledge it.
        let next = tokio::select! {
            m = stream.next() => m,
            _ = &mut writer => break,
        };
        let msg = match next {
            Some(Ok(m)) => m,
            _ => break,
        };
        match msg {
            Message::Text(t) => {
                let v: Value = match serde_json::from_str(&t) {
                    Ok(v) => v,
                    Err(_) => continue,
                };
                match v["t"].as_str() {
                    Some("res") => {
                        if let Some(rid) = v["id"].as_u64() {
                            if let Some(waiter) = shared.take_pending(rid) {
                                let _ = waiter.send(v);
                            }
                        }
                    }
                    Some("evt") => {
                        if v["kind"] == "transfers" {
                            shared.set_phone_transfers(v["items"].clone());
                        }
                    }
                    Some("req") => {
                        let req_id = v["id"].clone();
                        let op = v["op"].as_str().unwrap_or("").to_string();
                        let reply_tx = tx.clone();
                        let shared2 = shared.clone();
                        tokio::spawn(async move {
                            let reply = answer(shared2, req_id, op, v).await;
                            let _ = reply_tx.send(Message::Text(reply.to_string()));
                        });
                    }
                    _ => {}
                }
            }
            Message::Close(_) => break,
            _ => {}
        }
    }

    shared.clear_conn(id);
    writer.abort();
    Ok(())
}

fn str_arg(req: &Value, key: &str) -> String {
    req[key].as_str().unwrap_or("").to_string()
}

fn list_arg(req: &Value, key: &str) -> Vec<String> {
    req[key]
        .as_array()
        .map(|a| a.iter().filter_map(|v| v.as_str().map(|s| s.to_string())).collect())
        .unwrap_or_default()
}

async fn blocking<T: Send + 'static>(
    f: impl FnOnce() -> Result<T, String> + Send + 'static,
) -> Result<T, String> {
    tokio::task::spawn_blocking(f).await.map_err(|e| e.to_string())?
}

async fn answer(shared: Arc<Shared>, id: Value, op: String, req: Value) -> Value {
    match run_op(&shared, &op, &req).await {
        Ok(mut v) => {
            v["t"] = json!("res");
            v["id"] = id;
            v["ok"] = json!(true);
            v
        }
        Err(e) => json!({ "t": "res", "id": id, "ok": false, "error": e }),
    }
}

async fn run_op(shared: &Arc<Shared>, op: &str, req: &Value) -> Result<Value, String> {
    match op {
        "list" => {
            let path = str_arg(req, "path");
            let l = blocking(move || fs_list::list(&path)).await?;
            Ok(json!({ "path": l.path, "parent": l.parent, "entries": l.entries }))
        }
        "stat" => {
            let path = str_arg(req, "path");
            blocking(move || fs_ops::stat(&path)).await
        }
        "mkdir" => {
            let (path, name) = (str_arg(req, "path"), str_arg(req, "name"));
            blocking(move || fs_ops::mkdir(&path, &name)).await?;
            Ok(json!({}))
        }
        "rename" => {
            let (path, name) = (str_arg(req, "path"), str_arg(req, "new_name"));
            blocking(move || fs_ops::rename(&path, &name)).await?;
            Ok(json!({}))
        }
        "delete" => {
            let paths = list_arg(req, "paths");
            blocking(move || fs_ops::delete(&paths)).await?;
            Ok(json!({}))
        }
        "search" => {
            let (path, query) = (str_arg(req, "path"), str_arg(req, "query"));
            let found = blocking(move || fs_ops::search(&path, &query)).await?;
            Ok(json!({ "path": str_arg(req, "path"), "parent": null, "entries": found }))
        }
        "begin_upload" => {
            let size = req["size"].as_u64().ok_or("Missing size")?;
            let shared = shared.clone();
            let (uid, name, dest) = (str_arg(req, "upload_id"), str_arg(req, "name"), str_arg(req, "dest"));
            let offset = blocking(move || shared.begin_upload(&uid, &name, size, &dest)).await?;
            Ok(json!({ "offset": offset }))
        }
        "abort_upload" => {
            shared.abort_upload(&str_arg(req, "upload_id"));
            Ok(json!({}))
        }
        _ => Err("Unsupported operation".into()),
    }
}
