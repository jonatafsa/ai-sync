import React, { useEffect, useState, useCallback, useMemo } from "react";
import { invoke } from "@tauri-apps/api/core";
import {
  Mic,
  MicOff,
  QrCode,
  Volume2,
  RefreshCw,
  Trash2,
  Camera,
  Image,
  AlertTriangle,
  CheckCircle2,
  ExternalLink,
  Smartphone,
  SlidersHorizontal,
  PhoneOff,
  MoreHorizontal,
  X,
  AudioWaveform,
  Minimize2,
} from "lucide-react";
import type {
  ConnectionInfo,
  DashboardSnapshot,
  MicTelemetry,
  PairingPayloadView,
} from "./types";
import GalleryTab from "./components/GalleryTab";

const LATENCY_PROFILES = [
  { ms: 10, label: "Ultra-Baixa", desc: "10 ms • Wi-Fi 5GHz" },
  { ms: 20, label: "Equilibrada", desc: "20 ms • Recomendada" },
  { ms: 40, label: "Estável", desc: "40 ms • Wi-Fi fraco" },
];

const WAVE_BARS = 52;

type NavSection = "mic" | "gallery" | "devices" | "settings";

function getInitials(name: string | null): string {
  if (!name) return "";
  const parts = name.trim().split(/\s+/).filter(Boolean);
  if (parts.length >= 2) {
    return (parts[0][0] + parts[1][0]).toUpperCase();
  }
  return name.slice(0, 2).toUpperCase();
}

function formatTimer(secs: number): string {
  const h = Math.floor(secs / 3600);
  const m = Math.floor((secs % 3600) / 60);
  const s = secs % 60;
  return [h, m, s].map((v) => v.toString().padStart(2, "0")).join(":");
}

