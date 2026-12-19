# AI Sync Wire Protocol v1 (`AISYNC-1`)

Especificação binária e criptográfica compartilhada entre o app **PC (Rust)** e o app **Android (Kotlin)**.

---

## 1. Portas e Descoberta na Rede Local (LAN)

| Canal | Transporte | Porta Padrão | Função |
|---|---|---|---|
| Control | TCP | `47890` | Pareamento, Handshake autenticado, Comandos de Módulos, Heartbeat/RTT, Futuros envios confiáveis (Galeria/Arquivos) |
| Media | UDP | `47891` | Streaming de áudio em tempo real (e vídeo/câmera no futuro) |
| Discovery | UDP Broadcast | `47892` | Descoberta rápida do IP do PC na rede Wi-Fi |

### Descoberta UDP (`47892`)
- Android envia broadcast para `255.255.255.255:47892` com payload UTF-8: `AISYNC_DISCOVER_V1`
- PC responde unicast ao remetente com JSON:
```json
{
  "proto": "AISYNC-1",
  "pc_id": "a1b2c3d4e5f60708",
  "pc_name": "MEU-PC",
  "control_port": 47890,
  "media_port": 47891,
  "pc_pub": "<base64 32B Ed25519>"
}
```
> **Segurança:** A descoberta serve apenas para localizar IP/porta. Toda conexão é autenticada criptograficamente no handshake TCP usando chaves públicas pinadas (`Ed25519`).

---

## 2. Pareamento (QR Code e Fallback Manual por PIN)

### Payload do QR Code (JSON UTF-8)
```json
{
  "v": 1,
  "ip": "192.168.1.100",
  "tcp": 47890,
  "udp": 47891,
  "pc_pub": "<base64 32B Ed25519>",
  "token": "<base64 32B segredo aleatório único>",
  "name": "MEU-PC"
}
```
- Cada sessão de pareamento no PC gera um `token` aleatório de 32 bytes e um `pin` de 6 dígitos (expira em 120s ou após 1 uso).
- No modo `pair_pin` (entrada manual de IP + PIN de 6 dígitos), a chave de pareamento é derivada como:
  `pin_key = SHA-256("AISYNC-PIN-V1:" || pin_utf8 || server_pub_32B)`

---

## 3. Handshake Autenticado (TCP)

Todos os frames TCP (durante e após o handshake) usam prefixo de tamanho:
`[length: u32 big-endian][payload: length bytes]` (máximo 16 MiB).

### Passo 1 — `client_hello` (Android → PC)
```json
{
  "type": "client_hello",
  "proto": 1,
  "mode": "pair",
  "device_name": "Android",
  "client_pub": "<base64 32B Ed25519>",
  "client_eph": "<base64 32B X25519>",
  "client_nonce": "<base64 32B>"
}
```
Valores de `mode`: `"pair"` (QR Code), `"pair_pin"` (IP + PIN), `"reconnect"` (dispositivo já pareado).

### Passo 2 — `server_hello` (PC → Android)
O PC gera `server_eph` (X25519, 32B) e `server_nonce` (32B) e calcula:
```text
T1 = SHA-256(
  "AISYNC-V1-TRANSCRIPT" ||
  client_pub (32B) ||
  client_eph (32B) ||
  client_nonce (32B) ||
  server_pub (32B) ||
  server_eph (32B) ||
  server_nonce (32B)
)
server_sig = Ed25519_Sign(server_priv, T1)  // 64 bytes
```
Em `pair` ou `pair_pin`:
```text
server_pair_mac = HMAC-SHA256(key=pairing_key, msg="SERVER" || T1) // 32 bytes
```
PC responde:
```json
{
  "type": "server_hello",
  "pc_name": "MEU-PC",
  "server_pub": "<base64 32B Ed25519>",
  "server_eph": "<base64 32B X25519>",
  "server_nonce": "<base64 32B>",
  "server_sig": "<base64 64B Ed25519>",
  "server_pair_mac": "<base64 32B HMAC ou null>",
  "media_port": 47891,
  "modules": ["mic"]
}
```

### Passo 3 — `client_auth` (Android → PC)
O Android verifica:
1. Em `pair` / `reconnect`: `server_pub == pinned_pc_pub`
2. `Ed25519_Verify(server_pub, T1, server_sig)`
3. Em `pair` / `pair_pin`: `server_pair_mac` válido

Então calcula:
```text
T2 = SHA-256("AISYNC-V1-CLIENT-AUTH" || T1)
client_sig = Ed25519_Sign(client_priv, T2) // 64 bytes
client_pair_mac = HMAC-SHA256(key=pairing_key, msg="CLIENT" || T1) // em pair/pair_pin
```
Android envia:
```json
{
  "type": "client_auth",
  "client_sig": "<base64 64B>",
  "client_pair_mac": "<base64 32B ou null>",
  "modules": ["mic"]
}
```

