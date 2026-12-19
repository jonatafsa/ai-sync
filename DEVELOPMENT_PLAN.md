# Plano de Desenvolvimento — AI Sync

App pessoal para conectar seu **Android** ao **PC Windows** via Wi-Fi com **ultrabaixa latência**, **criptografia ponta a ponta (E2EE)** e **arquitetura modular** pronta para futuras integrações (Microfone agora → Câmera, Galeria, Transferência de Arquivos no futuro).

---

## Checklist de Etapas do Desenvolvimento

### Etapa 1 — Ambiente e Ferramentas de Build
- [x] Instalar Rust (`rustup` / `cargo` — toolchain GNU instalado em `D:\DevTools\Rustup`)
- [x] Configurar toolchain C/linker leve (`llvm-mingw` em `D:\DevTools\mingw` para economizar espaço no disco `C:`)
- [x] Instalar Microsoft OpenJDK 17
- [x] Instalar Android SDK Command-Line Tools (`platform-tools`, `build-tools;35.0.0`, `platforms;android-35` em `D:\DevTools\Android\Sdk`)
- [ ] Instalar e configurar VB-Cable (driver baixado em `D:\DevTools\VBCable\Pack` — aguarda execução como Administrador)

### Etapa 2 — Especificação do Protocolo e Segurança
- [x] Definir especificação completa do protocolo `AISYNC-1` ([protocol/SPEC.md](protocol/SPEC.md))
- [x] Definir canais extensíveis (`0x01` Microfone, `0x02` Câmera reservado, `0x03` Áudio retorno reservado, TCP Galeria/Arquivos reservado)
- [x] Criar vetores de teste criptográficos determinísticos compartilhados (Rust ↔ Kotlin)

### Etapa 3 — Motor PC em Rust (Core + Áudio + Criptografia)
- [x] Estruturar projeto Tauri v2 + Rust em `pc/src-tauri`
- [x] Implementar camada criptográfica (`Ed25519`, `X25519`, `HKDF-SHA256`, `ChaCha20-Poly1305`, janela anti-replay)
- [x] Implementar armazenamento seguro de identidade e dispositivos pareados (`trusted_devices.json`)
- [x] Implementar descoberta LAN (UDP Broadcast `47892`), servidor TCP criptografado (`47890`) e receptor UDP de mídia (`47891`)
- [x] Implementar Registro de Módulos extensível (`SyncModule`: `mic` ativo + contratos `camera` e `gallery`)
- [x] Implementar Módulo de Microfone (Jitter Buffer adaptativo, PLC simples, ganho, mute, cálculo de RMS/VU e telemetria)
- [x] Implementar saída de áudio WASAPI Low-Latency (`AudioSink`, detecção automática do `CABLE Input` / VB-Cable)

### Etapa 4 — Interface Desktop Windows (Tauri v2 + React + TypeScript)
- [x] Criar UI moderna (tema escuro) com dashboard ao vivo (`tsc && vite build` validado)
- [x] Tela/modal de pareamento por QR Code + PIN de 6 dígitos + gerenciamento de dispositivos confiáveis
- [x] Controles do microfone em tempo real: seletor de saída virtual, mute sincronizado, ganho, perfil de latência (10 / 20 / 40 ms)
- [x] Medidor de voz (VU Meter), latência/jitter em ms, perda de pacotes e status da criptografia E2EE
- [x] Assistente de verificação/otimização do VB-Cable (48 kHz / buffer reduzido)
- [x] Ícone na Bandeja do Sistema (System Tray) para rodar em segundo plano
- [x] Cards/estrutura pronta para módulos futuros (Câmera, Galeria)

### Etapa 5 — Aplicativo Android Nativo (Kotlin + Jetpack Compose)
- [x] Estruturar projeto Android Gradle + Kotlin + Jetpack Compose em `android/`
- [x] Implementar camada criptográfica 100% compatível com o PC (`BouncyCastle`: `Ed25519`, `X25519`, `HKDF-SHA256`, `ChaCha20-Poly1305`)
- [x] Implementar armazenamento seguro de chaves e PCs pareados (`EncryptedSharedPreferences`)
- [x] Implementar cliente de descoberta LAN, handshake TCP criptografado e transmissor UDP de baixa latência
- [x] Implementar arquitetura modular (`SyncModule`: `MicModule` ativo + stubs `CameraModule` e `GalleryModule`)
- [x] Implementar captura de áudio ultrabaixa latência (`AudioRecord` `PERFORMANCE_MODE_LOW_LATENCY`, 48 kHz PCM16, 10 ms) + `NoiseSuppressor` + `AcousticEchoCanceler` + ganho
- [x] Implementar `ForegroundService` (tipo `microphone`) com `WakeLock` + `WifiLock (LOW_LATENCY)` + notificação com botão rápido de Mutar/Desconectar (funciona com tela bloqueada)
- [x] Implementar UI Material 3: Scanner de QR Code, fallback IP + PIN, reconexão automática, botão grande de Microfone/Mute, VU meter e controles de voz

