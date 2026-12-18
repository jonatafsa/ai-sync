use anyhow::{anyhow, bail, Context, Result};
use base64::{engine::general_purpose::STANDARD as B64, Engine as _};
use chacha20poly1305::{
    aead::{Aead, KeyInit, Payload},
    ChaCha20Poly1305, Nonce,
};
use chrono::{DateTime, Utc};
use ed25519_dalek::{Signature, Signer, SigningKey, Verifier, VerifyingKey};
use hkdf::Hkdf;
use hmac::{Hmac, Mac};
use rand::rngs::OsRng;
use rand::RngCore;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::fs;
use std::path::{Path, PathBuf};
use std::time::{Duration, Instant};
use subtle::ConstantTimeEq;
use x25519_dalek::{PublicKey as X25519PublicKey, StaticSecret as X25519Secret};

type HmacSha256 = Hmac<Sha256>;

pub const DOMAIN_TRANSCRIPT_T1: &[u8] = b"AISYNC-V1-TRANSCRIPT";
pub const DOMAIN_TRANSCRIPT_T2: &[u8] = b"AISYNC-V1-CLIENT-AUTH";
pub const DOMAIN_HKDF_INFO: &[u8] = b"AISYNC-V1-KEYS";
pub const DOMAIN_PIN_PREFIX: &[u8] = b"AISYNC-PIN-V1:";
pub const MEDIA_HEADER_LEN: usize = 26;
pub const AEAD_TAG_LEN: usize = 16;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum MediaChannel {
    Mic = 0x01,
    Camera = 0x02,
    AudioReturn = 0x03,
}