### Passo 4 — Derivação de Chaves (`HKDF-SHA256`)
Ambos os lados calculam:
```text
shared_secret = X25519(local_eph_priv, remote_eph_pub)  // rejeitar se todos os 32 bytes forem 0
okm = HKDF-SHA256(salt=T1, ikm=shared_secret, info="AISYNC-V1-KEYS", len=136)

k_ctrl_c2s  = okm[0..32]    // Android -> PC (TCP)
k_ctrl_s2c  = okm[32..64]   // PC -> Android (TCP)
k_media_c2s = okm[64..96]   // Android -> PC (UDP)
k_media_s2c = okm[96..128]  // PC -> Android (UDP)
session_id  = u64_be(okm[128..136])
```
A partir daqui, **todos os frames TCP e pacotes UDP são criptografados**.
O PC envia o primeiro frame TCP criptografado:
```json
{
  "type": "ready",
  "session_id": "0123456789abcdef",
  "media_port": 47891,
  "modules": ["mic"]
}
```

---

## 4. Canal de Controle Criptografado (TCP)

Após o handshake, cada frame TCP possui payload:
```text
[seq: u64 big-endian (8 bytes)][ciphertext || Poly1305_tag (16 bytes)]
```
- Algoritmo: **ChaCha20-Poly1305** (RFC 8439)
- Nonce (12 bytes): `[0x00, 0x00, 0x00, 0x01 || seq_be_8B]`
- AAD (8 bytes): `seq_be_8B`
- `seq` inicia em `0` e incrementa estritamente `+1` por mensagem em cada direção.

### Mensagens de Controle (JSON)
- `{"type":"ping","t_us":123456789}` / `{"type":"pong","t_us":123456789}`
- `{"type":"module_cmd","module":"mic","cmd":"start","sample_rate":48000,"channels":1,"frame_ms":10}`
- `{"type":"module_cmd","module":"mic","cmd":"stop"}`
- `{"type":"module_cmd","module":"mic","cmd":"set_mute","muted":true}`
- `{"type":"module_cmd","module":"mic","cmd":"set_gain","gain":1.5}`
- `{"type":"module_event","module":"mic","event":"state","streaming":true,"muted":false}`
- `{"type":"disconnect","reason":"user"}`

---

## 5. Canal de Mídia em Tempo Real Criptografado (UDP)

Cada datagrama UDP segue o layout fixo de cabeçalho de **26 bytes** + corpo criptografado:

```text
Offset  Size  Campo
0       8     session_id    (u64 big-endian)
8       1     channel_id    (u8: 0x01=Mic, 0x02=Camera, 0x03=AudioReturn)
9       1     flags         (u8: bit0=muted/silence, bit1=end_of_stream)
10      8     seq           (u64 big-endian, estritamente crescente >= 1)
18      8     timestamp_us  (u64 big-endian, relógio monotônico do emissor)
26      N+16  ChaCha20-Poly1305(key=k_media_c2s, nonce, aad=header[0..26], plaintext)
```
- Nonce (12 bytes): `[0x00, 0x00, 0x00, 0x02 || seq_be_8B]`
- Proteção contra Replay: janela deslizante de 64 pacotes por sessão; pacotes com `seq == 0`, duplicados ou abaixo da janela são descartados antes do jitter buffer.

### Canal `0x01` — Microfone (v1)
- Formato: **PCM 16-bit Signed Little-Endian, 48.000 Hz, Mono**
- Duração padrão por pacote: **10 ms** = 480 amostras = **960 bytes**
- Tamanho total do datagrama UDP: `26 + 960 + 16 = 1002 bytes` (sem fragmentação IP/Wi-Fi).

### Canais Reservados (Futuro)
- `0x02` — **Câmera**: frames H.264/HEVC fragmentados com cabeçalho de sub-pacote.
- `0x03` — **Áudio de Retorno**: PC → Celular (ex: usar fone no celular para ouvir o PC).

---

## 6. Módulo Galeria & Arquivos (`gallery`, v1)

O módulo `gallery` opera integralmente sobre o **canal de controle TCP criptografado** (`ChaCha20-Poly1305` com frames JSON prefixados por tamanho), garantindo confidencialidade, autenticidade e entrega ordenada sem abrir novas portas.

> **Decisão de design (Base64 em rede local):** Os chunks binários de até **256 KiB** são codificados em Base64 (`data_b64`, ~342 KiB por frame JSON, bem abaixo do limite de 16 MiB). Em Wi-Fi local (5 GHz / LAN), o overhead de ~33% do Base64 é amplamente compensado pela simplicidade de reutilizar exatamente o mesmo framing JSON criptografado, sem estado de multiplexação binária e sem risco de dessincronizar o canal de controle (ping/pong, mute do microfone, cancelamentos).

### 6.1 Listagem da Galeria (PC → Android → PC)
- **PC → Android** (`module_cmd`):
```json
{
  "type": "module_cmd",
  "module": "gallery",
  "cmd": "list",
  "offset": 0,
  "limit": 40,
  "kind": "all"
}
```
  `kind`: `"image"`, `"video"` ou `"all"`.

