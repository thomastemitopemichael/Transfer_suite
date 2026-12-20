#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod fs_list;
mod fs_ops;
mod server;
mod settings;
mod tls;
mod upload;

use std::{error::Error, fs, path::Path, sync::Arc};

use mdns_sd::{ServiceDaemon, ServiceInfo};
use qrcode::{render::svg, QrCode};
use rand::RngCore;
use serde::Serialize;
use serde_json::{json, Value};
use tauri::{Emitter, Manager, State};
use tokio::net::TcpListener;

use server::{DeviceView, PendingView, Received, Shared, Status};

const PREFERRED_PORT: u16 = 47890;

struct AppState {
    shared: Arc<Shared>,
    pairing: PairingInfo,
    _mdns: Option<ServiceDaemon>,
}

#[derive(Clone, Serialize)]
struct PairingInfo {
    qr_svg: String,
    host: String,
    port: u16,
    name: String,
    dest: String,
}

#[derive(Serialize)]
struct Devices {
    paired: Vec<DeviceView>,
    pending: Vec<PendingView>,
}

#[tauri::command]
fn pairing_info(state: State<'_, AppState>) -> PairingInfo {
    state.pairing.clone()
}

#[tauri::command]
fn status(state: State<'_, AppState>) -> Status {
    state.shared.status()
}

#[tauri::command]
fn received(state: State<'_, AppState>) -> Vec<Received> {
    state.shared.received()
}

#[tauri::command]
fn transfers(state: State<'_, AppState>) -> Value {
    state.shared.phone_transfers()
}

#[tauri::command]
fn devices(state: State<'_, AppState>) -> Devices {
    Devices { paired: state.shared.devices_view(), pending: state.shared.pending_view() }
}

#[tauri::command]
fn approve_device(state: State<'_, AppState>, id: String, allow: bool) {
    state.shared.resolve_approval(&id, allow);
}

#[tauri::command]
fn revoke_device(state: State<'_, AppState>, id: String) {
    state.shared.revoke(&id);
}

/// Send any request to the connected phone (list, mkdir, fetch, send, thumb, pause, ...).
#[tauri::command]
async fn phone_call(state: State<'_, AppState>, op: String, args: Value) -> Result<Value, String> {
    state.shared.request_json(&op, args).await
}

// ---- settings and window ----

#[tauri::command]
fn get_settings() -> settings::Settings {
    settings::get()
}

#[tauri::command]
fn set_setting(key: String, value: bool) -> Result<settings::Settings, String> {
    settings::update(|s| match key.as_str() {
        "confirm_close" => s.confirm_close = value,
        "hide_debug" => s.hide_debug = value,
        _ => {}
    })
}

#[tauri::command]
async fn block_folder(path: String) -> Result<settings::Settings, String> {
    tauri::async_runtime::spawn_blocking(move || settings::block(&path))
        .await
        .map_err(|e| e.to_string())?
}

#[tauri::command]
fn unblock_folder(path: String) -> Result<settings::Settings, String> {
    settings::unblock(&path)
}

/// Close for real, after the window asked the person to confirm.
#[tauri::command]
fn quit_app(app: tauri::AppHandle) {
    app.exit(0);
}

#[tauri::command]
fn toggle_fullscreen(window: tauri::WebviewWindow) -> Result<bool, String> {
    let now = window.is_fullscreen().map_err(|e| e.to_string())?;
    window.set_fullscreen(!now).map_err(|e| e.to_string())?;
    Ok(!now)
}

// ---- the PC's own file system, for the left pane ----

fn listing_json(l: fs_list::Listing) -> Value {
    json!({ "path": l.path, "parent": l.parent, "entries": l.entries })
}

#[tauri::command]
async fn pc_list(path: String) -> Result<Value, String> {
    tauri::async_runtime::spawn_blocking(move || fs_list::list(&path).map(listing_json))
        .await
        .map_err(|e| e.to_string())?
}

#[tauri::command]
async fn pc_mkdir(parent: String, name: String) -> Result<(), String> {
    tauri::async_runtime::spawn_blocking(move || fs_ops::mkdir(&parent, &name))
        .await
        .map_err(|e| e.to_string())?
}

#[tauri::command]
async fn pc_rename(path: String, new_name: String) -> Result<(), String> {
    tauri::async_runtime::spawn_blocking(move || fs_ops::rename(&path, &new_name))
        .await
        .map_err(|e| e.to_string())?
}

#[tauri::command]
async fn pc_delete(paths: Vec<String>) -> Result<(), String> {
    tauri::async_runtime::spawn_blocking(move || fs_ops::delete(&paths))
        .await
        .map_err(|e| e.to_string())?
}

#[tauri::command]
async fn pc_search(root: String, query: String) -> Result<Value, String> {
    tauri::async_runtime::spawn_blocking(move || {
        fs_ops::search(&root, &query).map(|e| json!({ "path": root, "parent": null, "entries": e }))
    })
    .await
    .map_err(|e| e.to_string())?
}

fn load_or_create_key(dir: &Path) -> Result<String, Box<dyn Error>> {
    let p = dir.join("pairing.key");
    if let Ok(k) = fs::read_to_string(&p) {
        let k = k.trim().to_string();
        if k.len() == 64 {
            return Ok(k);
        }
    }
    let mut buf = [0u8; 32];
    rand::thread_rng().fill_bytes(&mut buf);
    let key = hex::encode(buf);
    fs::write(&p, &key)?;
    Ok(key)
}

