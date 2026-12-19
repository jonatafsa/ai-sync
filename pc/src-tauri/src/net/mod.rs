use crate::crypto::{
    compute_pair_mac, compute_transcript_t1, compute_transcript_t2, decode_b64_32, decode_b64_64,
    derive_pin_key, fingerprint_of, generate_ephemeral_x25519, random_32, verify_ed25519,
    verify_pair_mac, ControlCipher, IdentityKey, MediaCipher, PairingSession, SessionKeys,
    TrustStore,
};
use crate::modules::ModuleRegistry;
use anyhow::{anyhow, bail, Result};
use base64::{engine::general_purpose::STANDARD as B64, Engine as _};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::net::SocketAddr;
use std::sync::{Arc, Mutex};
use std::time::{Duration, SystemTime, UNIX_EPOCH};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream, UdpSocket};
use tokio::sync::mpsc;
use tracing::{error, info, warn};

pub const DEFAULT_TCP_PORT: u16 = 47890;
pub const DEFAULT_UDP_PORT: u16 = 47891;
pub const DISCOVERY_UDP_PORT: u16 = 47892;
const MAX_FRAME_LEN: usize = 16 * 1024 * 1024;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ConnectionInfo {
    pub connected: bool,
    pub device_id: Option<String>,
    pub device_name: Option<String>,
    pub peer_ip: Option<String>,
    pub session_id_hex: Option<String>,
    pub rtt_ms: f32,
    pub cipher_suite: String,
}

impl Default for ConnectionInfo {
    fn default() -> Self {
        Self {
            connected: false,
            device_id: None,
            device_name: None,
            peer_ip: None,
            session_id_hex: None,
            rtt_ms: 0.0,
            cipher_suite: "X25519 + Ed25519 + ChaCha20-Poly1305".to_string(),
        }
    }
}

pub struct ServerShared {
    pub identity: IdentityKey,
    pub pc_name: String,
    pub tcp_port: u16,
    pub udp_port: u16,
    pub trust_store: Mutex<TrustStore>,
    pub pairing: Mutex<Option<PairingSession>>,
    pub registry: Arc<ModuleRegistry>,
    pub active_media: Mutex<Option<MediaCipher>>,
    pub connection: Mutex<ConnectionInfo>,
    pub outbound_tx: Mutex<Option<mpsc::UnboundedSender<Value>>>,
}

impl ServerShared {
    pub fn send_control_to_phone(&self, msg: Value) -> bool {
        if let Ok(guard) = self.outbound_tx.lock() {
            if let Some(tx) = guard.as_ref() {
                return tx.send(msg).is_ok();
            }
        }
        false
    }

    pub fn disconnect_active(&self) {
        let _ = self.send_control_to_phone(json!({
            "type": "disconnect",
            "reason": "pc_requested"
        }));
        if let Ok(mut media) = self.active_media.lock() {
            *media = None;
        }
        if let Ok(mut tx) = self.outbound_tx.lock() {
            *tx = None;
        }
        if let Ok(mut conn) = self.connection.lock() {
            *conn = ConnectionInfo::default();
        }
        self.registry.on_session_disconnected();
    }
}

pub fn now_us() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_micros() as u64
}

pub fn get_local_ip() -> String {
    // Prefer real LAN IPv4 (192.168.x.x, 10.x.x.x, 172.16-31.x.x) and ignore Bluetooth/APIPA 169.254.x.x
    if let Ok(ifaces) = local_ip_address::list_afinet_netifas() {
        let mut fallback_v4: Option<std::net::Ipv4Addr> = None;
        for (name, ip) in ifaces {
            if let std::net::IpAddr::V4(v4) = ip {
                if v4.is_loopback() || v4.is_link_local() {
                    continue;
                }
                let lname = name.to_lowercase();
                if lname.contains("bluetooth") || lname.contains("vethernet") || lname.contains("wsl") {
                    if fallback_v4.is_none() {
                        fallback_v4 = Some(v4);
                    }
                    continue;
                }
                if v4.is_private() {
                    return v4.to_string();
                }
                if fallback_v4.is_none() {
                    fallback_v4 = Some(v4);
                }
            }
        }
        if let Some(v4) = fallback_v4 {
            return v4.to_string();
        }
    }
    local_ip_address::local_ip()
        .map(|ip| ip.to_string())
        .unwrap_or_else(|_| "127.0.0.1".to_string())
}