- **Android → PC** (`module_event`):
```json
{
  "type": "module_event",
  "module": "gallery",
  "event": "gallery_list",
  "items": [
    {
      "id": "image:1024",
      "name": "IMG_20261218.jpg",
      "mime": "image/jpeg",
      "size_bytes": 2481920,
      "date_added_ms": 1797600000000,
      "width": 4000,
      "height": 3000,
      "duration_ms": null,
      "thumb_b64": "<JPEG ~256px em base64 ou null>"
    }
  ],
  "total": 152,
  "offset": 0,
  "limit": 40
}
```
  - `duration_ms` é preenchido apenas para vídeos (`null` para imagens).
  - Se a miniatura falhar para algum item, `thumb_b64` é `null` sem interromper a listagem.

### 6.2 Download (Android → PC)
1. **PC → Android** (`module_cmd`):
```json
{
  "type": "module_cmd",
  "module": "gallery",
  "cmd": "download",
  "id": "image:1024",
  "transfer_id": "550e8400-e29b-41d4-a716-446655440000"
}
```
2. **Android → PC** (`module_event`, repetido por chunk de até 256 KiB):
```json
{
  "type": "module_event",
  "module": "gallery",
  "event": "gallery_chunk",
  "transfer_id": "550e8400-e29b-41d4-a716-446655440000",
  "seq": 0,
  "data_b64": "<base64 dos bytes crus>",
  "eof": false
}
```
  - `seq` inicia em `0` e incrementa `+1` por chunk. Duplicados são ignorados; `seq` fora de ordem encerra a transferência com erro.
3. **Android → PC** (`module_event`, conclusão):
```json
{
  "type": "module_event",
  "module": "gallery",
  "event": "gallery_done",
  "transfer_id": "550e8400-e29b-41d4-a716-446655440000",
  "sha256_hex": "<64 hex chars>",
  "size_bytes": 2481920
}
```
  - O PC valida o SHA-256 calculado incrementalmente; se conferir, renomeia o `.part` para o arquivo final em `Downloads/AI Sync` (resolvendo colisões com ` (1)`, ` (2)`). Se divergir, apaga o `.part` e notifica erro.

### 6.3 Envio / Upload (PC → Android)
1. **PC → Android** (`module_cmd`):
```json
{
  "type": "module_cmd",
  "module": "gallery",
  "cmd": "upload_start",
  "transfer_id": "770e8400-e29b-41d4-a716-446655440000",
  "name": "documento.pdf",
  "mime": "application/pdf",
  "size_bytes": 512000,
  "sha256_hex": "<64 hex chars>"
}
```
2. **Android → PC** (`module_event`, pronto ou erro):
```json
{
  "type": "module_event",
  "module": "gallery",
  "event": "gallery_upload_ready",
  "transfer_id": "770e8400-e29b-41d4-a716-446655440000"
}
```
3. **PC → Android** (`module_cmd`, chunks de até 256 KiB):
```json
{
  "type": "module_cmd",
  "module": "gallery",
  "cmd": "gallery_chunk",
  "transfer_id": "770e8400-e29b-41d4-a716-446655440000",
  "seq": 0,
  "data_b64": "<base64 dos bytes crus>",
  "eof": false
}
```
4. **PC → Android** (`module_cmd`, fim do envio):
```json
{
  "type": "module_cmd",
  "module": "gallery",
  "cmd": "gallery_done",
  "transfer_id": "770e8400-e29b-41d4-a716-446655440000"
}
```
5. **Android → PC** (`module_event`, após verificar SHA-256 e publicar no MediaStore):
```json
{
  "type": "module_event",
  "module": "gallery",
  "event": "gallery_upload_done",
  "transfer_id": "770e8400-e29b-41d4-a716-446655440000",
  "saved_uri": "content://media/external/downloads/42",
  "name": "documento.pdf"
}
```
  - Destinos no Android: imagens em `Pictures/AI Sync`, vídeos em `Movies/AI Sync`, demais arquivos em `Download/AI Sync` (MediaStore Downloads na API 29+ com fallback para Downloads do app em API 26–28). Colisões recebem ` (1)`, ` (2)`.

### 6.4 Cancelamento e Erros (Bidirecional)
- **Cancelamento (PC → Android)**:
```json
{
  "type": "module_cmd",
  "module": "gallery",
  "cmd": "cancel",
  "transfer_id": "550e8400-e29b-41d4-a716-446655440000"
}
```
  Válido tanto para downloads (`Android → PC`) quanto para uploads (`PC → Android`). Limpa arquivos temporários e interrompe o streaming entre chunks.
- **Erro (Android → PC)**:
```json
{
  "type": "module_event",
  "module": "gallery",
  "event": "gallery_error",
  "transfer_id": "550e8400-e29b-41d4-a716-446655440000",
  "message": "Permissão de acesso à galeria negada no celular."
}
```
  `transfer_id` é opcional (pode ser `null` em erros de listagem/permissão).