async fn bind(preferred: u16) -> std::io::Result<TcpListener> {
    match TcpListener::bind(("0.0.0.0", preferred)).await {
        Ok(l) => Ok(l),
        Err(_) => TcpListener::bind(("0.0.0.0", 0)).await,
    }
}

/// Every IPv4 address of this PC the phone might reach, best guess first. `local_ip()` alone picks just
/// one, which on Windows is often a virtual adapter (VPN, Hyper-V, WSL) rather than the Wi-Fi the phone is on.
fn candidate_hosts() -> Vec<String> {
    let mut found: Vec<(u8, String)> = Vec::new();
    if let Ok(list) = local_ip_address::list_afinet_netifas() {
        for (name, ip) in list {
            if let std::net::IpAddr::V4(a) = ip {
                if a.is_loopback() || a.is_link_local() || a.is_unspecified() {
                    continue;
                }
                let n = name.to_lowercase();
                let virtual_adapter = ["vethernet", "virtualbox", "vmware", "vbox", "wsl", "hyper-v", "docker", "loopback", "bluetooth", "tailscale", "zerotier", "vpn"]
                    .iter()
                    .any(|w| n.contains(w));
                let rank = if virtual_adapter { 2 } else if a.is_private() { 0 } else { 1 };
                found.push((rank, a.to_string()));
            }
        }
    }
    found.sort_by_key(|(rank, _)| *rank);
    let mut out: Vec<String> = Vec::new();
    for (_, ip) in found {
        if !out.contains(&ip) {
            out.push(ip);
        }
    }
    if out.is_empty() {
        out.push(
            local_ip_address::local_ip()
                .map(|ip| ip.to_string())
                .unwrap_or_else(|_| "127.0.0.1".to_string()),
        );
    }
    out
}

/// Announce the PC on the local network so the phone can find it again if its address changes.
fn advertise(name: &str, host: &str, port: u16, fingerprint: &str) -> Result<ServiceDaemon, Box<dyn Error>> {
    let daemon = ServiceDaemon::new()?;
    let label: String = name.chars().filter(|c| c.is_ascii_alphanumeric() || *c == '-').collect();
    let label = if label.is_empty() { "pc".to_string() } else { label };
    let props = [("fp", &fingerprint[..16]), ("v", "1")];
    let info = ServiceInfo::new(
        "_transferpc._tcp.local.",
        &label,
        &format!("{label}.local."),
        host,
        port,
        &props[..],
    )?;
    daemon.register(info)?;
    Ok(daemon)
}

fn main() {
    tauri::Builder::default()
        .plugin(tauri_plugin_notification::init())
        .on_window_event(|window, event| {
            // Let the window ask "Close Transfer?" first, when the person wants that.
            if let tauri::WindowEvent::CloseRequested { api, .. } = event {
                if settings::get().confirm_close {
                    api.prevent_close();
                    let _ = window.emit("confirm-close", ());
                }
            }
        })
        .setup(|app| {
            let dir = app.path().app_data_dir()?;
            fs::create_dir_all(&dir)?;
            settings::init(&dir);

            let identity = tls::load_or_create(&dir)?;
            let acceptor = tls::acceptor(&identity)?;
            let key = load_or_create_key(&dir)?;
            let name = std::env::var("COMPUTERNAME")
                .or_else(|_| std::env::var("HOSTNAME"))
                .unwrap_or_else(|_| "My PC".to_string());

            let listener = tauri::async_runtime::block_on(bind(PREFERRED_PORT))?;
            let port = listener.local_addr()?.port();
            let upload_listener = tauri::async_runtime::block_on(bind(0))?;
            let upload_port = upload_listener.local_addr()?.port();
            let hosts = candidate_hosts();
            let host = hosts.join(", ");

            let payload = json!({
                "v": 1, "host": hosts[0], "hosts": hosts, "port": port,
                "key": key, "fp": identity.fingerprint, "name": name
            })
            .to_string();
            let qr_svg = QrCode::new(payload.as_bytes())?
                .render::<svg::Color>()
                .min_dimensions(260, 260)
                .build();

            let dest = dirs::download_dir()
                .or_else(dirs::home_dir)
                .unwrap_or_else(|| dir.clone())
                .join("Transfer");
            let dest_text = dest.to_string_lossy().into_owned();
            let shared = Arc::new(Shared::new(dest, dir.clone(), key));
            shared.upload_port.store(upload_port, std::sync::atomic::Ordering::Relaxed);

            tauri::async_runtime::spawn(upload::run(shared.clone(), upload_listener, acceptor.clone()));
            tauri::async_runtime::spawn(server::run(shared.clone(), listener, acceptor, name.clone()));

            let mdns = advertise(&name, &hosts.join(","), port, &identity.fingerprint)
                .map_err(|e| eprintln!("mDNS advertising failed: {e}"))
                .ok();

            app.manage(AppState {
                shared,
                pairing: PairingInfo { qr_svg, host, port, name, dest: dest_text },
                _mdns: mdns,
            });
            Ok(())
        })
        .invoke_handler(tauri::generate_handler![
            pairing_info,
            status,
            received,
            transfers,
            devices,
            approve_device,
            revoke_device,
            phone_call,
            pc_list,
            pc_mkdir,
            pc_rename,
            pc_delete,
            pc_search,
            get_settings,
            set_setting,
            block_folder,
            unblock_folder,
            quit_app,
            toggle_fullscreen
        ])
        .run(tauri::generate_context!())
        .expect("error while running the Transfer app");
}