impl MediaChannel {
    pub fn from_u8(v: u8) -> Option<Self> {
        match v {
            0x01 => Some(Self::Mic),
            0x02 => Some(Self::Camera),
            0x03 => Some(Self::AudioReturn),
            _ => None,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
struct IdentityDisk {
    secret_b64: String,
}

#[derive(Clone)]
pub struct IdentityKey {
    signing: SigningKey,
}

impl IdentityKey {
    pub fn generate() -> Self {
        let mut seed = [0u8; 32];
        OsRng.fill_bytes(&mut seed);
        Self {
            signing: SigningKey::from_bytes(&seed),
        }
    }

    pub fn from_seed(seed: [u8; 32]) -> Self {
        Self {
            signing: SigningKey::from_bytes(&seed),
        }
    }

    pub fn load_or_create(dir: &Path) -> Result<Self> {
        fs::create_dir_all(dir)?;
        let path = dir.join("identity.json");
        if path.exists() {
            let content = fs::read_to_string(&path)?;
            let disk: IdentityDisk = serde_json::from_str(&content)?;
            let raw = B64.decode(disk.secret_b64)?;
            let arr: [u8; 32] = raw
                .try_into()
                .map_err(|_| anyhow!("Invalid identity key length"))?;
            return Ok(Self::from_seed(arr));
        }
        let id = Self::generate();
        let disk = IdentityDisk {
            secret_b64: B64.encode(id.signing.to_bytes()),
        };
        fs::write(&path, serde_json::to_string_pretty(&disk)?)?;
        Ok(id)
    }

    pub fn public_bytes(&self) -> [u8; 32] {
        self.signing.verifying_key().to_bytes()
    }

    pub fn public_b64(&self) -> String {
        B64.encode(self.public_bytes())
    }

    pub fn device_id(&self) -> String {
        fingerprint_of(&self.public_bytes())
    }

    pub fn sign(&self, message: &[u8]) -> [u8; 64] {
        self.signing.sign(message).to_bytes()
    }
}

pub fn fingerprint_of(pub_bytes: &[u8; 32]) -> String {
    let hash = Sha256::digest(pub_bytes);
    hex::encode(&hash[..8])
}

pub fn verify_ed25519(pub_bytes: &[u8; 32], message: &[u8], sig_bytes: &[u8; 64]) -> Result<()> {
    let vk = VerifyingKey::from_bytes(pub_bytes).context("Invalid Ed25519 public key")?;
    let sig = Signature::from_bytes(sig_bytes);
    vk.verify(message, &sig)
        .map_err(|_| anyhow!("Ed25519 signature verification failed"))
}

pub fn decode_b64_32(s: &str) -> Result<[u8; 32]> {
    let v = B64.decode(s).context("Invalid base64")?;
    v.try_into()
        .map_err(|_| anyhow!("Expected exactly 32 bytes"))
}

pub fn decode_b64_64(s: &str) -> Result<[u8; 64]> {
    let v = B64.decode(s).context("Invalid base64")?;
    v.try_into()
        .map_err(|_| anyhow!("Expected exactly 64 bytes"))
}

pub fn compute_transcript_t1(
    client_pub: &[u8; 32],
    client_eph: &[u8; 32],
    client_nonce: &[u8; 32],
    server_pub: &[u8; 32],
    server_eph: &[u8; 32],
    server_nonce: &[u8; 32],
) -> [u8; 32] {
    let mut hasher = Sha256::new();
    hasher.update(DOMAIN_TRANSCRIPT_T1);
    hasher.update(client_pub);
    hasher.update(client_eph);
    hasher.update(client_nonce);
    hasher.update(server_pub);
    hasher.update(server_eph);
    hasher.update(server_nonce);
    hasher.finalize().into()
}

pub fn compute_transcript_t2(t1: &[u8; 32]) -> [u8; 32] {
    let mut hasher = Sha256::new();
    hasher.update(DOMAIN_TRANSCRIPT_T2);
    hasher.update(t1);
    hasher.finalize().into()
}

pub fn derive_pin_key(pin: &str, server_pub: &[u8; 32]) -> [u8; 32] {
    let mut hasher = Sha256::new();
    hasher.update(DOMAIN_PIN_PREFIX);
    hasher.update(pin.as_bytes());
    hasher.update(server_pub);
    hasher.finalize().into()
}

pub fn compute_pair_mac(key: &[u8; 32], role: &[u8], t1: &[u8; 32]) -> [u8; 32] {
    let mut mac = <HmacSha256 as Mac>::new_from_slice(key).expect("HMAC accepts 32-byte key");
    mac.update(role);
    mac.update(t1);
    mac.finalize().into_bytes().into()
}

pub fn verify_pair_mac(key: &[u8; 32], role: &[u8], t1: &[u8; 32], provided: &[u8; 32]) -> bool {
    let expected = compute_pair_mac(key, role, t1);
    bool::from(expected.ct_eq(provided))
}

#[derive(Clone)]
pub struct SessionKeys {
    pub k_ctrl_c2s: [u8; 32],
    pub k_ctrl_s2c: [u8; 32],
    pub k_media_c2s: [u8; 32],
    pub k_media_s2c: [u8; 32],
    pub session_id: u64,
}

impl SessionKeys {
    pub fn derive(
        local_eph_secret: &X25519Secret,
        remote_eph_pub: &[u8; 32],
        t1: &[u8; 32],
    ) -> Result<Self> {
        let remote = X25519PublicKey::from(*remote_eph_pub);
        let shared = local_eph_secret.diffie_hellman(&remote);
        let shared_bytes = shared.as_bytes();
        // Reject low-order points producing all-zero shared secret
        if bool::from(shared_bytes.ct_eq(&[0u8; 32])) {
            bail!("Invalid X25519 shared secret (all zeros)");
        }
        Self::from_shared_secret(shared_bytes, t1)
    }

    pub fn from_shared_secret(shared_secret: &[u8; 32], t1: &[u8; 32]) -> Result<Self> {
        let hk = Hkdf::<Sha256>::new(Some(t1), shared_secret);
        let mut okm = [0u8; 136];
        hk.expand(DOMAIN_HKDF_INFO, &mut okm)
            .map_err(|_| anyhow!("HKDF expand failed"))?;

        let mut k_ctrl_c2s = [0u8; 32];
        let mut k_ctrl_s2c = [0u8; 32];
        let mut k_media_c2s = [0u8; 32];
        let mut k_media_s2c = [0u8; 32];
        let mut sid = [0u8; 8];

        k_ctrl_c2s.copy_from_slice(&okm[0..32]);
        k_ctrl_s2c.copy_from_slice(&okm[32..64]);
        k_media_c2s.copy_from_slice(&okm[64..96]);
        k_media_s2c.copy_from_slice(&okm[96..128]);
        sid.copy_from_slice(&okm[128..136]);

        Ok(Self {
            k_ctrl_c2s,
            k_ctrl_s2c,
            k_media_c2s,
            k_media_s2c,
            session_id: u64::from_be_bytes(sid),
        })
    }
}

pub fn generate_ephemeral_x25519() -> (X25519Secret, [u8; 32]) {
    let mut raw = [0u8; 32];
    OsRng.fill_bytes(&mut raw);
    let secret = X25519Secret::from(raw);
    let public = X25519PublicKey::from(&secret).to_bytes();
    (secret, public)
}

pub fn random_32() -> [u8; 32] {
    let mut b = [0u8; 32];
    OsRng.fill_bytes(&mut b);
    b
}

/// Encrypted TCP Control Channel (domain byte 0x01)
pub struct ControlCipher {
    tx: ChaCha20Poly1305,
    rx: ChaCha20Poly1305,
    tx_seq: u64,
    rx_seq: u64,
}

impl ControlCipher {
    pub fn new(tx_key: &[u8; 32], rx_key: &[u8; 32]) -> Self {
        Self {
            tx: ChaCha20Poly1305::new(tx_key.into()),
            rx: ChaCha20Poly1305::new(rx_key.into()),
            tx_seq: 0,
            rx_seq: 0,
        }
    }

    fn make_nonce(seq: u64) -> [u8; 12] {
        let mut nonce = [0u8; 12];
        nonce[3] = 0x01;
        nonce[4..12].copy_from_slice(&seq.to_be_bytes());
        nonce
    }

    pub fn encrypt(&mut self, plaintext: &[u8]) -> Result<Vec<u8>> {
        let seq = self.tx_seq;
        self.tx_seq = self
            .tx_seq
            .checked_add(1)
            .ok_or_else(|| anyhow!("Control TX sequence overflow"))?;

        let seq_bytes = seq.to_be_bytes();
        let nonce_bytes = Self::make_nonce(seq);
        let ct = self
            .tx
            .encrypt(
                Nonce::from_slice(&nonce_bytes),
                Payload {
                    msg: plaintext,
                    aad: &seq_bytes,
                },
            )
            .map_err(|_| anyhow!("Control encryption failed"))?;

        let mut frame = Vec::with_capacity(8 + ct.len());
        frame.extend_from_slice(&seq_bytes);
        frame.extend_from_slice(&ct);
        Ok(frame)
    }

    pub fn decrypt(&mut self, frame: &[u8]) -> Result<Vec<u8>> {
        if frame.len() < 8 + AEAD_TAG_LEN {
            bail!("Encrypted control frame too short");
        }
        let seq_bytes: [u8; 8] = frame[0..8].try_into()?;
        let seq = u64::from_be_bytes(seq_bytes);
        if seq != self.rx_seq {
            bail!(
                "Control RX sequence mismatch (expected {}, got {})",
                self.rx_seq,
                seq
            );
        }
        let nonce_bytes = Self::make_nonce(seq);
        let pt = self
            .rx
            .decrypt(
                Nonce::from_slice(&nonce_bytes),
                Payload {
                    msg: &frame[8..],
                    aad: &seq_bytes,
                },
            )
            .map_err(|_| anyhow!("Control decryption/authentication failed"))?;
        self.rx_seq += 1;
        Ok(pt)
    }
}

#[derive(Debug, Clone, Copy)]
pub struct MediaHeader {
    pub session_id: u64,
    pub channel_id: u8,
    pub flags: u8,
    pub seq: u64,
    pub timestamp_us: u64,
}

impl MediaHeader {
    pub fn to_bytes(&self) -> [u8; MEDIA_HEADER_LEN] {
        let mut buf = [0u8; MEDIA_HEADER_LEN];
        buf[0..8].copy_from_slice(&self.session_id.to_be_bytes());
        buf[8] = self.channel_id;
        buf[9] = self.flags;
        buf[10..18].copy_from_slice(&self.seq.to_be_bytes());
        buf[18..26].copy_from_slice(&self.timestamp_us.to_be_bytes());
        buf
    }

    pub fn parse(buf: &[u8]) -> Result<Self> {
        if buf.len() < MEDIA_HEADER_LEN {
            bail!("Media packet shorter than header");
        }
        Ok(Self {
            session_id: u64::from_be_bytes(buf[0..8].try_into()?),
            channel_id: buf[8],
            flags: buf[9],
            seq: u64::from_be_bytes(buf[10..18].try_into()?),
            timestamp_us: u64::from_be_bytes(buf[18..26].try_into()?),
        })
    }
}

/// 64-packet sliding replay window for UDP media packets
#[derive(Debug, Default)]
pub struct ReplayWindow {
    highest_seq: u64,
    bitmap: u64,
}

impl ReplayWindow {
    pub fn new() -> Self {
        Self {
            highest_seq: 0,
            bitmap: 0,
        }
    }

    /// Checks whether `seq` is valid (not seen, not too old) without updating state.
    pub fn check(&self, seq: u64) -> bool {
        if seq == 0 {
            return false;
        }
        if seq > self.highest_seq {
            return true;
        }
        let diff = self.highest_seq - seq;
        if diff >= 64 {
            return false;
        }
        (self.bitmap & (1u64 << diff)) == 0
    }

    /// Commits `seq` after AEAD verification succeeds.
    pub fn accept(&mut self, seq: u64) {
        if seq == 0 {
            return;
        }
        if seq > self.highest_seq {
            let shift = seq - self.highest_seq;
            if shift >= 64 {
                self.bitmap = 1;
            } else {
                self.bitmap = (self.bitmap << shift) | 1;
            }
            self.highest_seq = seq;
        } else {
            let diff = self.highest_seq - seq;
            if diff < 64 {
                self.bitmap |= 1u64 << diff;
            }
        }
    }
}

/// Encrypted UDP Media Channel (domain byte 0x02)
pub struct MediaCipher {
    session_id: u64,
    cipher: ChaCha20Poly1305,
    replay: ReplayWindow,
}

impl MediaCipher {
    pub fn new(session_id: u64, key: &[u8; 32]) -> Self {
        Self {
            session_id,
            cipher: ChaCha20Poly1305::new(key.into()),
            replay: ReplayWindow::new(),
        }
    }

    fn make_nonce(seq: u64) -> [u8; 12] {
        let mut nonce = [0u8; 12];
        nonce[3] = 0x02;
        nonce[4..12].copy_from_slice(&seq.to_be_bytes());
        nonce
    }

    pub fn encrypt_packet(
        &self,
        channel_id: u8,
        flags: u8,
        seq: u64,
        timestamp_us: u64,
        plaintext: &[u8],
    ) -> Result<Vec<u8>> {
        if seq == 0 {
            bail!("Media seq must be >= 1");
        }
        let header = MediaHeader {
            session_id: self.session_id,
            channel_id,
            flags,
            seq,
            timestamp_us,
        };
        let header_bytes = header.to_bytes();
        let nonce_bytes = Self::make_nonce(seq);
        let ct = self
            .cipher
            .encrypt(
                Nonce::from_slice(&nonce_bytes),
                Payload {
                    msg: plaintext,
                    aad: &header_bytes,
                },
            )
            .map_err(|_| anyhow!("Media packet encryption failed"))?;

        let mut out = Vec::with_capacity(MEDIA_HEADER_LEN + ct.len());
        out.extend_from_slice(&header_bytes);
        out.extend_from_slice(&ct);
        Ok(out)
    }

    pub fn decrypt_packet(&mut self, datagram: &[u8]) -> Result<(MediaHeader, Vec<u8>)> {
        if datagram.len() < MEDIA_HEADER_LEN + AEAD_TAG_LEN {
            bail!("Media datagram too short");
        }
        let header = MediaHeader::parse(datagram)?;
        if header.session_id != self.session_id {
            bail!("Media session_id mismatch");
        }
        if !self.replay.check(header.seq) {
            bail!("Replay or out-of-window media packet seq={}", header.seq);
        }
        let nonce_bytes = Self::make_nonce(header.seq);
        let pt = self
            .cipher
            .decrypt(
                Nonce::from_slice(&nonce_bytes),
                Payload {
                    msg: &datagram[MEDIA_HEADER_LEN..],
                    aad: &datagram[0..MEDIA_HEADER_LEN],
                },
            )
            .map_err(|_| anyhow!("Media packet AEAD authentication failed"))?;
        self.replay.accept(header.seq);
        Ok((header, pt))
    }
}

#[derive(Debug, Clone)]
pub struct PairingSession {
    pub token: [u8; 32],
    pub pin: String,
    pub created_at: Instant,
    pub ttl: Duration,
}

impl PairingSession {
    pub fn new(ttl_secs: u64) -> Self {
        let token = random_32();
        let mut pin_bytes = [0u8; 4];
        OsRng.fill_bytes(&mut pin_bytes);
        let num = u32::from_be_bytes(pin_bytes) % 1_000_000;
        let pin = format!("{:06}", num);
        Self {
            token,
            pin,
            created_at: Instant::now(),
            ttl: Duration::from_secs(ttl_secs),
        }
    }

    pub fn is_expired(&self) -> bool {
        self.created_at.elapsed() >= self.ttl
    }

    pub fn remaining_secs(&self) -> u64 {
        self.ttl
            .saturating_sub(self.created_at.elapsed())
            .as_secs()
    }

    pub fn token_b64(&self) -> String {
        B64.encode(self.token)
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TrustedDevice {
    pub device_id: String,
    pub name: String,
    pub public_key_b64: String,
    pub paired_at: DateTime<Utc>,
    pub last_seen: DateTime<Utc>,
}

pub struct TrustStore {
    path: PathBuf,
    devices: Vec<TrustedDevice>,
}

impl TrustStore {
    pub fn load(dir: &Path) -> Result<Self> {
        fs::create_dir_all(dir)?;
        let path = dir.join("trusted_devices.json");
        let devices = if path.exists() {
            let text = fs::read_to_string(&path)?;
            serde_json::from_str(&text).unwrap_or_default()
        } else {
            Vec::new()
        };
        Ok(Self { path, devices })
    }

    fn save(&self) -> Result<()> {
        let text = serde_json::to_string_pretty(&self.devices)?;
        fs::write(&self.path, text)?;
        Ok(())
    }

    pub fn list(&self) -> Vec<TrustedDevice> {
        self.devices.clone()
    }

    pub fn find_by_pub(&self, pub_bytes: &[u8; 32]) -> Option<&TrustedDevice> {
        let b64 = B64.encode(pub_bytes);
        self.devices.iter().find(|d| d.public_key_b64 == b64)
    }

    pub fn upsert(&mut self, pub_bytes: &[u8; 32], name: &str) -> Result<TrustedDevice> {
        let now = Utc::now();
        let b64 = B64.encode(pub_bytes);
        let id = fingerprint_of(pub_bytes);
        if let Some(existing) = self.devices.iter_mut().find(|d| d.public_key_b64 == b64) {
            existing.name = name.to_string();
            existing.last_seen = now;
            let cloned = existing.clone();
            self.save()?;
            return Ok(cloned);
        }
        let dev = TrustedDevice {
            device_id: id,
            name: name.to_string(),
            public_key_b64: b64,
            paired_at: now,
            last_seen: now,
        };
        self.devices.push(dev.clone());
        self.save()?;
        Ok(dev)
    }

    pub fn remove(&mut self, device_id: &str) -> Result<bool> {
        let before = self.devices.len();
        self.devices.retain(|d| d.device_id != device_id);
        let removed = self.devices.len() < before;
        if removed {
            self.save()?;
        }
        Ok(removed)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_cross_platform_deterministic_vectors() {
        // Fixed deterministic inputs mirrored in Android Kotlin unit tests!
        let client_id = IdentityKey::from_seed([0x11u8; 32]);
        let server_id = IdentityKey::from_seed([0x22u8; 32]);

        let client_eph_secret = X25519Secret::from([0x33u8; 32]);
        let client_eph_pub = X25519PublicKey::from(&client_eph_secret).to_bytes();

        let server_eph_secret = X25519Secret::from([0x44u8; 32]);
        let server_eph_pub = X25519PublicKey::from(&server_eph_secret).to_bytes();

        let client_nonce = [0x55u8; 32];
        let server_nonce = [0x66u8; 32];

        let t1 = compute_transcript_t1(
            &client_id.public_bytes(),
            &client_eph_pub,
            &client_nonce,
            &server_id.public_bytes(),
            &server_eph_pub,
            &server_nonce,
        );
        let t2 = compute_transcript_t2(&t1);

        let server_sig = server_id.sign(&t1);
        verify_ed25519(&server_id.public_bytes(), &t1, &server_sig).unwrap();

        let client_sig = client_id.sign(&t2);
        verify_ed25519(&client_id.public_bytes(), &t2, &client_sig).unwrap();

        let client_keys = SessionKeys::derive(&client_eph_secret, &server_eph_pub, &t1).unwrap();
        let server_keys = SessionKeys::derive(&server_eph_secret, &client_eph_pub, &t1).unwrap();

        assert_eq!(client_keys.k_ctrl_c2s, server_keys.k_ctrl_c2s);
        assert_eq!(client_keys.k_ctrl_s2c, server_keys.k_ctrl_s2c);
        assert_eq!(client_keys.k_media_c2s, server_keys.k_media_c2s);
        assert_eq!(client_keys.k_media_s2c, server_keys.k_media_s2c);
        assert_eq!(client_keys.session_id, server_keys.session_id);

        // Control frame round-trip
        let mut c_ctrl = ControlCipher::new(&client_keys.k_ctrl_c2s, &client_keys.k_ctrl_s2c);
        let mut s_ctrl = ControlCipher::new(&server_keys.k_ctrl_s2c, &server_keys.k_ctrl_c2s);
        let enc = c_ctrl.encrypt(br#"{"type":"ping","t_us":42}"#).unwrap();
        let dec = s_ctrl.decrypt(&enc).unwrap();
        assert_eq!(dec, br#"{"type":"ping","t_us":42}"#);

        // Media packet round-trip + tamper rejection + replay rejection
        let c_media = MediaCipher::new(client_keys.session_id, &client_keys.k_media_c2s);
        let mut s_media = MediaCipher::new(server_keys.session_id, &server_keys.k_media_c2s);
        let pcm = vec![0xABu8; 960];
        let pkt = c_media
            .encrypt_packet(MediaChannel::Mic as u8, 0, 1, 123456, &pcm)
            .unwrap();
        assert_eq!(pkt.len(), MEDIA_HEADER_LEN + 960 + AEAD_TAG_LEN);

        // Tamper header AAD must fail
        let mut tampered = pkt.clone();
        tampered[9] ^= 0x01;
        assert!(s_media.decrypt_packet(&tampered).is_err());

        // Authentic packet succeeds
        let (hdr, pt) = s_media.decrypt_packet(&pkt).unwrap();
        assert_eq!(hdr.seq, 1);
        assert_eq!(hdr.channel_id, MediaChannel::Mic as u8);
        assert_eq!(pt, pcm);

        // Replay of seq=1 must fail
        assert!(s_media.decrypt_packet(&pkt).is_err());

        // Out-of-order within window succeeds
        let pkt3 = c_media.encrypt_packet(1, 0, 3, 143456, &pcm).unwrap();
        let pkt2 = c_media.encrypt_packet(1, 0, 2, 133456, &pcm).unwrap();
        assert!(s_media.decrypt_packet(&pkt3).is_ok());
        assert!(s_media.decrypt_packet(&pkt2).is_ok());
        assert!(s_media.decrypt_packet(&pkt2).is_err());

        println!("VECTOR_T1={}", hex::encode(t1));
        println!("VECTOR_SID={:016x}", client_keys.session_id);
        println!("VECTOR_CTRL_ENC={}", hex::encode(&enc));
        println!("VECTOR_MEDIA_TAG={}", hex::encode(&pkt[pkt.len() - 16..]));
    }

    #[test]
    fn test_pin_mac_verification() {
        let server_pub = [0x99u8; 32];
        let t1 = [0xAAu8; 32];
        let pin_key = derive_pin_key("482910", &server_pub);
        let mac = compute_pair_mac(&pin_key, b"SERVER", &t1);
        assert!(verify_pair_mac(&pin_key, b"SERVER", &t1, &mac));
        let wrong_key = derive_pin_key("000000", &server_pub);
        assert!(!verify_pair_mac(&wrong_key, b"SERVER", &t1, &mac));
    }
}
