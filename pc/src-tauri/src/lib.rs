pub mod audio;
pub mod crypto;
pub mod modules;
pub mod net;

use audio::{AudioDeviceInfo, AudioSinkStatus, WasapiAudioSink};
use crypto::{IdentityKey, PairingSession, TrustStore, TrustedDevice};
use directories::ProjectDirs;
use modules::gallery::GalleryModule;
use modules::mic::{MicModule, MicTelemetry};
use modules::{ModuleDescriptor, ModuleRegistry};
use net::{
    get_local_ip, start_network_services, ConnectionInfo, ServerShared, DEFAULT_TCP_PORT,
    DEFAULT_UDP_PORT,
};
use qrcode::render::svg;
use qrcode::QrCode;
use serde::{Deserialize, Serialize};
use serde_json::json;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use tauri::menu::{Menu, MenuItem};
use tauri::tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent};
use tauri::{AppHandle, Manager, State, WindowEvent};
use tracing::info;

pub struct AppState {
    pub shared: Arc<ServerShared>,
    pub audio_sink: Mutex<WasapiAudioSink>,
    pub minimize_to_tray_on_close: AtomicBool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DashboardSnapshot {
    pub pc_name: String,
    pub pc_fingerprint: String,
    pub local_ip: String,
    pub tcp_port: u16,
    pub udp_port: u16,
    pub connection: ConnectionInfo,
    pub mic: MicTelemetry,
    pub audio: AudioSinkStatus,
    pub devices: Vec<AudioDeviceInfo>,
    pub trusted_devices: Vec<TrustedDevice>,
    pub modules: Vec<ModuleDescriptor>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PairingPayloadView {
    pub qr_svg: String,
    pub pin: String,
    pub ip: String,
    pub tcp_port: u16,
    pub udp_port: u16,
    pub pc_name: String,
    pub expires_in_secs: u64,
}

fn data_dir() -> PathBuf {
    if let Some(proj) = ProjectDirs::from("com", "aisync", "AISync") {
        proj.data_local_dir().to_path_buf()
    } else {
        PathBuf::from(".ai_sync_data")
    }
}

#[tauri::command]
fn get_dashboard_state(state: State<'_, AppState>) -> DashboardSnapshot {
    let connection = state.shared.connection.lock().unwrap().clone();
    let mic = state.shared.registry.mic.telemetry();
    let audio = state.audio_sink.lock().unwrap().status();
    let devices = audio::list_output_devices().unwrap_or_default();
    let trusted_devices = state.shared.trust_store.lock().unwrap().list();
    let modules = state.shared.registry.descriptors();

    DashboardSnapshot {
        pc_name: state.shared.pc_name.clone(),
        pc_fingerprint: state.shared.identity.device_id(),
        local_ip: get_local_ip(),
        tcp_port: state.shared.tcp_port,
        udp_port: state.shared.udp_port,
        connection,
        mic,
        audio,
        devices,
        trusted_devices,
        modules,
    }
}

#[tauri::command]
fn get_live_telemetry(state: State<'_, AppState>) -> (ConnectionInfo, MicTelemetry) {
    let connection = state.shared.connection.lock().unwrap().clone();
    let mic = state.shared.registry.mic.telemetry();
    (connection, mic)
}

#[tauri::command]
fn start_pairing(state: State<'_, AppState>) -> Result<PairingPayloadView, String> {
    let session = PairingSession::new(300);
    let ip = get_local_ip();
    let qr_json = json!({
        "v": 1,
        "ip": ip,
        "tcp": state.shared.tcp_port,
        "udp": state.shared.udp_port,
        "pc_pub": state.shared.identity.public_b64(),
        "token": session.token_b64(),
        "name": state.shared.pc_name,
    })
    .to_string();

    let code = QrCode::new(qr_json.as_bytes()).map_err(|e| e.to_string())?;
    let qr_svg = code
        .render::<svg::Color>()
        .min_dimensions(240, 240)
        .dark_color(svg::Color("#0f172a"))
        .light_color(svg::Color("#ffffff"))
        .build();

    let view = PairingPayloadView {
        qr_svg,
        pin: session.pin.clone(),
        ip,
        tcp_port: state.shared.tcp_port,
        udp_port: state.shared.udp_port,
        pc_name: state.shared.pc_name.clone(),
        expires_in_secs: session.remaining_secs(),
    };

    {
        let mut guard = state.shared.pairing.lock().unwrap();
        *guard = Some(session);
    }

    Ok(view)
}

#[tauri::command]
fn cancel_pairing(state: State<'_, AppState>) {
    let mut guard = state.shared.pairing.lock().unwrap();
    *guard = None;
}

#[tauri::command]
fn set_muted(state: State<'_, AppState>, muted: bool) -> bool {
    state.shared.registry.mic.set_muted(muted);
    state.shared.send_control_to_phone(json!({
        "type": "module_cmd",
        "module": "mic",
        "cmd": "set_mute",
        "muted": muted
    }));
    muted
}

#[tauri::command]
fn set_gain(state: State<'_, AppState>, gain: f32) -> f32 {
    state.shared.registry.mic.set_gain(gain);
    state.shared.registry.mic.gain()
}

#[tauri::command]
fn set_latency_profile(state: State<'_, AppState>, latency_ms: u32) -> u32 {
    state.shared.registry.mic.set_latency_ms(latency_ms);
    latency_ms
}

#[tauri::command]
fn select_audio_device(
    state: State<'_, AppState>,
    device_name: String,
) -> Result<AudioSinkStatus, String> {
    let mut sink = state.audio_sink.lock().unwrap();
    sink.select_device(Some(&device_name))
        .map_err(|e| e.to_string())
}

#[tauri::command]
fn refresh_audio_devices(
    state: State<'_, AppState>,
) -> Result<(Vec<AudioDeviceInfo>, AudioSinkStatus), String> {
    let mut sink = state.audio_sink.lock().unwrap();
    let devices = sink.refresh_devices().map_err(|e| e.to_string())?;
    let status = sink.status();
    Ok((devices, status))
}

#[tauri::command]
fn revoke_device(state: State<'_, AppState>, device_id: String) -> Result<Vec<TrustedDevice>, String> {
    let is_active = state
        .shared
        .connection
        .lock()
        .unwrap()
        .device_id
        .as_deref()
        == Some(device_id.as_str());
    if is_active {
        state.shared.disconnect_active();
    }
    let mut store = state.shared.trust_store.lock().unwrap();
    store.remove(&device_id).map_err(|e| e.to_string())?;
    Ok(store.list())
}

#[tauri::command]
fn disconnect_device(state: State<'_, AppState>) {
    state.shared.disconnect_active();
}

#[tauri::command]
fn minimize_to_tray(app: AppHandle) {
    if let Some(win) = app.get_webview_window("main") {
        let _ = win.hide();
    }
}

#[tauri::command]
fn get_minimize_to_tray_on_close(state: State<'_, AppState>) -> bool {
    state.minimize_to_tray_on_close.load(Ordering::Relaxed)
}

#[tauri::command]
fn set_minimize_to_tray_on_close(state: State<'_, AppState>, enabled: bool) -> bool {
    state
        .minimize_to_tray_on_close
        .store(enabled, Ordering::Relaxed);
    enabled
}

#[tauri::command]
fn open_external_url(url: String) -> Result<(), String> {
    if !url.starts_with("https://") {
        return Err("Only https URLs are permitted".into());
    }
    #[cfg(target_os = "windows")]
    {
        std::process::Command::new("cmd")
            .args(["/C", "start", "", &url])
            .spawn()
            .map_err(|e| e.to_string())?;
    }
    Ok(())
}

#[tauri::command]
fn gallery_list(
    state: State<'_, AppState>,
    offset: u64,
    limit: u64,
    kind: String,
) -> Result<(), String> {
    state
        .shared
        .registry
        .gallery
        .request_list(offset, limit, &kind)
        .map_err(|e| e.to_string())
}

#[tauri::command]
fn gallery_download(state: State<'_, AppState>, id: String) -> Result<String, String> {
    state
        .shared
        .registry
        .gallery
        .request_download(&id)
        .map_err(|e| e.to_string())
}

#[tauri::command]
fn gallery_upload(state: State<'_, AppState>, path: String) -> Result<String, String> {
    state
        .shared
        .registry
        .gallery
        .enqueue_upload(&path)
        .map_err(|e| e.to_string())
}

#[tauri::command]
fn gallery_cancel(state: State<'_, AppState>, transfer_id: String) {
    state.shared.registry.gallery.cancel_transfer(&transfer_id);
}

#[tauri::command]
fn gallery_open_folder(state: State<'_, AppState>) -> Result<String, String> {
    let dir = state.shared.registry.gallery.downloads_dir();
    #[cfg(target_os = "windows")]
    {
        std::process::Command::new("explorer")
            .arg(&dir)
            .spawn()
            .map_err(|e| e.to_string())?;
    }
    Ok(dir.to_string_lossy().into_owned())
}

#[tauri::command]
async fn gallery_pick_files() -> Result<Vec<String>, String> {
    #[cfg(target_os = "windows")]
    {
        tokio::task::spawn_blocking(|| -> Result<Vec<String>, String> {
            use std::os::windows::process::CommandExt;
            const CREATE_NO_WINDOW: u32 = 0x08000000;
            let script = r#"
Add-Type -AssemblyName System.Windows.Forms
$dlg = New-Object System.Windows.Forms.OpenFileDialog
$dlg.Title = 'Selecionar arquivos para enviar ao celular'
$dlg.Multiselect = $true
$dlg.Filter = 'Todos os arquivos (*.*)|*.*|Imagens e Vídeos|*.jpg;*.jpeg;*.png;*.webp;*.gif;*.mp4;*.mov;*.mkv'
if ($dlg.ShowDialog() -eq [System.Windows.Forms.DialogResult]::OK) {
    $dlg.FileNames | ForEach-Object { Write-Output $_ }
}
"#;
            let out = std::process::Command::new("powershell")
                .args(["-NoProfile", "-STA", "-Command", script])
                .creation_flags(CREATE_NO_WINDOW)
                .output()
                .map_err(|e| format!("Falha ao abrir seletor de arquivos: {}", e))?;

            let stdout = String::from_utf8_lossy(&out.stdout);
            let paths: Vec<String> = stdout
                .lines()
                .map(|l| l.trim().to_string())
                .filter(|l| !l.is_empty())
                .collect();
            Ok(paths)
        })
        .await
        .map_err(|e| e.to_string())?
    }
    #[cfg(not(target_os = "windows"))]
    {
        Ok(Vec::new())
    }
}

fn setup_tray(app: &AppHandle) -> tauri::Result<()> {
    let show_i = MenuItem::with_id(app, "show", "Abrir AI Sync", true, None::<&str>)?;
    let mute_i = MenuItem::with_id(app, "toggle_mute", "Mutar / Desmutar Mic", true, None::<&str>)?;
    let quit_i = MenuItem::with_id(app, "quit", "Sair", true, None::<&str>)?;
    let menu = Menu::with_items(app, &[&show_i, &mute_i, &quit_i])?;

    let mut builder = TrayIconBuilder::new()
        .menu(&menu)
        .tooltip("AI Sync — Microfone Wi-Fi Seguro")
        .on_menu_event(|app, event| match event.id.as_ref() {
            "show" => {
                if let Some(win) = app.get_webview_window("main") {
                    let _ = win.show();
                    let _ = win.unminimize();
                    let _ = win.set_focus();
                }
            }
            "toggle_mute" => {
                let state = app.state::<AppState>();
                let next = !state.shared.registry.mic.is_muted();
                state.shared.registry.mic.set_muted(next);
                state.shared.send_control_to_phone(json!({
                    "type": "module_cmd",
                    "module": "mic",
                    "cmd": "set_mute",
                    "muted": next
                }));
            }
            "quit" => {
                let state = app.state::<AppState>();
                state.shared.disconnect_active();
                std::thread::sleep(std::time::Duration::from_millis(80));
                app.exit(0);
            }
            _ => {}
        })
        .on_tray_icon_event(|tray, event| {
            if let TrayIconEvent::Click {
                button: MouseButton::Left,
                button_state: MouseButtonState::Up,
                ..
            } = event
            {
                let app = tray.app_handle();
                if let Some(win) = app.get_webview_window("main") {
                    let _ = win.show();
                    let _ = win.unminimize();
                    let _ = win.set_focus();
                }
            }
        });

    if let Some(icon) = app.default_window_icon() {
        builder = builder.icon(icon.clone());
    }
    let _ = builder.build(app)?;
    Ok(())
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    let _ = tracing_subscriber::fmt()
        .with_env_filter(
            tracing_subscriber::EnvFilter::try_from_default_env()
                .unwrap_or_else(|_| "ai_sync_pc_lib=info".into()),
        )
        .try_init();

    let dir = data_dir();
    let identity = IdentityKey::load_or_create(&dir).expect("Failed to load/create Ed25519 identity");
    let trust_store = TrustStore::load(&dir).expect("Failed to load trusted devices store");
    let pc_name = hostname::get()
        .map(|s| s.to_string_lossy().into_owned())
        .unwrap_or_else(|_| "AI-Sync-PC".to_string());

    let (audio_sink, audio_feeder) = WasapiAudioSink::new(15);
    let mic_module = Arc::new(MicModule::new(audio_feeder, 15));
    let gallery_module = Arc::new(GalleryModule::new());
    let registry = Arc::new(ModuleRegistry::new(mic_module, gallery_module));

    let shared = Arc::new(ServerShared {
        identity,
        pc_name,
        tcp_port: DEFAULT_TCP_PORT,
        udp_port: DEFAULT_UDP_PORT,
        trust_store: Mutex::new(trust_store),
        pairing: Mutex::new(None),
        registry,
        active_media: Mutex::new(None),
        connection: Mutex::new(ConnectionInfo::default()),
        outbound_tx: Mutex::new(None),
    });

    let net_shared = shared.clone();

    tauri::Builder::default()
        .manage(AppState {
            shared,
            audio_sink: Mutex::new(audio_sink),
            minimize_to_tray_on_close: AtomicBool::new(true),
        })
        .setup(move |app| {
            let _ = setup_tray(app.handle());
            net_shared
                .registry
                .gallery
                .set_app_handle(app.handle().clone());
            tauri::async_runtime::spawn(async move {
                info!("Starting AI Sync encrypted network services...");
                start_network_services(net_shared).await;
            });
            Ok(())
        })
        .on_window_event(|window, event| {
            if let WindowEvent::CloseRequested { api, .. } = event {
                let state = window.state::<AppState>();
                if state.minimize_to_tray_on_close.load(Ordering::Relaxed) {
                    let _ = window.hide();
                    api.prevent_close();
                } else {
                    state.shared.disconnect_active();
                    std::thread::sleep(std::time::Duration::from_millis(60));
                }
            }
        })
        .invoke_handler(tauri::generate_handler![
            get_dashboard_state,
            get_live_telemetry,
            start_pairing,
            cancel_pairing,
            set_muted,
            set_gain,
            set_latency_profile,
            select_audio_device,
            refresh_audio_devices,
            revoke_device,
            disconnect_device,
            minimize_to_tray,
            get_minimize_to_tray_on_close,
            set_minimize_to_tray_on_close,
            open_external_url,
            gallery_list,
            gallery_download,
            gallery_upload,
            gallery_cancel,
            gallery_open_folder,
            gallery_pick_files,
        ])
        .run(tauri::generate_context!())
        .expect("error while running AI Sync PC application");
}
