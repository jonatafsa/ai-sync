pub mod gallery;
pub mod mic;

use crate::crypto::{MediaChannel, MediaHeader};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::sync::Arc;

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum ModuleStatus {
    Active,
    Available,
    Planned,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ModuleDescriptor {
    pub id: String,
    pub name: String,
    pub description: String,
    pub status: ModuleStatus,
    pub channel_id: Option<u8>,
}

/// Core extensibility contract: every device capability (Mic, Gallery, Camera)
/// implements SyncModule so integrations plug directly into the encrypted transport.
pub trait SyncModule: Send + Sync {
    fn descriptor(&self) -> ModuleDescriptor;
    fn handle_control(&self, cmd: &str, payload: &Value) -> Option<Value>;
    fn handle_media_packet(&self, header: &MediaHeader, payload: &[u8]);
    fn on_session_connected(&self);
    fn on_session_disconnected(&self);
}

/// Reserved contract for future Camera / Webcam integration (UDP Channel 0x02)
pub struct CameraModuleStub;

impl SyncModule for CameraModuleStub {
    fn descriptor(&self) -> ModuleDescriptor {
        ModuleDescriptor {
            id: "camera".into(),
            name: "Câmera / Webcam".into(),
            description: "Streaming de vídeo H.264 de baixa latência pelo canal UDP 0x02 (em desenvolvimento futuro).".into(),
            status: ModuleStatus::Planned,
            channel_id: Some(MediaChannel::Camera as u8),
        }
    }

    fn handle_control(&self, _cmd: &str, _payload: &Value) -> Option<Value> {
        Some(serde_json::json!({
            "type": "module_event",
            "module": "camera",
            "event": "not_implemented"
        }))
    }

    fn handle_media_packet(&self, _header: &MediaHeader, _payload: &[u8]) {}
    fn on_session_connected(&self) {}
    fn on_session_disconnected(&self) {}
}

pub struct ModuleRegistry {
    pub mic: Arc<mic::MicModule>,
    pub gallery: Arc<gallery::GalleryModule>,
    camera: Arc<CameraModuleStub>,
}

impl ModuleRegistry {
    pub fn new(mic: Arc<mic::MicModule>, gallery: Arc<gallery::GalleryModule>) -> Self {
        Self {
            mic,
            gallery,
            camera: Arc::new(CameraModuleStub),
        }
    }

    pub fn descriptors(&self) -> Vec<ModuleDescriptor> {
        vec![
            self.mic.descriptor(),
            self.gallery.descriptor(),
            self.camera.descriptor(),
        ]
    }

    pub fn active_module_ids(&self) -> Vec<String> {
        vec!["mic".to_string(), "gallery".to_string()]
    }

    pub fn dispatch_control(&self, module_id: &str, cmd: &str, payload: &Value) -> Option<Value> {
        match module_id {
            "mic" => self.mic.handle_control(cmd, payload),
            "gallery" => self.gallery.handle_control(cmd, payload),
            "camera" => self.camera.handle_control(cmd, payload),
            _ => None,
        }
    }

    pub fn dispatch_event(&self, module_id: &str, event: &str, payload: &Value) {
        if module_id == "gallery" {
            self.gallery.handle_gallery_event(event, payload);
        }
    }

    pub fn dispatch_media(&self, header: &MediaHeader, payload: &[u8]) {
        match MediaChannel::from_u8(header.channel_id) {
            Some(MediaChannel::Mic) => self.mic.handle_media_packet(header, payload),
            Some(MediaChannel::Camera) => self.camera.handle_media_packet(header, payload),
            _ => {}
        }
    }

    pub fn on_session_connected(&self) {
        self.mic.on_session_connected();
        self.gallery.on_session_connected();
        self.camera.on_session_connected();
    }

    pub fn on_session_disconnected(&self) {
        self.mic.on_session_disconnected();
        self.gallery.on_session_disconnected();
        self.camera.on_session_disconnected();
    }
}