export default function App() {
  const [snapshot, setSnapshot] = useState<DashboardSnapshot | null>(null);
  const [section, setSection] = useState<NavSection>("mic");
  const [pairing, setPairing] = useState<PairingPayloadView | null>(null);
  const [pairingLeft, setPairingLeft] = useState<number>(0);
  const [errorMsg, setErrorMsg] = useState<string | null>(null);
  const [refreshingDevices, setRefreshingDevices] = useState(false);
  const [sessionSecs, setSessionSecs] = useState<number>(0);
  const [waveTick, setWaveTick] = useState<number>(0);
  const [minimizeOnClose, setMinimizeOnClose] = useState<boolean>(true);

  const loadSnapshot = useCallback(async () => {
    try {
      const data = await invoke<DashboardSnapshot>("get_dashboard_state");
      setSnapshot(data);
    } catch (err) {
      setErrorMsg(String(err));
    }
  }, []);

  useEffect(() => {
    loadSnapshot();
    invoke<boolean>("get_minimize_to_tray_on_close")
      .then(setMinimizeOnClose)
      .catch(() => {});
    const fastTimer = setInterval(async () => {
      try {
        const [conn, mic] = await invoke<[ConnectionInfo, MicTelemetry]>(
          "get_live_telemetry"
        );
        setWaveTick((t) => (t + 1) % 10000);
        setSnapshot((prev) => {
          if (!prev) return prev;
          if (!prev.connection.connected && conn.connected) {
            setPairing(null);
            loadSnapshot();
          }
          return { ...prev, connection: conn, mic };
        });
      } catch {
        // ignore transient poll error
      }
    }, 65);

    const slowTimer = setInterval(loadSnapshot, 4000);
    return () => {
      clearInterval(fastTimer);
      clearInterval(slowTimer);
    };
  }, [loadSnapshot]);

  // Live call duration timer
  const isConnected = snapshot?.connection.connected ?? false;
  useEffect(() => {
    if (!isConnected) {
      setSessionSecs(0);
      return;
    }
    const t = setInterval(() => setSessionSecs((s) => s + 1), 1000);
    return () => clearInterval(t);
  }, [isConnected]);

  // Countdown timer for active QR pairing modal
  useEffect(() => {
    if (!pairing) return;
    setPairingLeft(pairing.expires_in_secs);
    const t = setInterval(() => {
      setPairingLeft((prev) => {
        if (prev <= 1) {
          clearInterval(t);
          return 0;
        }
        return prev - 1;
      });
    }, 1000);
    return () => clearInterval(t);
  }, [pairing]);

  const handleOpenPairing = async () => {
    try {
      setErrorMsg(null);
      const data = await invoke<PairingPayloadView>("start_pairing");
      setPairing(data);
    } catch (err) {
      setErrorMsg(String(err));
    }
  };

  const handleClosePairing = async () => {
    setPairing(null);
    await invoke("cancel_pairing").catch(() => {});
  };

  const handleToggleMute = async () => {
    if (!snapshot) return;
    const next = !snapshot.mic.muted;
    await invoke("set_muted", { muted: next });
    setSnapshot((prev) =>
      prev ? { ...prev, mic: { ...prev.mic, muted: next } } : prev
    );
  };

  const handleGainChange = async (value: number) => {
    await invoke("set_gain", { gain: value });
    setSnapshot((prev) =>
      prev ? { ...prev, mic: { ...prev.mic, gain: value } } : prev
    );
  };

  const handleLatencyChange = async (ms: number) => {
    await invoke("set_latency_profile", { latencyMs: ms });
    setSnapshot((prev) =>
      prev ? { ...prev, mic: { ...prev.mic, target_latency_ms: ms } } : prev
    );
  };

  const handleDeviceSelect = async (deviceName: string) => {
    try {
      setErrorMsg(null);
      const audio = await invoke<DashboardSnapshot["audio"]>(
        "select_audio_device",
        { deviceName }
      );
      setSnapshot((prev) => (prev ? { ...prev, audio } : prev));
    } catch (err) {
      setErrorMsg(`Erro ao selecionar dispositivo: ${err}`);
    }
  };

  const handleRefreshDevices = async () => {
    setRefreshingDevices(true);
    try {
      const [devices, audio] = await invoke<
        [DashboardSnapshot["devices"], DashboardSnapshot["audio"]]
      >("refresh_audio_devices");
      setSnapshot((prev) => (prev ? { ...prev, devices, audio } : prev));
    } catch (err) {
      setErrorMsg(String(err));
    } finally {
      setRefreshingDevices(false);
    }
  };

  const handleRevoke = async (deviceId: string) => {
    const trusted = await invoke<DashboardSnapshot["trusted_devices"]>(
      "revoke_device",
      { deviceId }
    );
    setSnapshot((prev) =>
      prev ? { ...prev, trusted_devices: trusted } : prev
    );
  };

  const handleDisconnect = async () => {
    await invoke("disconnect_device");
    await loadSnapshot();
  };

  // Symmetrical animated waveform bar heights reacting to mic VU
  const vuLevel = snapshot?.mic.vu_level ?? 0;
  const isMuted = snapshot?.mic.muted ?? false;
  const waveHeights = useMemo(() => {
    const mid = (WAVE_BARS - 1) / 2;
    return Array.from({ length: WAVE_BARS }, (_, i) => {
      const dist = Math.abs(i - mid) / mid; // 0 center .. 1 edges
      const envelope = Math.pow(1 - dist * 0.88, 1.5);
      if (!isConnected || isMuted) {
        return Math.round(6 + envelope * 6);
      }
      const waveA = Math.sin(waveTick * 0.45 + i * 0.55) * 0.5 + 0.5;
      const waveB = Math.cos(waveTick * 0.28 - i * 0.9) * 0.5 + 0.5;
      const energy = Math.max(0.08, Math.min(1, vuLevel * 1.35 + 0.06));
      const h = 8 + envelope * energy * (30 + waveA * 44 + waveB * 26);
      return Math.min(104, Math.max(6, Math.round(h)));
    });
  }, [waveTick, vuLevel, isConnected, isMuted]);

  if (!snapshot) {
    return (
      <div className="desktop-layout" style={{ alignItems: "center", justifyContent: "center" }}>
        <p style={{ color: "var(--text-muted)" }}>Carregando AI Sync...</p>
      </div>
    );
  }

  const { connection, mic, audio } = snapshot;

  const sectionTitle =
    section === "mic"
      ? "Chamada de voz"
      : section === "gallery"
      ? "Galeria & Arquivos"
      : section === "devices"
      ? "Dispositivos & Pareamento"
      : "Ajustes de Áudio";

  return (
    <div className="desktop-layout">
      {/* Slim Left Sidebar */}
      <aside className="sidebar">
        <div className="sidebar-logo" title="AI Sync">
          <AudioWaveform size={22} />
        </div>

        <nav className="sidebar-nav">
          <button
            className={`side-btn ${section === "mic" ? "active" : ""}`}
            onClick={() => setSection("mic")}
            title="Microfone ao vivo"
          >
            <Mic size={20} />
          </button>
          <button
            className={`side-btn ${section === "gallery" ? "active" : ""}`}
            onClick={() => setSection("gallery")}
            title="Galeria & Arquivos"
          >
            <Image size={20} />
          </button>
          <button
            className={`side-btn ${section === "devices" ? "active" : ""}`}
            onClick={() => setSection("devices")}
            title="Dispositivos & Pareamento"
          >
            <Smartphone size={20} />
          </button>
          <button
            className={`side-btn ${section === "settings" ? "active" : ""}`}
            onClick={() => setSection("settings")}
            title="Ajustes de Áudio & VB-Cable"
          >
            <SlidersHorizontal size={20} />
          </button>
        </nav>

        <button
          className="side-btn"
          onClick={handleOpenPairing}
          title="Parear novo celular (QR Code)"
        >
          <QrCode size={19} />
        </button>
      </aside>

      {/* Main Content Area */}
      <main className="main-area">
        <header className="header-bar">
          <div className="header-left">
            <span className="header-title">{sectionTitle}</span>
            <span className="stat-label mono">
              {snapshot.local_ip}:{snapshot.tcp_port}
            </span>
          </div>

          <div className="header-right">
            <span className={`live-pill ${connection.connected ? "online" : ""}`}>
              <span className="live-dot" />
              {connection.connected ? "Ao vivo" : "Offline"}
            </span>
            <span className="session-timer">{formatTimer(sessionSecs)}</span>
            <button
              className="btn btn-secondary"
              style={{ padding: "6px 10px" }}
              onClick={() => invoke("minimize_to_tray")}
              title="Minimizar para a bandeja do sistema (Tray)"
            >
              <Minimize2 size={14} />
              Bandeja
            </button>
          </div>
        </header>

        {errorMsg && (
          <div className="banner banner-warn">
            <AlertTriangle size={16} style={{ flexShrink: 0, marginTop: 1 }} />
            <span style={{ flex: 1 }}>{errorMsg}</span>
            <button
              className="btn btn-secondary"
              style={{ padding: "4px 8px" }}
              onClick={() => setErrorMsg(null)}
            >
              <X size={14} />
            </button>
          </div>
        )}

        {/* SECTION 1: Voice Call / Live Mic Stage (matches Image 1!) */}
        {section === "mic" && (
          <section className="voice-stage">
            <div className="avatar-wrap">
              <div
                className="avatar-halo"
                style={{
                  opacity: connection.connected && !mic.muted ? 0.45 + mic.vu_level * 0.55 : 0,
                  transform: `scale(${1 + mic.vu_level * 0.32})`,
                }}
              />
              <div className={`avatar-circle ${connection.connected ? "" : "offline"}`}>
                {connection.connected ? (
                  getInitials(connection.device_name)
                ) : (
                  <Smartphone size={36} />
                )}
              </div>
            </div>

            <div className="stage-identity">
              <h2>
                {connection.connected
                  ? connection.device_name
                  : "Aguardando celular Android"}
              </h2>
              <p>
                {connection.connected
                  ? `Criptografia E2EE • Ping ${connection.rtt_ms.toFixed(1)} ms • Jitter ${mic.jitter_ms.toFixed(1)} ms • 48 kHz`
                  : "Abra o AI Sync no celular ou clique no botão azul para parear via QR Code"}
              </p>
            </div>

            {/* Real-Time Symmetrical Waveform Visualizer */}
            <div className="waveform-box" aria-label="Visualizador de áudio">
              {waveHeights.map((h, i) => {
                const isEdge = i < 11 || i > WAVE_BARS - 12;
                return (
                  <div
                    key={i}
                    className={`wave-bar ${isEdge ? "edge" : ""} ${
                      !connection.connected || mic.muted ? "muted" : ""
                    }`}
                    style={{ height: `${h}px` }}
                  />
                );
              })}
            </div>

            {/* Circular Action Dock */}
            <div className="action-dock">
              <button
                className={`dock-btn ${mic.muted ? "mic-muted" : "mic-live"}`}
                onClick={handleToggleMute}
                title={mic.muted ? "Desmutar microfone" : "Mutar microfone"}
              >
                {mic.muted ? <MicOff size={24} /> : <Mic size={24} />}
              </button>

              <button
                className="dock-btn"
                disabled
                title="Câmera / Webcam (Em desenvolvimento futuro)"
              >
                <Camera size={21} />
              </button>

              <button
                className="dock-btn"
                onClick={() => setSection("gallery")}
                title="Abrir Galeria & Arquivos"
              >
                <Image size={21} />
              </button>

              {connection.connected ? (
                <button
                  className="dock-btn hangup"
                  onClick={handleDisconnect}
                  title="Desconectar celular"
                >
                  <PhoneOff size={22} />
                </button>
              ) : (
                <button
                  className="dock-btn pair-cta"
                  onClick={handleOpenPairing}
                  title="Parear celular (QR Code / PIN)"
                >
                  <QrCode size={22} />
                </button>
              )}

              <button
                className="dock-btn"
                onClick={() => setSection("settings")}
                title="Ajustes de Áudio, Ganho e Cabo Virtual"
              >
                <MoreHorizontal size={22} />
              </button>
            </div>

            {/* Bottom Microfone Status Check Pill */}
            <button
              className="mic-status-pill"
              onClick={() => setSection("settings")}
            >
              {audio.is_virtual_cable ? (
                <CheckCircle2 size={16} color="#22c55e" />
              ) : (
                <AlertTriangle size={16} color="#f59e0b" />
              )}
              <span>
                Microfone: <strong>AI Sync</strong> (
                {audio.active_device ?? "Nenhum dispositivo"} •{" "}
                {Math.round(audio.device_sample_rate / 1000)} kHz)
              </span>
            </button>
          </section>
        )}

        {/* SECTION 2: Galeria & Arquivos */}
        {section === "gallery" && (
          <GalleryTab
            connected={connection.connected}
            deviceName={connection.device_name}
          />
        )}

        {/* SECTION 3: Dispositivos Pareados */}
        {section === "devices" && (
          <div className="grid-two">
            <section className="card">
              <div className="card-header">
                <div className="card-title">
                  <Smartphone size={17} color="#38bdf8" />
                  Celulares Pareados (Ed25519)
                </div>
                <button className="btn btn-primary" onClick={handleOpenPairing}>
                  <QrCode size={15} />
                  Parear Novo
                </button>
              </div>

              {snapshot.trusted_devices.length === 0 ? (
                <p style={{ fontSize: 13, color: "var(--text-muted)" }}>
                  Nenhum celular pareado ainda. Clique em <strong>Parear Novo</strong> e
                  escaneie o QR Code pelo app Android.
                </p>
              ) : (
                <div className="device-list">
                  {snapshot.trusted_devices.map((dev) => {
                    const isOnline =
                      connection.connected &&
                      connection.device_id === dev.device_id;
                    return (
                      <div className="device-row" key={dev.device_id}>
                        <div className="device-meta">
                          <strong>
                            {dev.name}{" "}
                            {isOnline && (
                              <span style={{ color: "#4ade80", fontSize: 11 }}>
                                • Online
                              </span>
                            )}
                          </strong>
                          <span>ID: {dev.device_id}</span>
                        </div>
                        <button
                          className="btn btn-danger"
                          style={{ padding: "6px 10px" }}
                          onClick={() => handleRevoke(dev.device_id)}
                          title="Revogar acesso deste dispositivo"
                        >
                          <Trash2 size={14} />
                        </button>
                      </div>
                    );
                  })}
                </div>
              )}
            </section>

            <section className="card">
              <div className="card-title">Segurança da Sessão</div>
              <div className="stat-box">
                <span className="stat-label">Identidade do PC</span>
                <span className="stat-value mono">{snapshot.pc_fingerprint}</span>
              </div>
              <div className="stat-box">
                <span className="stat-label">Cifra E2EE</span>
                <span className="stat-value" style={{ fontSize: 13 }}>
                  {connection.cipher_suite}
                </span>
              </div>
              <div className="stat-box">
                <span className="stat-label">Endereço LAN</span>
                <span className="stat-value mono">
                  {snapshot.local_ip} (TCP {snapshot.tcp_port} / UDP {snapshot.udp_port})
                </span>
              </div>
            </section>
          </div>
        )}

        {/* SECTION 4: Ajustes de Áudio, VB-Cable & Telemetria */}
        {section === "settings" && (
          <div className="grid-two">
            <section className="card">
              <div className="card-header">
                <div className="card-title">
                  <Volume2 size={17} color="#38bdf8" />
                  Saída de Áudio (Microfone Virtual)
                </div>
                <button
                  className="btn btn-secondary"
                  style={{ padding: "6px 10px" }}
                  onClick={handleRefreshDevices}
                  disabled={refreshingDevices}
                >
                  <RefreshCw size={14} />
                </button>
              </div>

              <select
                className="select-input"
                value={audio.active_device ?? ""}
                onChange={(e) => handleDeviceSelect(e.target.value)}
              >
                {snapshot.devices.map((dev) => (
                  <option key={dev.name} value={dev.name}>
                    {dev.is_virtual_cable ? "★ [Virtual] " : ""}
                    {dev.name} ({dev.sample_rate} Hz)
                  </option>
                ))}
              </select>

              {audio.vb_cable_installed ? (
                audio.is_virtual_cable && audio.is_optimal_rate ? (
                  <div className="banner banner-ok">
                    <CheckCircle2 size={16} style={{ flexShrink: 0, marginTop: 1 }} />
                    <div>
                      <strong>Cabo Virtual pronto em 48 kHz!</strong> No Discord,
                      selecione <strong>CABLE Output</strong> como microfone.
                    </div>
                  </div>
                ) : (
                  <div className="banner banner-info">
                    <AlertTriangle size={16} style={{ flexShrink: 0, marginTop: 1 }} />
                    <div>
                      Selecione <strong>CABLE Input</strong> em 48000 Hz para enviar a voz
                      ao Discord com latência mínima.
                    </div>
                  </div>
                )
              ) : (
                <div className="banner banner-warn">
                  <AlertTriangle size={16} style={{ flexShrink: 0, marginTop: 1 }} />
                  <div style={{ display: "flex", flexDirection: "column", gap: 8 }}>
                    <span>
                      <strong>VB-Cable não detectado.</strong> Instale o driver gratuito
                      VB-Cable e clique em atualizar.
                    </span>
                    <button
                      className="btn btn-secondary"
                      style={{ alignSelf: "flex-start", padding: "6px 12px" }}
                      onClick={() =>
                        invoke("open_external_url", {
                          url: "https://vb-audio.com/Cable/",
                        })
                      }
                    >
                      <ExternalLink size={14} />
                      Baixar VB-Cable Oficial
                    </button>
                  </div>
                </div>
              )}
            </section>

            <section className="card">
              <div className="card-title">Ganho, Latência & Telemetria</div>

              <div className="slider-group">
                <div className="slider-label">
                  <span>Ganho de Saída (Soft-Limiter ativo)</span>
                  <strong className="mono">{Math.round(mic.gain * 100)}%</strong>
                </div>
                <input
                  type="range"
                  min={0}
                  max={2.5}
                  step={0.05}
                  value={mic.gain}
                  onChange={(e) => handleGainChange(parseFloat(e.target.value))}
                />
              </div>

              <div style={{ display: "flex", flexDirection: "column", gap: 6 }}>
                <span className="stat-label">Perfil do Jitter Buffer</span>
                <div className="latency-pills">
                  {LATENCY_PROFILES.map((p) => (
                    <button
                      key={p.ms}
                      className={`latency-btn ${
                        mic.target_latency_ms === p.ms ? "active" : ""
                      }`}
                      onClick={() => handleLatencyChange(p.ms)}
                    >
                      <strong>{p.label}</strong>
                      <span>{p.desc}</span>
                    </button>
                  ))}
                </div>
              </div>

              <div className="telemetry-grid">
                <div className="stat-box">
                  <span className="stat-label">Ping</span>
                  <span className="stat-value">
                    {connection.connected ? `${connection.rtt_ms.toFixed(1)} ms` : "—"}
                  </span>
                </div>
                <div className="stat-box">
                  <span className="stat-label">Jitter</span>
                  <span className="stat-value">
                    {mic.streaming ? `${mic.jitter_ms.toFixed(1)} ms` : "—"}
                  </span>
                </div>
                <div className="stat-box">
                  <span className="stat-label">Buffer</span>
                  <span className="stat-value">{mic.buffer_ms.toFixed(1)} ms</span>
                </div>
                <div className="stat-box">
                  <span className="stat-label">Perda</span>
                  <span className="stat-value">{mic.packet_loss_pct.toFixed(2)}%</span>
                </div>
              </div>

              <div className="device-row" style={{ marginTop: 4 }}>
                <div className="device-meta">
                  <strong>Minimizar para a bandeja (Tray)</strong>
                  <span>Mantém o microfone ativo em 2º plano ao clicar no X</span>
                </div>
                <label style={{ display: "flex", alignItems: "center", gap: 8, cursor: "pointer" }}>
                  <input
                    type="checkbox"
                    checked={minimizeOnClose}
                    onChange={async (e) => {
                      const next = e.target.checked;
                      setMinimizeOnClose(next);
                      await invoke("set_minimize_to_tray_on_close", { enabled: next }).catch(() => {});
                    }}
                    style={{ width: 18, height: 18, accentColor: "#10b981" }}
                  />
                </label>
              </div>
            </section>
          </div>
        )}
      </main>

      {/* QR Pairing Modal */}
      {pairing && (
        <div className="modal-backdrop" onClick={handleClosePairing}>
          <div className="modal-card" onClick={(e) => e.stopPropagation()}>
            <div className="card-header" style={{ width: "100%", marginBottom: 4 }}>
              <div className="card-title" style={{ fontSize: 16 }}>
                <QrCode size={18} color="#38bdf8" />
                Parear Novo Android
              </div>
              <button
                className="btn btn-secondary"
                style={{ padding: "6px 8px" }}
                onClick={handleClosePairing}
              >
                <X size={15} />
              </button>
            </div>

            <p style={{ fontSize: 13, color: "var(--text-muted)", textAlign: "center" }}>
              Abra o <strong>AI Sync</strong> no Android no mesmo Wi-Fi e escaneie o QR Code:
            </p>

            <div
              className="qr-frame"
              dangerouslySetInnerHTML={{ __html: pairing.qr_svg }}
            />

            <div className="pin-box">
              <span className="stat-label">Ou conecte manualmente com IP e PIN:</span>
              <span className="pin-digits">{pairing.pin}</span>
              <span className="mono" style={{ fontSize: 12, color: "#cbd5e1" }}>
                IP: {pairing.ip} • Porta TCP: {pairing.tcp_port}
              </span>
            </div>

            <div
              style={{
                width: "100%",
                display: "flex",
                justifyContent: "space-between",
                alignItems: "center",
              }}
            >
              <span className="stat-label">
                {pairingLeft > 0 ? `Expira em ${pairingLeft}s` : "Código expirado"}
              </span>
              <button className="btn btn-secondary" onClick={handleOpenPairing}>
                <RefreshCw size={14} />
                Gerar Novo
              </button>
            </div>
          </div>
        </div>
      )}
    </div>
  );
}
