# AI Sync — Microfone Wi-Fi de Ultrabaixa Latência e E2EE

Transforme seu celular **Android** em um microfone de **ultrabaixa latência (~18–35 ms)** para o seu **PC Windows** (Discord, jogos, reuniões, gravações) via **Wi-Fi local**, com **criptografia ponta a ponta (E2EE)** e **arquitetura modular** pronta para futuras integrações (**Câmera/Webcam**, **Galeria/Arquivos**).

---

## Como Usar (Passo a Passo Rápido)

### 1. Instalar e Otimizar o Microfone Virtual no Windows (VB-Cable)
1. Execute o instalador do **VB-Cable** como Administrador (`VBCABLE_Setup_x64.exe`, disponível em [vb-audio.com/Cable](https://vb-audio.com/Cable/)).
2. Reinicie o áudio do Windows (ou o PC) após a instalação.
3. **Otimização para Delay Mínimo (Recomendado):**
   - Abra `VBCABLE_ControlPanel.exe` como Administrador → menu **Options** → defina:
     - **Internal Sampling Rate**: `48000 Hz`
     - **Max Latency**: `1024 smp` ou `1536 smp` *(o padrão de fábrica é 7168 smp, que adiciona ~140 ms extras!)*
   - Nas Configurações de Som do Windows, garanta que `CABLE Input` e `CABLE Output` estejam em **48000 Hz**.
4. No **Discord** (Configurações → Voz e Vídeo):
   - **Dispositivo de Entrada**: selecione **`CABLE Output (VB-Audio Virtual Cable)`**.

### 2. Abrir no PC e Instalar no Android
1. **No PC**: execute o app **AI Sync** (compile com `build-pc.ps1` ou baixe o executável).
   - Ele detectará `CABLE Input` automaticamente.
   - Clique em **Parear Celular** para exibir o **QR Code** (e o **PIN de 6 dígitos**).
   - Se o Firewall do Windows perguntar, permita acesso em **Redes Privadas** (portas `47890` TCP, `47891` UDP, `47892` UDP).
2. **No Android**: instale o APK gerado em `android/app/build/outputs/apk/debug/app-debug.apk`.
   - Conecte no mesmo Wi-Fi do PC.
   - Toque em **Escanear QR** (ou **IP + PIN**) e conceda permissão de Microfone.
   - Pronto! Pode **bloquear a tela do celular** — o serviço em segundo plano mantém o áudio fluindo com `WakeLock` + `WifiLock LOW_LATENCY` e botão de **Mutar** direto na notificação.

---

## Segurança e Criptografia (`AISYNC-1`)
- **Identidade**: `Ed25519` persistente em cada dispositivo (pinagem TOFU no pareamento).
- **Sigilo Direto (Forward Secrecy)**: troca efêmera `X25519` + derivação `HKDF-SHA256` a cada sessão.
- **Criptografia de Dados**: `ChaCha20-Poly1305` AEAD em todos os frames TCP de controle e pacotes UDP de áudio, com janela deslizante anti-replay.
- Veja todos os detalhes técnicos em [protocol/SPEC.md](protocol/SPEC.md) e o progresso em [DEVELOPMENT_PLAN.md](DEVELOPMENT_PLAN.md).


---

## Robustez de Conexão

- **Leitura TCP cancel-safe (PC)**: o canal de controle roda com uma task de leitura dedicada alimentando um canal interno, então o ping de 1 s nunca interrompe a leitura no meio de um frame — sem risco de dessincronizar o protocolo.
- **Reconexão inteligente (Android)**: erros fatais de autenticação/pareamento (não autorizado, sessão expirada, identidade inválida) param o loop de reconexão na hora, com o motivo exibido na tela; falhas transitórias de Wi-Fi reconectam automaticamente.
- **Cancelar Reconexão**: durante a conexão/reconexão, o app mostra um botão para cancelar a tentativa.
- **Persistência durável**: identidade do dispositivo e PCs pareados são gravados com escrita síncrona, sobrevivendo a fechamentos abruptos do app.

## Capturas de tela

| PC (Windows) | Android |
|---|---|
| ![AI Sync no PC](docs/screenshots/pc.png) | ![AI Sync no Android](docs/screenshots/android.png) |

## Stack

- **PC**: Rust + Tauri v2 (UI em React/TypeScript), WASAPI de baixa latência, jitter buffer adaptativo
- **Android**: Kotlin + Jetpack Compose, `AudioRecord` low-latency, `ForegroundService` com WakeLock/WiFiLock
- **Protocolo**: `AISYNC-1` — Ed25519, X25519 + HKDF-SHA256, ChaCha20-Poly1305 (detalhes em [protocol/SPEC.md](protocol/SPEC.md))

## Licença

MIT — veja [LICENSE](LICENSE).
