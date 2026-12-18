import React, { useEffect, useState, useCallback } from "react";
import { invoke } from "@tauri-apps/api/core";
import {
  Mic,
  MicOff,
  QrCode,
  ShieldCheck,
  Wifi,
  WifiOff,
  Volume2,
  RefreshCw,
  Trash2,
  Camera,
  Image,
  AlertTriangle,
  CheckCircle2,
  ExternalLink,
  Smartphone,
  Activity,
  X,
  Power,
} from "lucide-react";
import type {
  ConnectionInfo,
  DashboardSnapshot,
  MicTelemetry,
  PairingPayloadView,
} from "./types";

const LATENCY_PROFILES = [
  { ms: 10, label: "Ultra-Baixa", desc: "10 ms • Wi-Fi 5GHz" },
  { ms: 20, label: "Equilibrada", desc: "20 ms • Recomendada" },
  { ms: 40, label: "Estável", desc: "40 ms • Wi-Fi fraco" },
];

export default function App() {
  const [snapshot, setSnapshot] = useState<DashboardSnapshot | null>(null);
  const [pairing, setPairing] = useState<PairingPayloadView | null>(null);
  const [pairingLeft, setPairingLeft] = useState<number>(0);
  const [errorMsg, setErrorMsg] = useState<string | null>(null);
  const [refreshingDevices, setRefreshingDevices] = useState(false);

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
    // 60ms live telemetry poll for silky smooth VU meter & RTT updates
    const fastTimer = setInterval(async () => {
      try {
        const [conn, mic] = await invoke<[ConnectionInfo, MicTelemetry]>(
          "get_live_telemetry"
        );
        setSnapshot((prev) => {
          if (!prev) return prev;
          // Auto-close pairing modal if device just connected!
          if (!prev.connection.connected && conn.connected) {
            setPairing(null);
            loadSnapshot();
          }
          return { ...prev, connection: conn, mic };
        });
      } catch {
        // ignore transient poll error
      }
    }, 60);

    // Periodic full refresh (trusted devices, local IP)
    const slowTimer = setInterval(loadSnapshot, 4000);
    return () => {
      clearInterval(fastTimer);
      clearInterval(slowTimer);
    };
  }, [loadSnapshot]);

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
      prev
        ? { ...prev, mic: { ...prev.mic, target_latency_ms: ms } }
        : prev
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

  if (!snapshot) {
    return (
      <div className="app-shell">
        <div className="card" style={{ alignItems: "center", padding: 40 }}>
          Carregando motor de áudio seguro AI Sync...
        </div>
      </div>
    );
  }

  const { connection, mic, audio } = snapshot;
  const vuPct = Math.min(100, Math.round(mic.vu_level * 100));
  const peakPct = Math.min(100, Math.round(mic.peak_level * 100));

  return (
    <div className="app-shell">
      {/* Top Bar */}
      <header className="topbar">
        <div className="brand">
          <div className="brand-icon">
            <Mic size={22} />
          </div>
          <div>
            <h1>AI Sync</h1>
            <div className="brand-sub">
              <span>{snapshot.pc_name}</span>
              <span>•</span>
              <span className="mono">
                {snapshot.local_ip}:{snapshot.tcp_port}
              </span>
            </div>
          </div>
        </div>

        <div className="topbar-actions">
          {connection.connected ? (
            <span className="pill pill-green" title={connection.cipher_suite}>
              <ShieldCheck size={14} />
              E2EE • {connection.device_name}
            </span>
          ) : (
            <span className="pill pill-muted">
              <WifiOff size={14} />
              Aguardando Android
            </span>
          )}

          {connection.connected && (
            <button
              className="btn btn-danger"
              onClick={handleDisconnect}
              title="Desconectar celular"
            >
              <Power size={15} />
              Desconectar
            </button>
          )}

          <button className="btn btn-primary" onClick={handleOpenPairing}>
            <QrCode size={16} />
            Parear Celular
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

      {/* Main 2-Column Dashboard */}
      <div className="grid-main">
        {/* Left: Real-time Microphone Control & Telemetry */}
        <section className="card">
          <div className="card-header">
            <div className="card-title">
              <Activity size={17} color="#38bdf8" />
              Microfone em Tempo Real
            </div>
            <span
              className={`pill ${
                mic.streaming && !mic.muted
                  ? "pill-green"
                  : mic.muted
                  ? "pill-amber"
                  : "pill-muted"
              }`}
            >
              {mic.muted
                ? "Mutado"
                : mic.streaming
                ? "Transmitindo 48 kHz"
                : connection.connected
                ? "Conectado (em espera)"
                : "Offline"}
            </span>
          </div>

          {/* Live VU Meter */}
          <div className="vu-wrapper">
            <div className="vu-header">
              <span>Nível de Entrada (Voz)</span>
              <span className="mono">{mic.muted ? "MUTE" : `${vuPct}%`}</span>
            </div>
            <div className="vu-track">
              <div
                className="vu-fill"
                style={{ width: `${mic.muted ? 0 : vuPct}%` }}
              />
              {!mic.muted && peakPct > 2 && (
                <div
                  className="vu-peak"
                  style={{ left: `calc(${peakPct}% - 3px)` }}
                />
              )}
            </div>
          </div>

          {/* Mute + Output Gain */}
          <div className="controls-row">
            <button
              className={`btn ${
                mic.muted ? "btn-mute-active" : "btn-mute-live"
              }`}
              style={{ minWidth: 155, padding: "11px 18px" }}
              onClick={handleToggleMute}
            >
              {mic.muted ? <MicOff size={17} /> : <Mic size={17} />}
              {mic.muted ? "Desmutar Mic" : "Mutar Mic"}
            </button>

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
          </div>

          {/* Latency Profile */}
          <div style={{ display: "flex", flexDirection: "column", gap: 6 }}>
            <span className="stat-label">
              Perfil de Latência do Buffer (Jitter Buffer)
            </span>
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

          {/* Live Telemetry */}
          <div className="telemetry-grid">
            <div className="stat-box">
              <span className="stat-label">Ping Wi-Fi (RTT)</span>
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
              <span className="stat-label">Buffer Atual</span>
              <span className="stat-value">{mic.buffer_ms.toFixed(1)} ms</span>
            </div>
            <div className="stat-box">
              <span className="stat-label">Perda Pacotes</span>
              <span className="stat-value">
                {mic.packet_loss_pct.toFixed(2)}%
              </span>
            </div>
          </div>
        </section>

        {/* Right Column: Virtual Cable Audio Output + Trusted Devices */}
        <div style={{ display: "flex", flexDirection: "column", gap: 18 }}>
          {/* Audio Output / VB-Cable Card */}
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
                title="Atualizar dispositivos de áudio"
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
                  <CheckCircle2
                    size={16}
                    style={{ flexShrink: 0, marginTop: 1 }}
                  />
                  <div>
                    <strong>Cabo Virtual pronto em 48 kHz!</strong> No Discord,
                    selecione <strong>CABLE Output</strong> como dispositivo de
                    entrada. Dica: no <em>VBCABLE Control Panel</em>, reduza{" "}
                    <em>Max Latency</em> para <strong>1024 ou 1536 smp</strong>{" "}
                    para delay mínimo.
                  </div>
                </div>
              ) : (
                <div className="banner banner-info">
                  <AlertTriangle
                    size={16}
                    style={{ flexShrink: 0, marginTop: 1 }}
                  />
                  <div>
                    {audio.is_virtual_cable ? (
                      <>
                        Dispositivo em <strong>{audio.device_sample_rate} Hz</strong>.
                        Reamostragem em tempo real ativa — mude para{" "}
                        <strong>48000 Hz</strong> nas propriedades de som do
                        Windows para latência zero.
                      </>
                    ) : (
                      <>
                        VB-Cable detectado! Selecione{" "}
                        <strong>CABLE Input</strong> acima para enviar a voz ao
                        Discord (ou deixe seu fone para testar o som agora).
                      </>
                    )}
                  </div>
                </div>
              )
            ) : (
              <div className="banner banner-warn">
                <AlertTriangle
                  size={16}
                  style={{ flexShrink: 0, marginTop: 1 }}
                />
                <div style={{ display: "flex", flexDirection: "column", gap: 8 }}>
                  <span>
                    <strong>VB-Cable não detectado.</strong> Para o Discord ver
                    seu celular como microfone (sem quebrar anti-cheat), instale
                    o driver gratuito VB-Cable e clique em atualizar.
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

          {/* Trusted Paired Devices */}
          <section className="card">
            <div className="card-header">
              <div className="card-title">
                <Smartphone size={17} color="#818cf8" />
                Celulares Pareados (Ed25519)
              </div>
              <span className="pill pill-muted">
                {snapshot.trusted_devices.length}
              </span>
            </div>

            {snapshot.trusted_devices.length === 0 ? (
              <p style={{ fontSize: 12, color: "var(--text-muted)" }}>
                Nenhum celular pareado ainda. Clique em{" "}
                <strong>Parear Celular</strong> e escaneie o QR Code no app
                Android.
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
                            <span
                              style={{ color: "#4ade80", fontSize: 11 }}
                            >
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
        </div>
      </div>

      {/* Modular Hub Section (Future Extensibility) */}
      <section className="card">
        <div className="card-header">
          <div className="card-title">
            <Wifi size={17} color="#38bdf8" />
            Módulos do AI Sync (Arquitetura Extensível)
          </div>
          <span className="stat-label mono">
            ID PC: {snapshot.pc_fingerprint} • ChaCha20-Poly1305
          </span>
        </div>

        <div className="modules-grid">
          {snapshot.modules.map((m) => (
            <div
              key={m.id}
              className={`module-card ${m.status === "active" ? "active" : ""}`}
            >
              <div className="module-top">
                <div className="card-title" style={{ fontSize: 13 }}>
                  {m.id === "mic" && <Mic size={15} color="#38bdf8" />}
                  {m.id === "camera" && <Camera size={15} color="#818cf8" />}
                  {m.id === "gallery" && <Image size={15} color="#818cf8" />}
                  {m.name}
                </div>
                <span
                  className={`pill ${
                    m.status === "active" ? "pill-green" : "pill-muted"
                  }`}
                  style={{ padding: "3px 8px", fontSize: 10 }}
                >
                  {m.status === "active" ? "Ativo v1" : "Futuro"}
                </span>
              </div>
              <p>{m.description}</p>
            </div>
          ))}
        </div>
      </section>

      {/* QR Pairing Modal */}
      {pairing && (
        <div className="modal-backdrop" onClick={handleClosePairing}>
          <div className="modal-card" onClick={(e) => e.stopPropagation()}>
            <div
              className="card-header"
              style={{ width: "100%", marginBottom: 4 }}
            >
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

            <p
              style={{
                fontSize: 13,
                color: "var(--text-muted)",
                textAlign: "center",
              }}
            >
              Abra o app <strong>AI Sync</strong> no Android conectado ao mesmo
              Wi-Fi e aponte a câmera para o QR Code abaixo:
            </p>

            <div
              className="qr-frame"
              dangerouslySetInnerHTML={{ __html: pairing.qr_svg }}
            />

            <div className="pin-box">
              <span className="stat-label">
                Ou conecte manualmente digitando IP e PIN de 6 dígitos:
              </span>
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
                {pairingLeft > 0
                  ? `Expira em ${pairingLeft}s • Criptografia E2EE`
                  : "Código expirado"}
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