pub async fn start_network_services(shared: Arc<ServerShared>) {
    // 1. LAN Discovery UDP Responder
    let disc_shared = shared.clone();
    tokio::spawn(async move {
        if let Err(e) = run_discovery_server(disc_shared).await {
            error!("Discovery server error: {}", e);
        }
    });

    // 2. Encrypted Real-Time Media UDP Receiver
    let udp_shared = shared.clone();
    tokio::spawn(async move {
        if let Err(e) = run_media_udp_receiver(udp_shared).await {
            error!("UDP media receiver error: {}", e);
        }
    });

    // 3. Encrypted TCP Control & Pairing Server
    let tcp_shared = shared.clone();
    tokio::spawn(async move {
        if let Err(e) = run_control_tcp_server(tcp_shared).await {
            error!("TCP control server error: {}", e);
        }
    });
}

async fn run_discovery_server(shared: Arc<ServerShared>) -> Result<()> {
    let bind_addr = format!("0.0.0.0:{}", DISCOVERY_UDP_PORT);
    let sock = UdpSocket::bind(&bind_addr).await?;
    sock.set_broadcast(true)?;
    info!("LAN discovery listening on UDP {}", bind_addr);

    let mut buf = [0u8; 512];
    loop {
        let (n, peer) = sock.recv_from(&mut buf).await?;
        if &buf[..n] == b"AISYNC_DISCOVER_V1" {
            let reply = json!({
                "proto": "AISYNC-1",
                "pc_id": shared.identity.device_id(),
                "pc_name": shared.pc_name,
                "control_port": shared.tcp_port,
                "media_port": shared.udp_port,
                "pc_pub": shared.identity.public_b64(),
            });
            let bytes = serde_json::to_vec(&reply)?;
            let _ = sock.send_to(&bytes, peer).await;
        }
    }
}

async fn run_media_udp_receiver(shared: Arc<ServerShared>) -> Result<()> {
    let bind_addr = format!("0.0.0.0:{}", shared.udp_port);
    let sock = UdpSocket::bind(&bind_addr).await?;
    info!("Encrypted UDP media receiver listening on {}", bind_addr);

    let mut buf = vec![0u8; 4096];
    loop {
        let (n, _peer) = sock.recv_from(&mut buf).await?;
        if n < 42 {
            continue;
        }
        let decrypted = {
            let mut guard = shared.active_media.lock().unwrap();
            match guard.as_mut() {
                Some(cipher) => cipher.decrypt_packet(&buf[..n]).ok(),
                None => None,
            }
        };
        if let Some((header, payload)) = decrypted {
            shared.registry.dispatch_media(&header, &payload);
        }
    }
}

async fn run_control_tcp_server(shared: Arc<ServerShared>) -> Result<()> {
    let bind_addr = format!("0.0.0.0:{}", shared.tcp_port);
    let listener = TcpListener::bind(&bind_addr).await?;
    info!("Encrypted TCP control server listening on {}", bind_addr);

    loop {
        let (stream, peer) = listener.accept().await?;
        let _ = stream.set_nodelay(true);
        let conn_shared = shared.clone();
        tokio::spawn(async move {
            if let Err(e) = handle_tcp_client(conn_shared, stream, peer).await {
                warn!("TCP client {} disconnected with error: {}", peer, e);
            }
        });
    }
}

async fn read_frame<R: AsyncReadExt + Unpin>(stream: &mut R) -> Result<Vec<u8>> {
    let mut len_buf = [0u8; 4];
    stream.read_exact(&mut len_buf).await?;
    let len = u32::from_be_bytes(len_buf) as usize;
    if len == 0 || len > MAX_FRAME_LEN {
        bail!("Invalid TCP frame length: {}", len);
    }
    let mut data = vec![0u8; len];
    stream.read_exact(&mut data).await?;
    Ok(data)
}

async fn write_frame<W: AsyncWriteExt + Unpin>(stream: &mut W, payload: &[u8]) -> Result<()> {
    let len = u32::try_from(payload.len())
        .map_err(|_| anyhow!("Frame too large"))?
        .to_be_bytes();
    stream.write_all(&len).await?;
    stream.write_all(payload).await?;
    stream.flush().await?;
    Ok(())
}

