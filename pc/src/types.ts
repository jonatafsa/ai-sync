export interface ConnectionInfo {
  connected: boolean;
  device_id: string | null;
  device_name: string | null;
  peer_ip: string | null;
  session_id_hex: string | null;
  rtt_ms: number;
  cipher_suite: string;
}

export interface MicTelemetry {
  streaming: boolean;
  muted: boolean;
  gain: number;
  target_latency_ms: number;
  buffer_ms: number;
  vu_level: number;
  peak_level: number;
  jitter_ms: number;
  packets_received: number;
  packets_lost: number;
  packet_loss_pct: number;
  underruns: number;
  overruns: number;
}

export interface AudioDeviceInfo {
  name: string;
  sample_rate: number;
  channels: number;
  is_virtual_cable: boolean;
  is_default: boolean;
  is_optimal_rate: boolean;
}

export interface AudioSinkStatus {
  active_device: string | null;
  device_sample_rate: number;
  device_channels: number;
  is_virtual_cable: boolean;
  is_optimal_rate: boolean;
  vb_cable_installed: boolean;
  stream_running: boolean;
  error: string | null;
}

export interface TrustedDevice {
  device_id: string;
  name: string;
  public_key_b64: string;
  paired_at: string;
  last_seen: string;
}

export interface ModuleDescriptor {
  id: string;
  name: string;
  description: string;
  status: "active" | "available" | "planned";
  channel_id: number | null;
}

export interface DashboardSnapshot {
  pc_name: string;
  pc_fingerprint: string;
  local_ip: string;
  tcp_port: number;
  udp_port: number;
  connection: ConnectionInfo;
  mic: MicTelemetry;
  audio: AudioSinkStatus;
  devices: AudioDeviceInfo[];
  trusted_devices: TrustedDevice[];
  modules: ModuleDescriptor[];
}

export interface PairingPayloadView {
  qr_svg: string;
  pin: string;
  ip: string;
  tcp_port: number;
  udp_port: number;
  pc_name: string;
  expires_in_secs: number;
}