### Etapa 6 — Testes, Compilação e Entrega
- [x] Executar testes unitários em Rust (criptografia, handshake, replay window, jitter buffer — 3/3 OK)
- [x] Executar testes unitários em Kotlin (validação cruzada bit a bit dos vetores criptográficos com o Rust — 100% OK)
- [x] Compilar aplicativo PC Windows (`pc/ai-sync-pc.exe` Release otimizado 8,34 MB + `WebView2Loader.dll`)
- [x] Compilar aplicativo Android (`android/app/build/outputs/apk/debug/app-debug.apk` 19,21 MB)
- [x] Documentar guia rápido de uso e configuração ótima no Windows / Discord ([README.md](README.md))

### Etapa 7 — Módulo Galeria & Arquivos (v1 Bidirecional)
- [x] Especificar protocolo `gallery` bidirecional sobre canal TCP criptografado em [protocol/SPEC.md](protocol/SPEC.md)
- [x] Implementar `GalleryModule.kt` no Android: listagem paginada via `MediaStore` (`Images` + `Video`), miniaturas JPEG ~256 px, download em chunks de 256 KiB com SHA-256 e cancelamento
- [x] Implementar recebimento PC → Android no `GalleryModule.kt`: validação SHA-256, publicação no `MediaStore` (`Pictures/AI Sync`, `Movies/AI Sync`, `Download/AI Sync`) com resolução de colisão ` (1)`
- [x] Configurar permissões Android (`READ_MEDIA_IMAGES`, `READ_MEDIA_VIDEO`, `READ_MEDIA_VISUAL_USER_SELECTED`, `READ_EXTERNAL_STORAGE` até API 32) + botão de permissão e indicador de transferência na `MainActivity`
- [x] Implementar `modules/gallery.rs` no PC Rust: remontagem `.part`, verificação SHA-256, sanitização de nomes, fila por direção (1 ativa por direção), envio em chunks 256 KiB e comandos Tauri (`gallery_list`, `gallery_download`, `gallery_upload`, `gallery_cancel`, `gallery_open_folder`, `gallery_pick_files`)
- [x] Criar testes unitários Rust de galeria (sanitização, duplicados/fora de ordem, verificação SHA-256/colisão e geração de chunks de upload)
- [x] Criar aba **Galeria & Arquivos** na UI do PC (grade de miniaturas, filtro Fotos/Vídeos/Todos, paginação "Carregar mais", download com progresso/cancelar, área de arrastar-e-soltar + botão de envio para o celular)
- [x] Atualizar [README.md](README.md) com guia de uso da Galeria & Arquivos
- [x] Validar build completo final (`build-pc.ps1` e `build-android.ps1` — 100% OK)

---

## Resumo da Arquitetura

### Por que VB-Cable otimizado + WASAPI Low-Latency?
- Drivers de áudio no kernel do Windows exigem assinatura digital EV + WHQL da Microsoft (~US\$ 300–500/ano); sem ela, ativar *Test Signing Mode* quebra anti-cheats de jogos.
- O VB-Cable é assinado, gratuito e compatível com todos os jogos. O atraso padrão ocorre apenas pelo buffer de fábrica (7168 samples). Ajustando para **48 kHz / buffer reduzido** e alimentando-o via **WASAPI Low-Latency em Rust**, a latência total via Wi-Fi fica em **~18–35 ms** (muito abaixo de fones Bluetooth).
- A camada de áudio no PC fica isolada atrás de uma interface `AudioSink`, permitindo trocar por um driver WaveRT próprio no futuro sem alterar o app.

### Orçamento de Latência Alvo (Wi-Fi Local)
| Etapa | Latência |
|---|---|
| Captura Android (`AudioRecord` Low-Latency, 48 kHz, frames 10 ms) | ~5–10 ms |
| Criptografia ChaCha20-Poly1305 (960 B) | < 0,1 ms |
| Rede Wi-Fi local (UDP sem fragmentação, 1002 B) | ~1–4 ms |
| Descriptografia + Jitter Buffer adaptativo no PC | ~10 ms |
| Saída WASAPI Low-Latency → Cabo Virtual → Discord | ~3–10 ms |
| **Total estimado** | **~18–35 ms** |

### Segurança (E2EE)
- **Pareamento**: QR Code com segredo único de 256 bits (ou PIN de 6 dígitos) + pinagem de chave pública `Ed25519`.
- **Sessão**: Handshake autenticado com **X25519 efêmero** (Forward Secrecy) + **HKDF-SHA256**.
- **Dados**: Todos os frames TCP e pacotes UDP criptografados e autenticados com **ChaCha20-Poly1305** + proteção anti-replay por janela deslizante.
