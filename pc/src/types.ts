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

export type GalleryKind = "all" | "image" | "video";

export interface GalleryItem {
  id: string;
  name: string;
  mime: string;
  size_bytes: number;
  date_added_ms: number;
  width: number;
  height: number;
  duration_ms: number | null;
  thumb_b64: string | null;
}

export interface GalleryListEvent {
  items: GalleryItem[];
  total: number;
  offset: number;
  limit: number;
}

export interface GalleryProgressEvent {
  transfer_id: string;
  direction: "download" | "upload";
  name: string;
  received_bytes: number;
  total_bytes: number | null;
  percent: number;
}

export interface GalleryDoneEvent {
  transfer_id: string;
  direction: "download" | "upload";
  name: string;
  saved_path: string | null;
  size_bytes: number;
  sha256_hex: string | null;
}

export interface GalleryErrorEvent {
  transfer_id: string | null;
  direction: "download" | "upload" | null;
  name: string | null;
  message: string;
}