#[derive(Deserialize)]
struct ClientHello {
    #[serde(rename = "type")]
    msg_type: String,
    proto: u32,
    mode: String,
    device_name: String,
    client_pub: String,
    client_eph: String,
    client_nonce: String,
}

#[derive(Deserialize)]
struct ClientAuth {
    #[serde(rename = "type")]
    msg_type: String,
    client_sig: String,
    client_pair_mac: Option<String>,
    #[serde(default)]
    modules: Vec<String>,
}

async fn send_plaintext_error(stream: &mut TcpStream, code: &str, msg: &str) {
    let err = json!({
        "type": "error",
        "code": code,
        "message": msg,
    });
    if let Ok(bytes) = serde_json::to_vec(&err) {
        let _ = write_frame(stream, &bytes).await;
    }
}

async fn handle_tcp_client(
    shared: Arc<ServerShared>,
    mut stream: TcpStream,
    peer: SocketAddr,
) -> Result<()> {
    // --- Step 1: Receive ClientHello ---
    let hello_raw = tokio::time::timeout(Duration::from_secs(10), read_frame(&mut stream)).await??;
    let hello: ClientHello = serde_json::from_slice(&hello_raw)?;
    if hello.msg_type != "client_hello" || hello.proto != 1 {
        send_plaintext_error(&mut stream, "bad_protocol", "Unsupported protocol version").await;
        bail!("Unsupported protocol");
    }

    let client_pub = decode_b64_32(&hello.client_pub)?;
    let client_eph = decode_b64_32(&hello.client_eph)?;
    let client_nonce = decode_b64_32(&hello.client_nonce)?;

    let server_pub = shared.identity.public_bytes();
    let (server_eph_secret, server_eph_pub) = generate_ephemeral_x25519();
    let server_nonce = random_32();

    // Determine authentication key based on mode (keep MutexGuard strictly scoped before any .await)
    let pairing_key: Option<[u8; 32]> = match hello.mode.as_str() {
        "pair" => {
            let maybe_token = {
                let guard = shared.pairing.lock().unwrap();
                guard
                    .as_ref()
                    .filter(|p| !p.is_expired())
                    .map(|p| p.token)
            };
            match maybe_token {
                Some(tok) => Some(tok),
                None => {
                    send_plaintext_error(
                        &mut stream,
                        "pairing_expired",
                        "Sessão de pareamento expirada. Gere um novo QR Code no PC.",
                    )
                    .await;
                    bail!("No active pairing session");
                }
            }
        }
        "pair_pin" => {
            let maybe_pin_key = {
                let guard = shared.pairing.lock().unwrap();
                guard
                    .as_ref()
                    .filter(|p| !p.is_expired())
                    .map(|p| derive_pin_key(&p.pin, &server_pub))
            };
            match maybe_pin_key {
                Some(k) => Some(k),
                None => {
                    send_plaintext_error(
                        &mut stream,
                        "pairing_expired",
                        "Sessão de pareamento expirada. Gere um novo PIN no PC.",
                    )
                    .await;
                    bail!("No active PIN pairing session");
                }
            }
        }
        "reconnect" => {
            let trusted = shared.trust_store.lock().unwrap().find_by_pub(&client_pub).is_some();
            if !trusted {
                send_plaintext_error(
                    &mut stream,
                    "untrusted",
                    "Dispositivo não autorizado. Pareie novamente via QR Code.",
                )
                .await;
                bail!("Untrusted device attempted reconnect");
            }
            None
        }
        _ => {
            send_plaintext_error(&mut stream, "bad_mode", "Invalid handshake mode").await;
            bail!("Invalid handshake mode");
        }
    };

    // --- Step 2: Send ServerHello ---
    let t1 = compute_transcript_t1(
        &client_pub,
        &client_eph,
        &client_nonce,
        &server_pub,
        &server_eph_pub,
        &server_nonce,
    );
    let server_sig = shared.identity.sign(&t1);
    let server_pair_mac = pairing_key.map(|k| B64.encode(compute_pair_mac(&k, b"SERVER", &t1)));

    let server_hello = json!({
        "type": "server_hello",
        "pc_name": shared.pc_name,
        "server_pub": B64.encode(server_pub),
        "server_eph": B64.encode(server_eph_pub),
        "server_nonce": B64.encode(server_nonce),
        "server_sig": B64.encode(server_sig),
        "server_pair_mac": server_pair_mac,
        "media_port": shared.udp_port,
        "modules": shared.registry.active_module_ids(),
    });
    write_frame(&mut stream, &serde_json::to_vec(&server_hello)?).await?;

    // --- Step 3: Receive and Verify ClientAuth ---
    let auth_raw = tokio::time::timeout(Duration::from_secs(10), read_frame(&mut stream)).await??;
    let auth: ClientAuth = serde_json::from_slice(&auth_raw)?;
    if auth.msg_type != "client_auth" {
        send_plaintext_error(&mut stream, "bad_auth", "Expected client_auth").await;
        bail!("Expected client_auth");
    }

    let client_sig = decode_b64_64(&auth.client_sig)?;
    let t2 = compute_transcript_t2(&t1);
    if verify_ed25519(&client_pub, &t2, &client_sig).is_err() {
        send_plaintext_error(&mut stream, "bad_signature", "Assinatura inválida").await;
        bail!("Client Ed25519 signature verification failed");
    }

    if let Some(pk) = pairing_key {
        let provided = auth
            .client_pair_mac
            .as_deref()
            .ok_or_else(|| anyhow!("Missing client_pair_mac"))
            .and_then(decode_b64_32)?;
        if !verify_pair_mac(&pk, b"CLIENT", &t1, &provided) {
            send_plaintext_error(&mut stream, "bad_pin", "QR Code ou PIN incorreto").await;
            bail!("Client pairing MAC verification failed");
        }
        // Consume one-time pairing session & persist trusted device
        {
            let mut p = shared.pairing.lock().unwrap();
            *p = None;
        }
    }

    let trusted_dev = shared
        .trust_store
        .lock()
        .unwrap()
        .upsert(&client_pub, &hello.device_name)?;

    // --- Step 4: Derive Forward-Secret Session Keys ---
    let keys = SessionKeys::derive(&server_eph_secret, &client_eph, &t1)?;
    let session_id_hex = format!("{:016x}", keys.session_id);
    let mut ctrl_cipher = ControlCipher::new(&keys.k_ctrl_s2c, &keys.k_ctrl_c2s);

    // Install active UDP media cipher
    {
        let mut media = shared.active_media.lock().unwrap();
        *media = Some(MediaCipher::new(keys.session_id, &keys.k_media_c2s));
    }

    // Replace any previous active session cleanly (telling old session to close if still open)
    let (out_tx, mut out_rx) = mpsc::unbounded_channel::<Value>();
    {
        let mut guard = shared.outbound_tx.lock().unwrap();
        if let Some(prev_tx) = guard.take() {
            let _ = prev_tx.send(json!({
                "type": "disconnect",
                "reason": "replaced_by_new_session"
            }));
        }
        *guard = Some(out_tx.clone());
    }
    shared.registry.gallery.attach_sender(out_tx.clone());

    {
        let mut conn = shared.connection.lock().unwrap();
        conn.connected = true;
        conn.device_id = Some(trusted_dev.device_id.clone());
        conn.device_name = Some(trusted_dev.name.clone());
        conn.peer_ip = Some(peer.ip().to_string());
        conn.session_id_hex = Some(session_id_hex.clone());
        conn.rtt_ms = 0.0;
    }

    shared.registry.on_session_connected();
    info!(
        "Authenticated E2EE session {} with '{}' ({}) from {} (modules: {:?})",
        session_id_hex,
        trusted_dev.name,
        fingerprint_of(&client_pub),
        peer,
        auth.modules
    );

    // Send first encrypted TCP control message: ready
    let ready_msg = json!({
        "type": "ready",
        "session_id": session_id_hex,
        "media_port": shared.udp_port,
        "modules": shared.registry.active_module_ids(),
        "muted": shared.registry.mic.is_muted(),
        "gain": shared.registry.mic.gain(),
    });
    let enc_ready = ctrl_cipher.encrypt(&serde_json::to_vec(&ready_msg)?)?;
    write_frame(&mut stream, &enc_ready).await?;

    // --- Step 5: Split TCP stream so read_frame is 100% cancel-safe (never interrupted by ping/tx) ---
    let (mut tcp_reader, mut tcp_writer) = stream.into_split();
    let (in_tx, mut in_rx) = mpsc::unbounded_channel::<Result<Vec<u8>>>();
    let reader_task = tokio::spawn(async move {
        loop {
            match read_frame(&mut tcp_reader).await {
                Ok(frame) => {
                    if in_tx.send(Ok(frame)).is_err() {
                        break;
                    }
                }
                Err(e) => {
                    let _ = in_tx.send(Err(e));
                    break;
                }
            }
        }
    });

    let mut ping_interval = tokio::time::interval(Duration::from_secs(1));
    let mut last_pong_at = tokio::time::Instant::now();

    let loop_res: Result<()> = loop {
        tokio::select! {
            maybe_frame = in_rx.recv() => {
                let enc_frame = match maybe_frame {
                    Some(Ok(f)) => f,
                    Some(Err(e)) => break Err(e),
                    None => break Ok(()),
                };
                let pt = ctrl_cipher.decrypt(&enc_frame)?;
                let msg: Value = serde_json::from_slice(&pt)?;
                let msg_type = msg.get("type").and_then(|v| v.as_str()).unwrap_or("");
                match msg_type {
                    "ping" => {
                        let t_us = msg.get("t_us").and_then(|v| v.as_u64()).unwrap_or(0);
                        let pong = json!({"type": "pong", "t_us": t_us});
                        let enc = ctrl_cipher.encrypt(&serde_json::to_vec(&pong)?)?;
                        write_frame(&mut tcp_writer, &enc).await?;
                    }
                    "pong" => {
                        last_pong_at = tokio::time::Instant::now();
                        if let Some(sent_us) = msg.get("t_us").and_then(|v| v.as_u64()) {
                            let rtt = now_us().saturating_sub(sent_us) as f32 / 1000.0;
                            if let Ok(mut conn) = shared.connection.lock() {
                                if conn.rtt_ms <= 0.01 {
                                    conn.rtt_ms = rtt;
                                } else {
                                    conn.rtt_ms = conn.rtt_ms * 0.7 + rtt * 0.3;
                                }
                            }
                        }
                    }
                    "module_cmd" => {
                        let module = msg.get("module").and_then(|v| v.as_str()).unwrap_or("");
                        let cmd = msg.get("cmd").and_then(|v| v.as_str()).unwrap_or("");
                        if let Some(reply) = shared.registry.dispatch_control(module, cmd, &msg) {
                            let enc = ctrl_cipher.encrypt(&serde_json::to_vec(&reply)?)?;
                            write_frame(&mut tcp_writer, &enc).await?;
                        }
                    }
                    "module_event" => {
                        let module = msg.get("module").and_then(|v| v.as_str()).unwrap_or("");
                        let event = msg.get("event").and_then(|v| v.as_str()).unwrap_or("");
                        shared.registry.dispatch_event(module, event, &msg);
                    }
                    "disconnect" => {
                        info!("Client requested clean disconnect");
                        break Ok(());
                    }
                    _ => {}
                }
            }
            Some(out_msg) = out_rx.recv() => {
                let is_disc = out_msg.get("type").and_then(|v| v.as_str()) == Some("disconnect");
                let enc = ctrl_cipher.encrypt(&serde_json::to_vec(&out_msg)?)?;
                write_frame(&mut tcp_writer, &enc).await?;
                if is_disc {
                    break Ok(());
                }
            }
            _ = ping_interval.tick() => {
                if last_pong_at.elapsed() > Duration::from_secs(4) {
                    warn!("Session {} timed out (no heartbeat for 4s)", session_id_hex);
                    break Ok(());
                }
                let ping = json!({"type": "ping", "t_us": now_us()});
                let enc = ctrl_cipher.encrypt(&serde_json::to_vec(&ping)?)?;
                write_frame(&mut tcp_writer, &enc).await?;
            }
        }
    };

    reader_task.abort();

    // Clean up only if this session is still the active one
    let is_still_current = shared
        .connection
        .lock()
        .unwrap()
        .session_id_hex
        .as_deref()
        == Some(session_id_hex.as_str());

    if is_still_current {
        {
            let mut media = shared.active_media.lock().unwrap();
            *media = None;
        }
        {
            let mut tx = shared.outbound_tx.lock().unwrap();
            *tx = None;
        }
        {
            let mut conn = shared.connection.lock().unwrap();
            *conn = ConnectionInfo::default();
        }
        shared.registry.on_session_disconnected();
    }

    loop_res
}
