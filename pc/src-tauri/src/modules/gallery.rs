use crate::crypto::MediaHeader;
use crate::modules::{ModuleDescriptor, ModuleStatus, SyncModule};
use anyhow::{anyhow, bail, Result};
use base64::{engine::general_purpose::STANDARD as B64, Engine as _};
use directories::UserDirs;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::collections::{HashMap, VecDeque};
use std::fs::{self, File};
use std::io::{Read, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;
use tauri::{AppHandle, Emitter};
use tokio::sync::{mpsc, oneshot};
use tracing::{info, warn};
use uuid::Uuid;

pub const GALLERY_CHUNK_SIZE: usize = 256 * 1024;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct GalleryProgressEvent {
    pub transfer_id: String,
    pub direction: String, // "download" | "upload"
    pub name: String,
    pub received_bytes: u64,
    pub total_bytes: Option<u64>,
    pub percent: u8,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct GalleryDoneEvent {
    pub transfer_id: String,
    pub direction: String, // "download" | "upload"
    pub name: String,
    pub saved_path: Option<String>,
    pub size_bytes: u64,
    pub sha256_hex: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct GalleryErrorEvent {
    pub transfer_id: Option<String>,
    pub direction: Option<String>,
    pub name: Option<String>,
    pub message: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ChunkApplyResult {
    Applied { written: usize, received_bytes: u64 },
    Duplicate,
    OutOfOrder { expected: u64, got: u64 },
}

pub struct DownloadReassembler {
    pub transfer_id: String,
    pub file_name: String,
    pub part_path: PathBuf,
    file: Option<File>,
    hasher: Sha256,
    pub received_bytes: u64,
    pub total_bytes: Option<u64>,
    pub next_seq: u64,
}

impl DownloadReassembler {
    pub fn create(
        dest_dir: &Path,
        transfer_id: String,
        raw_name: &str,
        total_bytes: Option<u64>,
    ) -> Result<Self> {
        fs::create_dir_all(dest_dir)?;
        let safe_name = sanitize_filename(raw_name);
        let part_path = dest_dir.join(format!(".{}.part", transfer_id));
        let file = File::create(&part_path)?;
        Ok(Self {
            transfer_id,
            file_name: safe_name,
            part_path,
            file: Some(file),
            hasher: Sha256::new(),
            received_bytes: 0,
            total_bytes,
            next_seq: 0,
        })
    }

    pub fn apply_chunk(&mut self, seq: u64, data_b64: &str) -> Result<ChunkApplyResult> {
        if seq < self.next_seq {
            return Ok(ChunkApplyResult::Duplicate);
        }
        if seq > self.next_seq {
            return Ok(ChunkApplyResult::OutOfOrder {
                expected: self.next_seq,
                got: seq,
            });
        }
        let bytes = if data_b64.is_empty() {
            Vec::new()
        } else {
            B64.decode(data_b64)
                .map_err(|e| anyhow!("Chunk Base64 inválido: {}", e))?
        };
        if let Some(f) = self.file.as_mut() {
            if !bytes.is_empty() {
                f.write_all(&bytes)?;
                self.hasher.update(&bytes);
                self.received_bytes += bytes.len() as u64;
            }
        }
        self.next_seq += 1;
        Ok(ChunkApplyResult::Applied {
            written: bytes.len(),
            received_bytes: self.received_bytes,
        })
    }

    pub fn finalize_and_verify(
        mut self,
        dest_dir: &Path,
        expected_sha256_hex: &str,
    ) -> Result<(PathBuf, String, u64)> {
        if let Some(mut f) = self.file.take() {
            f.flush()?;
        }
        let actual_hex = hex::encode(self.hasher.finalize());
        if !actual_hex.eq_ignore_ascii_case(expected_sha256_hex) {
            let _ = fs::remove_file(&self.part_path);
            bail!(
                "Falha na verificação de integridade (SHA-256 divergente: esperado {}, obtido {}).",
                expected_sha256_hex,
                actual_hex
            );
        }
        let final_path = resolve_unique_path(dest_dir, &self.file_name);
        fs::rename(&self.part_path, &final_path)?;
        Ok((final_path, actual_hex, self.received_bytes))
    }

    pub fn abort(mut self) {
        self.file = None;
        let _ = fs::remove_file(&self.part_path);
    }
}

#[derive(Debug, Clone)]
pub struct GeneratedUploadChunk {
    pub seq: u64,
    pub data_b64: String,
    pub raw_len: usize,
    pub eof: bool,
}

/// Pure helper used by upload worker & unit tests to compute SHA-256 and read 256 KiB chunks.
pub fn compute_file_sha256_and_size(path: &Path) -> Result<(String, u64)> {
    let mut file = File::open(path)?;
    let mut hasher = Sha256::new();
    let mut buf = vec![0u8; GALLERY_CHUNK_SIZE];
    let mut total = 0u64;
    loop {
        let n = file.read(&mut buf)?;
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
        total += n as u64;
    }
    Ok((hex::encode(hasher.finalize()), total))
}

pub fn generate_upload_chunks(path: &Path) -> Result<(Vec<GeneratedUploadChunk>, String, u64)> {
    let (sha_hex, total_size) = compute_file_sha256_and_size(path)?;
    let mut file = File::open(path)?;
    let mut buf = vec![0u8; GALLERY_CHUNK_SIZE];
    let mut chunks = Vec::new();
    let mut seq = 0u64;
    let mut sent = 0u64;

    if total_size == 0 {
        chunks.push(GeneratedUploadChunk {
            seq: 0,
            data_b64: String::new(),
            raw_len: 0,
            eof: true,
        });
        return Ok((chunks, sha_hex, 0));
    }

    loop {
        let n = file.read(&mut buf)?;
        if n == 0 {
            break;
        }
        sent += n as u64;
        let eof = sent >= total_size;
        chunks.push(GeneratedUploadChunk {
            seq,
            data_b64: B64.encode(&buf[..n]),
            raw_len: n,
            eof,
        });
        seq += 1;
    }

    Ok((chunks, sha_hex, total_size))
}

/// Sanitizes a filename for Windows safety: strips path separators, blocks traversal,
/// replaces invalid Windows characters and avoids reserved device names.
pub fn sanitize_filename(raw: &str) -> String {
    let base = raw
        .rsplit(|c| c == '/' || c == '\\')
        .next()
        .unwrap_or(raw);

    let mut cleaned: String = base
        .chars()
        .map(|c| {
            if matches!(c, '<' | '>' | ':' | '"' | '/' | '\\' | '|' | '?' | '*')
                || (c as u32) < 0x20
            {
                '_'
            } else {
                c
            }
        })
        .collect();

    cleaned = cleaned.trim().trim_end_matches('.').trim().to_string();
    while cleaned.contains("..") {
        cleaned = cleaned.replace("..", "_");
    }

    if cleaned.is_empty() || cleaned == "." {
        return "arquivo".to_string();
    }

    let stem_upper = cleaned
        .split('.')
        .next()
        .unwrap_or("")
        .to_ascii_uppercase();
    let is_reserved = matches!(
        stem_upper.as_str(),
        "CON"
            | "PRN"
            | "AUX"
            | "NUL"
            | "COM1"
            | "COM2"
            | "COM3"
            | "COM4"
            | "COM5"
            | "COM6"
            | "COM7"
            | "COM8"
            | "COM9"
            | "LPT1"
            | "LPT2"
            | "LPT3"
            | "LPT4"
            | "LPT5"
            | "LPT6"
            | "LPT7"
            | "LPT8"
            | "LPT9"
    );
    if is_reserved {
        format!("_{}", cleaned)
    } else {
        cleaned
    }
}

pub fn resolve_unique_path(dir: &Path, filename: &str) -> PathBuf {
    let candidate = dir.join(filename);
    if !candidate.exists() {
        return candidate;
    }
    let path = Path::new(filename);
    let stem = path
        .file_stem()
        .and_then(|s| s.to_str())
        .unwrap_or(filename);
    let ext = path.extension().and_then(|s| s.to_str());

    for i in 1..10_000u32 {
        let next_name = match ext {
            Some(e) if !e.is_empty() => format!("{} ({}).{}", stem, i, e),
            _ => format!("{} ({})", stem, i),
        };
        let p = dir.join(next_name);
        if !p.exists() {
            return p;
        }
    }
    dir.join(format!("{}_{}", Uuid::new_v4(), filename))
}

pub fn guess_mime(path: &Path) -> String {
    match path
        .extension()
        .and_then(|s| s.to_str())
        .map(|s| s.to_ascii_lowercase())
        .as_deref()
    {
        Some("jpg") | Some("jpeg") => "image/jpeg",
        Some("png") => "image/png",
        Some("webp") => "image/webp",
        Some("gif") => "image/gif",
        Some("heic") | Some("heif") => "image/heic",
        Some("mp4") => "video/mp4",
        Some("mkv") => "video/x-matroska",
        Some("mov") => "video/quicktime",
        Some("webm") => "video/webm",
        Some("mp3") => "audio/mpeg",
        Some("wav") => "audio/wav",
        Some("pdf") => "application/pdf",
        Some("txt") => "text/plain",
        Some("zip") => "application/zip",
        _ => "application/octet-stream",
    }
    .to_string()
}

pub fn default_downloads_dir() -> PathBuf {
    let base = UserDirs::new()
        .and_then(|u| u.download_dir().map(|p| p.to_path_buf()))
        .unwrap_or_else(|| PathBuf::from("Downloads"));
    base.join("AI Sync")
}

struct QueuedDownload {
    transfer_id: String,
    media_id: String,
    name: String,
    total_bytes: Option<u64>,
}

struct QueuedUpload {
    transfer_id: String,
    path: PathBuf,
    name: String,
    mime: String,
    size_bytes: u64,
}

struct ActiveUpload {
    transfer_id: String,
    name: String,
    size_bytes: u64,
    cancel_flag: Arc<AtomicBool>,
    ready_tx: Option<oneshot::Sender<()>>,
}

struct GalleryState {
    known_items: HashMap<String, (String, u64)>,
    active_download: Option<DownloadReassembler>,
    download_queue: VecDeque<QueuedDownload>,
    active_upload: Option<ActiveUpload>,
    upload_queue: VecDeque<QueuedUpload>,
}

impl Default for GalleryState {
    fn default() -> Self {
        Self {
            known_items: HashMap::new(),
            active_download: None,
            download_queue: VecDeque::new(),
            active_upload: None,
            upload_queue: VecDeque::new(),
        }
    }
}

pub struct GalleryModule {
    dest_dir: PathBuf,
    app_handle: Mutex<Option<AppHandle>>,
    outbound_tx: Mutex<Option<mpsc::UnboundedSender<Value>>>,
    state: Mutex<GalleryState>,
}

impl GalleryModule {
    pub fn new() -> Self {
        let dest_dir = default_downloads_dir();
        let _ = fs::create_dir_all(&dest_dir);
        Self {
            dest_dir,
            app_handle: Mutex::new(None),
            outbound_tx: Mutex::new(None),
            state: Mutex::new(GalleryState::default()),
        }
    }

    pub fn set_app_handle(&self, handle: AppHandle) {
        if let Ok(mut g) = self.app_handle.lock() {
            *g = Some(handle);
        }
    }

    pub fn attach_sender(&self, tx: mpsc::UnboundedSender<Value>) {
        if let Ok(mut g) = self.outbound_tx.lock() {
            *g = Some(tx);
        }
    }

    pub fn detach_sender(&self) {
        if let Ok(mut g) = self.outbound_tx.lock() {
            *g = None;
        }
    }

    pub fn downloads_dir(&self) -> PathBuf {
        let _ = fs::create_dir_all(&self.dest_dir);
        self.dest_dir.clone()
    }

    fn send_to_phone(&self, msg: Value) -> Result<()> {
        let guard = self.outbound_tx.lock().unwrap();
        let tx = guard
            .as_ref()
            .ok_or_else(|| anyhow!("Nenhum celular conectado no momento."))?;
        tx.send(msg)
            .map_err(|_| anyhow!("Canal de controle encerrado."))
    }

    fn emit_ui<T: Serialize + Clone>(&self, event_name: &str, payload: T) {
        if let Ok(guard) = self.app_handle.lock() {
            if let Some(app) = guard.as_ref() {
                let _ = app.emit(event_name, payload);
            }
        }
    }

    pub fn request_list(&self, offset: u64, limit: u64, kind: &str) -> Result<()> {
        let k = match kind {
            "image" | "video" | "all" => kind,
            _ => "all",
        };
        self.send_to_phone(json!({
            "type": "module_cmd",
            "module": "gallery",
            "cmd": "list",
            "offset": offset,
            "limit": limit.clamp(1, 100),
            "kind": k
        }))
    }

    pub fn request_download(&self, media_id: &str) -> Result<String> {
        let transfer_id = Uuid::new_v4().to_string();
        let (name, total_bytes) = {
            let st = self.state.lock().unwrap();
            st.known_items
                .get(media_id)
                .map(|(n, s)| (n.clone(), Some(*s)))
                .unwrap_or_else(|| (format!("midia_{}", sanitize_filename(media_id)), None))
        };

        let queued = QueuedDownload {
            transfer_id: transfer_id.clone(),
            media_id: media_id.to_string(),
            name: name.clone(),
            total_bytes,
        };

        {
            let mut st = self.state.lock().unwrap();
            st.download_queue.push_back(queued);
        }

        self.emit_ui(
            "gallery-progress",
            GalleryProgressEvent {
                transfer_id: transfer_id.clone(),
                direction: "download".into(),
                name,
                received_bytes: 0,
                total_bytes,
                percent: 0,
            },
        );

        self.pump_download_queue();
        Ok(transfer_id)
    }

    fn pump_download_queue(&self) {
        let next = {
            let mut st = self.state.lock().unwrap();
            if st.active_download.is_some() {
                return;
            }
            st.download_queue.pop_front()
        };

        let Some(item) = next else {
            return;
        };

        match DownloadReassembler::create(
            &self.dest_dir,
            item.transfer_id.clone(),
            &item.name,
            item.total_bytes,
        ) {
            Ok(reassembler) => {
                {
                    let mut st = self.state.lock().unwrap();
                    st.active_download = Some(reassembler);
                }
                if let Err(e) = self.send_to_phone(json!({
                    "type": "module_cmd",
                    "module": "gallery",
                    "cmd": "download",
                    "id": item.media_id,
                    "transfer_id": item.transfer_id
                })) {
                    let mut st = self.state.lock().unwrap();
                    if let Some(active) = st.active_download.take() {
                        active.abort();
                    }
                    drop(st);
                    self.emit_ui(
                        "gallery-error",
                        GalleryErrorEvent {
                            transfer_id: Some(item.transfer_id),
                            direction: Some("download".into()),
                            name: Some(item.name),
                            message: e.to_string(),
                        },
                    );
                }
            }
            Err(e) => {
                self.emit_ui(
                    "gallery-error",
                    GalleryErrorEvent {
                        transfer_id: Some(item.transfer_id),
                        direction: Some("download".into()),
                        name: Some(item.name),
                        message: format!("Erro ao criar arquivo temporário: {}", e),
                    },
                );
                self.pump_download_queue();
            }
        }
    }

    pub fn enqueue_upload(self: &Arc<Self>, path_str: &str) -> Result<String> {
        let path = PathBuf::from(path_str);
        let meta = fs::metadata(&path)
            .map_err(|_| anyhow!("Arquivo não encontrado: {}", path_str))?;
        if !meta.is_file() {
            bail!("Selecione um arquivo válido (pastas não são suportadas).");
        }
        let raw_name = path
            .file_name()
            .and_then(|n| n.to_str())
            .unwrap_or("arquivo");
        let name = sanitize_filename(raw_name);
        let mime = guess_mime(&path);
        let size_bytes = meta.len();
        let transfer_id = Uuid::new_v4().to_string();

        // Check active session before enqueuing
        if self.outbound_tx.lock().unwrap().is_none() {
            bail!("Nenhum celular conectado no momento.");
        }

        {
            let mut st = self.state.lock().unwrap();
            st.upload_queue.push_back(QueuedUpload {
                transfer_id: transfer_id.clone(),
                path,
                name: name.clone(),
                mime,
                size_bytes,
            });
        }

        self.emit_ui(
            "gallery-progress",
            GalleryProgressEvent {
                transfer_id: transfer_id.clone(),
                direction: "upload".into(),
                name,
                received_bytes: 0,
                total_bytes: Some(size_bytes),
                percent: 0,
            },
        );

        self.pump_upload_queue();
        Ok(transfer_id)
    }

    fn pump_upload_queue(self: &Arc<Self>) {
        let next = {
            let mut st = self.state.lock().unwrap();
            if st.active_upload.is_some() {
                return;
            }
            st.upload_queue.pop_front()
        };

        let Some(job) = next else {
            return;
        };

        let (ready_tx, ready_rx) = oneshot::channel::<()>();
        let cancel_flag = Arc::new(AtomicBool::new(false));
        {
            let mut st = self.state.lock().unwrap();
            st.active_upload = Some(ActiveUpload {
                transfer_id: job.transfer_id.clone(),
                name: job.name.clone(),
                size_bytes: job.size_bytes,
                cancel_flag: cancel_flag.clone(),
                ready_tx: Some(ready_tx),
            });
        }

        let this = self.clone();
        tokio::spawn(async move {
            let tid = job.transfer_id.clone();
            let name = job.name.clone();
            let path = job.path.clone();

            // Compute SHA-256 on blocking thread pool so TCP loop stays responsive
            let sha_res = tokio::task::spawn_blocking(move || compute_file_sha256_and_size(&path)).await;
            let (sha256_hex, size_bytes) = match sha_res {
                Ok(Ok(v)) => v,
                Ok(Err(e)) => {
                    this.fail_active_upload(&tid, &name, format!("Erro ao ler arquivo local: {}", e));
                    return;
                }
                Err(e) => {
                    this.fail_active_upload(&tid, &name, format!("Erro interno ao processar arquivo: {}", e));
                    return;
                }
            };

            if cancel_flag.load(Ordering::Relaxed) {
                return;
            }

            // Send upload_start
            if let Err(e) = this.send_to_phone(json!({
                "type": "module_cmd",
                "module": "gallery",
                "cmd": "upload_start",
                "transfer_id": tid,
                "name": name,
                "mime": job.mime,
                "size_bytes": size_bytes,
                "sha256_hex": sha256_hex
            })) {
                this.fail_active_upload(&tid, &name, e.to_string());
                return;
            }

            // Wait for Android gallery_upload_ready (max 15s)
            match tokio::time::timeout(Duration::from_secs(15), ready_rx).await {
                Ok(Ok(())) => {}
                Ok(Err(_)) => {
                    // Cancelled or rejected by Android (error already emitted)
                    return;
                }
                Err(_) => {
                    let _ = this.send_to_phone(json!({
                        "type": "module_cmd",
                        "module": "gallery",
                        "cmd": "cancel",
                        "transfer_id": tid
                    }));
                    this.fail_active_upload(
                        &tid,
                        &name,
                        "Tempo esgotado aguardando confirmação do celular.".into(),
                    );
                    return;
                }
            }

            // Stream 256 KiB chunks cleanly in background without blocking control loop
            let stream_path = job.path.clone();
            let stream_res = tokio::task::spawn_blocking({
                let this = this.clone();
                let tid = tid.clone();
                let name = name.clone();
                let cancel_flag = cancel_flag.clone();
                move || -> Result<()> {
                    let mut file = File::open(&stream_path)?;
                    let mut buf = vec![0u8; GALLERY_CHUNK_SIZE];
                    let mut seq = 0u64;
                    let mut sent = 0u64;

                    if size_bytes == 0 {
                        this.send_to_phone(json!({
                            "type": "module_cmd",
                            "module": "gallery",
                            "cmd": "gallery_chunk",
                            "transfer_id": tid,
                            "seq": 0,
                            "data_b64": "",
                            "eof": true
                        }))?;
                    } else {
                        loop {
                            if cancel_flag.load(Ordering::Relaxed) {
                                return Ok(());
                            }
                            let n = file.read(&mut buf)?;
                            if n == 0 {
                                break;
                            }
                            sent += n as u64;
                            let eof = sent >= size_bytes;
                            this.send_to_phone(json!({
                                "type": "module_cmd",
                                "module": "gallery",
                                "cmd": "gallery_chunk",
                                "transfer_id": tid,
                                "seq": seq,
                                "data_b64": B64.encode(&buf[..n]),
                                "eof": eof
                            }))?;
                            seq += 1;

                            let pct = ((sent.saturating_mul(100)) / size_bytes.max(1)).min(100) as u8;
                            this.emit_ui(
                                "gallery-progress",
                                GalleryProgressEvent {
                                    transfer_id: tid.clone(),
                                    direction: "upload".into(),
                                    name: name.clone(),
                                    received_bytes: sent,
                                    total_bytes: Some(size_bytes),
                                    percent: pct,
                                },
                            );

                            // Small yield so pings/cancel commands interleave smoothly
                            std::thread::sleep(Duration::from_millis(2));
                        }
                    }

                    if !cancel_flag.load(Ordering::Relaxed) {
                        this.send_to_phone(json!({
                            "type": "module_cmd",
                            "module": "gallery",
                            "cmd": "gallery_done",
                            "transfer_id": tid
                        }))?;
                    }
                    Ok(())
                }
            })
            .await;

            if let Ok(Err(e)) = stream_res {
                if !cancel_flag.load(Ordering::Relaxed) {
                    this.fail_active_upload(&tid, &name, format!("Erro durante o envio: {}", e));
                }
            }
        });
    }

    fn fail_active_upload(self: &Arc<Self>, transfer_id: &str, name: &str, message: String) {
        let removed = {
            let mut st = self.state.lock().unwrap();
            if st
                .active_upload
                .as_ref()
                .map(|u| u.transfer_id == transfer_id)
                .unwrap_or(false)
            {
                st.active_upload.take();
                true
            } else {
                false
            }
        };
        if removed {
            self.emit_ui(
                "gallery-error",
                GalleryErrorEvent {
                    transfer_id: Some(transfer_id.to_string()),
                    direction: Some("upload".into()),
                    name: Some(name.to_string()),
                    message,
                },
            );
            self.pump_upload_queue();
        }
    }

    pub fn cancel_transfer(self: &Arc<Self>, transfer_id: &str) {
        let mut direction: Option<String> = None;
        let mut name: Option<String> = None;
        let mut should_notify_phone = false;

        {
            let mut st = self.state.lock().unwrap();
            if st
                .active_download
                .as_ref()
                .map(|d| d.transfer_id == transfer_id)
                .unwrap_or(false)
            {
                if let Some(d) = st.active_download.take() {
                    name = Some(d.file_name.clone());
                    d.abort();
                    direction = Some("download".into());
                    should_notify_phone = true;
                }
            } else if let Some(pos) = st
                .download_queue
                .iter()
                .position(|q| q.transfer_id == transfer_id)
            {
                if let Some(q) = st.download_queue.remove(pos) {
                    name = Some(q.name);
                    direction = Some("download".into());
                }
            } else if st
                .active_upload
                .as_ref()
                .map(|u| u.transfer_id == transfer_id)
                .unwrap_or(false)
            {
                if let Some(u) = st.active_upload.take() {
                    u.cancel_flag.store(true, Ordering::Relaxed);
                    name = Some(u.name);
                    direction = Some("upload".into());
                    should_notify_phone = true;
                }
            } else if let Some(pos) = st
                .upload_queue
                .iter()
                .position(|q| q.transfer_id == transfer_id)
            {
                if let Some(q) = st.upload_queue.remove(pos) {
                    name = Some(q.name);
                    direction = Some("upload".into());
                }
            }
        }

        if should_notify_phone {
            let _ = self.send_to_phone(json!({
                "type": "module_cmd",
                "module": "gallery",
                "cmd": "cancel",
                "transfer_id": transfer_id
            }));
        }

        if direction.is_some() {
            self.emit_ui(
                "gallery-error",
                GalleryErrorEvent {
                    transfer_id: Some(transfer_id.to_string()),
                    direction: direction.clone(),
                    name,
                    message: "Transferência cancelada.".into(),
                },
            );
            if direction.as_deref() == Some("download") {
                self.pump_download_queue();
            } else {
                self.pump_upload_queue();
            }
        }
    }

    pub fn handle_gallery_event(self: &Arc<Self>, event: &str, payload: &Value) {
        match event {
            "gallery_list" => {
                if let Some(items) = payload.get("items").and_then(|v| v.as_array()) {
                    let mut st = self.state.lock().unwrap();
                    for item in items {
                        if let (Some(id), Some(name)) = (
                            item.get("id").and_then(|v| v.as_str()),
                            item.get("name").and_then(|v| v.as_str()),
                        ) {
                            let sz = item
                                .get("size_bytes")
                                .and_then(|v| v.as_u64())
                                .unwrap_or(0);
                            st.known_items.insert(id.to_string(), (name.to_string(), sz));
                        }
                    }
                }
                self.emit_ui("gallery-list", payload.clone());
            }
            "gallery_chunk" => {
                let tid = payload
                    .get("transfer_id")
                    .and_then(|v| v.as_str())
                    .unwrap_or("");
                let seq = payload.get("seq").and_then(|v| v.as_u64()).unwrap_or(u64::MAX);
                let data_b64 = payload
                    .get("data_b64")
                    .and_then(|v| v.as_str())
                    .unwrap_or("");

                let mut progress_evt: Option<GalleryProgressEvent> = None;
                let mut err_evt: Option<GalleryErrorEvent> = None;

                {
                    let mut st = self.state.lock().unwrap();
                    let matches = st
                        .active_download
                        .as_ref()
                        .map(|d| d.transfer_id == tid)
                        .unwrap_or(false);
                    if matches {
                        let res = st
                            .active_download
                            .as_mut()
                            .unwrap()
                            .apply_chunk(seq, data_b64);
                        match res {
                            Ok(ChunkApplyResult::Applied { received_bytes, .. }) => {
                                let d = st.active_download.as_ref().unwrap();
                                let pct = match d.total_bytes {
                                    Some(t) if t > 0 => {
                                        ((received_bytes.saturating_mul(100)) / t).min(100) as u8
                                    }
                                    _ => 0,
                                };
                                progress_evt = Some(GalleryProgressEvent {
                                    transfer_id: d.transfer_id.clone(),
                                    direction: "download".into(),
                                    name: d.file_name.clone(),
                                    received_bytes,
                                    total_bytes: d.total_bytes,
                                    percent: pct,
                                });
                            }
                            Ok(ChunkApplyResult::Duplicate) => {}
                            Ok(ChunkApplyResult::OutOfOrder { expected, got }) => {
                                let d = st.active_download.take().unwrap();
                                let fname = d.file_name.clone();
                                d.abort();
                                err_evt = Some(GalleryErrorEvent {
                                    transfer_id: Some(tid.to_string()),
                                    direction: Some("download".into()),
                                    name: Some(fname),
                                    message: format!(
                                        "Chunk fora de ordem (esperado {}, recebido {}).",
                                        expected, got
                                    ),
                                });
                            }
                            Err(e) => {
                                let d = st.active_download.take().unwrap();
                                let fname = d.file_name.clone();
                                d.abort();
                                err_evt = Some(GalleryErrorEvent {
                                    transfer_id: Some(tid.to_string()),
                                    direction: Some("download".into()),
                                    name: Some(fname),
                                    message: e.to_string(),
                                });
                            }
                        }
                    }
                }

                if let Some(evt) = progress_evt {
                    self.emit_ui("gallery-progress", evt);
                }
                if let Some(evt) = err_evt {
                    let _ = self.send_to_phone(json!({
                        "type": "module_cmd",
                        "module": "gallery",
                        "cmd": "cancel",
                        "transfer_id": tid
                    }));
                    self.emit_ui("gallery-error", evt);
                    self.pump_download_queue();
                }
            }
            "gallery_done" => {
                let tid = payload
                    .get("transfer_id")
                    .and_then(|v| v.as_str())
                    .unwrap_or("");
                let sha_hex = payload
                    .get("sha256_hex")
                    .and_then(|v| v.as_str())
                    .unwrap_or("");

                let active = {
                    let mut st = self.state.lock().unwrap();
                    if st
                        .active_download
                        .as_ref()
                        .map(|d| d.transfer_id == tid)
                        .unwrap_or(false)
                    {
                        st.active_download.take()
                    } else {
                        None
                    }
                };

                if let Some(d) = active {
                    let fname = d.file_name.clone();
                    match d.finalize_and_verify(&self.dest_dir, sha_hex) {
                        Ok((final_path, actual_sha, size_bytes)) => {
                            info!("Gallery download saved to {:?}", final_path);
                            self.emit_ui(
                                "gallery-done",
                                GalleryDoneEvent {
                                    transfer_id: tid.to_string(),
                                    direction: "download".into(),
                                    name: final_path
                                        .file_name()
                                        .and_then(|s| s.to_str())
                                        .unwrap_or(&fname)
                                        .to_string(),
                                    saved_path: Some(final_path.to_string_lossy().into_owned()),
                                    size_bytes,
                                    sha256_hex: Some(actual_sha),
                                },
                            );
                        }
                        Err(e) => {
                            warn!("Gallery download verification failed: {}", e);
                            self.emit_ui(
                                "gallery-error",
                                GalleryErrorEvent {
                                    transfer_id: Some(tid.to_string()),
                                    direction: Some("download".into()),
                                    name: Some(fname),
                                    message: e.to_string(),
                                },
                            );
                        }
                    }
                    self.pump_download_queue();
                }
            }
            "gallery_upload_ready" => {
                let tid = payload
                    .get("transfer_id")
                    .and_then(|v| v.as_str())
                    .unwrap_or("");
                let mut st = self.state.lock().unwrap();
                if let Some(up) = st.active_upload.as_mut() {
                    if up.transfer_id == tid {
                        if let Some(tx) = up.ready_tx.take() {
                            let _ = tx.send(());
                        }
                    }
                }
            }
            "gallery_upload_done" => {
                let tid = payload
                    .get("transfer_id")
                    .and_then(|v| v.as_str())
                    .unwrap_or("");
                let saved_uri = payload
                    .get("saved_uri")
                    .and_then(|v| v.as_str())
                    .map(|s| s.to_string());
                let saved_name = payload
                    .get("name")
                    .and_then(|v| v.as_str())
                    .map(|s| s.to_string());

                let finished = {
                    let mut st = self.state.lock().unwrap();
                    if st
                        .active_upload
                        .as_ref()
                        .map(|u| u.transfer_id == tid)
                        .unwrap_or(false)
                    {
                        st.active_upload.take()
                    } else {
                        None
                    }
                };

                if let Some(u) = finished {
                    self.emit_ui(
                        "gallery-done",
                        GalleryDoneEvent {
                            transfer_id: tid.to_string(),
                            direction: "upload".into(),
                            name: saved_name.unwrap_or(u.name),
                            saved_path: saved_uri,
                            size_bytes: u.size_bytes,
                            sha256_hex: None,
                        },
                    );
                    self.pump_upload_queue();
                }
            }
            "gallery_error" => {
                let tid = payload
                    .get("transfer_id")
                    .and_then(|v| v.as_str())
                    .map(|s| s.to_string());
                let msg = payload
                    .get("message")
                    .and_then(|v| v.as_str())
                    .unwrap_or("Erro na operação de galeria.")
                    .to_string();

                let mut direction: Option<String> = None;
                let mut name: Option<String> = None;

                if let Some(ref id) = tid {
                    let mut st = self.state.lock().unwrap();
                    if st
                        .active_download
                        .as_ref()
                        .map(|d| d.transfer_id == *id)
                        .unwrap_or(false)
                    {
                        if let Some(d) = st.active_download.take() {
                            name = Some(d.file_name.clone());
                            d.abort();
                            direction = Some("download".into());
                        }
                    } else if st
                        .active_upload
                        .as_ref()
                        .map(|u| u.transfer_id == *id)
                        .unwrap_or(false)
                    {
                        if let Some(u) = st.active_upload.take() {
                            u.cancel_flag.store(true, Ordering::Relaxed);
                            name = Some(u.name);
                            direction = Some("upload".into());
                        }
                    }
                }

                self.emit_ui(
                    "gallery-error",
                    GalleryErrorEvent {
                        transfer_id: tid,
                        direction: direction.clone(),
                        name,
                        message: msg,
                    },
                );

                match direction.as_deref() {
                    Some("download") => self.pump_download_queue(),
                    Some("upload") => self.pump_upload_queue(),
                    _ => {}
                }
            }
            _ => {}
        }
    }
}

impl SyncModule for GalleryModule {
    fn descriptor(&self) -> ModuleDescriptor {
        ModuleDescriptor {
            id: "gallery".into(),
            name: "Galeria & Arquivos".into(),
            description: "Navegação de fotos/vídeos do celular e transferência bidirecional criptografada via TCP.".into(),
            status: ModuleStatus::Active,
            channel_id: None,
        }
    }

    fn handle_control(&self, _cmd: &str, _payload: &Value) -> Option<Value> {
        None
    }

    fn handle_media_packet(&self, _header: &MediaHeader, _payload: &[u8]) {}

    fn on_session_connected(&self) {}

    fn on_session_disconnected(&self) {
        self.detach_sender();
        let mut st = self.state.lock().unwrap();
        if let Some(d) = st.active_download.take() {
            d.abort();
        }
        st.download_queue.clear();
        if let Some(u) = st.active_upload.take() {
            u.cancel_flag.store(true, Ordering::Relaxed);
        }
        st.upload_queue.clear();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn temp_test_dir(tag: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!("aisync_gallery_test_{}_{}", tag, Uuid::new_v4()));
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[test]
    fn test_sanitize_filename_and_traversal() {
        assert_eq!(sanitize_filename("../../Windows/System32/cmd.exe"), "cmd.exe");
        assert_eq!(sanitize_filename(r"C:\Users\x\foto:01*?.jpg"), "foto_01__.jpg");
        assert_eq!(sanitize_filename("CON.txt"), "_CON.txt");
        assert_eq!(sanitize_filename("..."), "arquivo");
        assert_eq!(sanitize_filename("minha foto (1).png"), "minha foto (1).png");
    }

    #[test]
    fn test_chunk_reassembly_duplicate_and_out_of_order() {
        let dir = temp_test_dir("chunks");
        let mut reasm = DownloadReassembler::create(&dir, "tid-1".into(), "teste.bin", Some(10)).unwrap();

        let c0 = B64.encode(b"hello");
        let c1 = B64.encode(b"world");

        assert_eq!(
            reasm.apply_chunk(0, &c0).unwrap(),
            ChunkApplyResult::Applied {
                written: 5,
                received_bytes: 5
            }
        );
        // Duplicate seq=0 must be ignored without writing again
        assert_eq!(reasm.apply_chunk(0, &c0).unwrap(), ChunkApplyResult::Duplicate);
        assert_eq!(reasm.received_bytes, 5);

        // Next expected seq=1 succeeds
        assert_eq!(
            reasm.apply_chunk(1, &c1).unwrap(),
            ChunkApplyResult::Applied {
                written: 5,
                received_bytes: 10
            }
        );

        // Out-of-order seq=3 (expected 2) returns OutOfOrder
        assert_eq!(
            reasm.apply_chunk(3, &c1).unwrap(),
            ChunkApplyResult::OutOfOrder {
                expected: 2,
                got: 3
            }
        );

        reasm.abort();
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_hash_verification_ok_mismatch_and_collision() {
        let dir = temp_test_dir("hash");
        let payload = b"dados criptografados do AI Sync!";
        let expected_sha = hex::encode(Sha256::digest(payload));

        // 1. Valid hash saves final file
        let mut r1 = DownloadReassembler::create(&dir, "tid-ok".into(), "nota.txt", Some(payload.len() as u64)).unwrap();
        r1.apply_chunk(0, &B64.encode(payload)).unwrap();
        let (p1, sha1, sz1) = r1.finalize_and_verify(&dir, &expected_sha).unwrap();
        assert_eq!(sha1, expected_sha);
        assert_eq!(sz1, payload.len() as u64);
        assert_eq!(p1.file_name().unwrap().to_str().unwrap(), "nota.txt");
        assert_eq!(fs::read(&p1).unwrap(), payload);

        // 2. Collision creates "nota (1).txt"
        let mut r2 = DownloadReassembler::create(&dir, "tid-col".into(), "nota.txt", Some(payload.len() as u64)).unwrap();
        r2.apply_chunk(0, &B64.encode(payload)).unwrap();
        let (p2, _, _) = r2.finalize_and_verify(&dir, &expected_sha).unwrap();
        assert_eq!(p2.file_name().unwrap().to_str().unwrap(), "nota (1).txt");

        // 3. Mismatched hash deletes .part and fails
        let mut r3 = DownloadReassembler::create(&dir, "tid-bad".into(), "ruim.txt", Some(payload.len() as u64)).unwrap();
        let part_path = r3.part_path.clone();
        r3.apply_chunk(0, &B64.encode(payload)).unwrap();
        assert!(r3.finalize_and_verify(&dir, &"0".repeat(64)).is_err());
        assert!(!part_path.exists());

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_upload_chunk_generation() {
        let dir = temp_test_dir("upload");
        let src = dir.join("grande.bin");
        // 600 KiB -> 3 chunks: 256 KiB, 256 KiB, 88 KiB
        let data: Vec<u8> = (0..(600 * 1024)).map(|i| (i % 251) as u8).collect();
        fs::write(&src, &data).unwrap();

        let (chunks, sha_hex, total) = generate_upload_chunks(&src).unwrap();
        assert_eq!(total, data.len() as u64);
        assert_eq!(sha_hex, hex::encode(Sha256::digest(&data)));
        assert_eq!(chunks.len(), 3);
        assert_eq!(chunks[0].seq, 0);
        assert!(!chunks[0].eof);
        assert_eq!(chunks[0].raw_len, GALLERY_CHUNK_SIZE);
        assert_eq!(chunks[1].seq, 1);
        assert!(!chunks[1].eof);
        assert_eq!(chunks[1].raw_len, GALLERY_CHUNK_SIZE);
        assert_eq!(chunks[2].seq, 2);
        assert!(chunks[2].eof);
        assert_eq!(chunks[2].raw_len, 88 * 1024);

        let mut reconstructed = Vec::new();
        for c in chunks {
            reconstructed.extend_from_slice(&B64.decode(c.data_b64).unwrap());
        }
        assert_eq!(reconstructed, data);

        let _ = fs::remove_dir_all(&dir);
    }
}
