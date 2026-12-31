<p align="center">
  <img src="docs/logo/jarvis-arc.svg" width="104" height="104" alt="Jarvis Arc-HUD Logo" />
</p>

<h1 align="center">Jarvis</h1>

<p align="center">
  <strong>Wear your Codex session.</strong><br />
  An open-source voice & HUD companion for Meta Ray-Ban Display glasses that extends your desktop or cloud Codex main thread straight to your eyes and ears—even with your phone locked in your pocket.
</p>

<p align="center">
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-AGPL--3.0-29D8FF?style=flat-square&labelColor=0D121A" alt="License: GNU AGPL-3.0" /></a>
  <img src="https://img.shields.io/badge/Android-Kotlin%20%7C%20SDK%2037-29D8FF?style=flat-square&labelColor=0D121A" alt="Android Kotlin SDK 37" />
  <img src="https://img.shields.io/badge/Bridge-macOS%20%7C%20Ubuntu%2024.04-29D8FF?style=flat-square&labelColor=0D121A" alt="Bridge macOS and Ubuntu 24.04" />
  <a href="docs/MCP.md"><img src="https://img.shields.io/badge/MCP-16%20Glasses%20Tools-29D8FF?style=flat-square&labelColor=0D121A" alt="16 Glasses MCP Tools" /></a>
  <img src="https://img.shields.io/badge/Hardware-Meta%20Ray--Ban%20Display-29D8FF?style=flat-square&labelColor=0D121A" alt="Meta Ray-Ban Display" />
</p>

<p align="center">
  <a href="README.md">简体中文</a> · <strong>English</strong> · <a href="#quick-start">Quick Start</a> · <a href="#architecture">Architecture</a> · <a href="#mcp-device-tools">MCP Tools</a> · <a href="#try-the-hud-prototype-no-hardware-needed">HUD Prototype</a> · <a href="SECURITY.md">Security</a>
</p>

---

**Jarvis is not another standalone voice assistant.** It is a low-latency sensory extension of the Codex main thread already running on your Mac or Linux host.

Semantic understanding, code inspection, tool authorization, and agent orchestration stay inside Codex. Jarvis bridges **Meta Ray-Ban Display glasses**, an **Android companion app**, and a **host connector** so you can step away from your desk, inspect test reports by voice, photograph a whiteboard on demand, read structured cards and charts on the 600 × 600 lens HUD, and follow up hands-free.

## Highlights

- **Continuous Main Thread From Your Pocket** — Trigger with a custom wake phrase or a long press on the right temple while your phone stays locked. Replies are streamed as text clauses and synthesized offline on-device via NeuTTS (Mei) over Bluetooth, followed by wake-word-free follow-up turns.
- **600 × 600 Lens HUD & Full-Screen Reader** — Leave Jarvis open and say the wake phrase after the display sleeps. Wait for the ready tone before speaking. Closing Jarvis requires reopening it manually. No Meta login is required. When you open the full-screen **Jarvis** lens page, you get synchronized rich text, structured cards, trend/comparison charts, and interactive option pickers—manual paging immediately stops speech and keeps reading in control.
- **On-Demand Vision, Local-First Privacy** — Photos, videos, and dual-track Display Recordings captured by you stay local on your phone; gallery import never triggers cloud or host upload. Codex fetches or captures media strictly on demand via `jarvis_glasses` MCP over an isolated HTTP channel so large transfers never stall voice.
- **Zero-Config Roaming & Multi-Host Handoff** — Runs on both macOS and Ubuntu 24.04 (`systemd`). Over a private Tailscale tailnet, the Android app auto-discovers and follows the active host; switching between your Mac mini and MacBook is a single `jarvis start`. Public IPv6 TLS 1.2+ direct connections with automatic Tailscale fallback are also built in.
- **Multi-Device Reach (XiaoAI Smart Speaker)** — Alongside glasses, Jarvis includes an optional [XiaoAI speaker bridge](server/xiaoai/README.md) (Go device daemon + Node.js TLS gateway) that routes coding and Q&A turns into the same Codex main thread while keeping smart-home controls on XiaoAI's native path.
- **Minimal Companion App** — The Android app stays focused on device connectivity, searchable read-only conversation history with audio replay, dual-track recording compositing, wake-word enrollment, reasoning-effort sync, and encrypted pairing backups.

## Try the HUD Prototype (No Hardware Needed)

No Meta Ray-Ban Display on hand? Jarvis ships a zero-dependency **600 × 600 interactive lens simulator** that shares the exact CSS and orb animations used on the glasses. Open [`prototypes/lens/index.html`](prototypes/lens/index.html) directly in Chrome or any modern browser to explore wake animations, paging, cards, charts, and option selection:

```sh
# macOS
open -a "Google Chrome" prototypes/lens/index.html
```

See [prototypes/lens/README.md](prototypes/lens/README.md) for keyboard controls and walkthrough scenarios.

## Architecture

```mermaid
flowchart LR
    G["Meta Ray-Ban Display<br/>Wake · Mic · 600×600 Lens · Camera"]
    P["Jarvis App · Android<br/>AirShield/DataX · Offline TTS · Media & History"]
    H["Jarvis Connector · Mac / Linux<br/>Single-Port Bridge · Archive · Routing"]
    C["Codex Main Thread<br/>Reasoning · Authorization · Host Tasks"]
    M["jarvis_glasses MCP<br/>16 Device Tools"]

    G <-->|Bluetooth & On-Demand Wi-Fi| P
    P <-->|Tailscale / IPv6 TLS<br/>WebSocket + Isolated Media HTTP| H
    H <-->|Audio + Utterance Context / Streamed Text| C
    C <-->|Tool Calls & Real Receipts| M
    M <--> H
```

- **No Real-Time PCM Over WAN**: Everyday voice turns upload complete phone-encoded recordings with utterance timestamps/context and receive streamed text clauses for on-device synthesis—built to survive flaky mobile networks.
- **Full Technical Docs**: Most deep engineering docs are currently authored in Chinese alongside the codebase—see [SPEC](docs/SPEC.md), [Architecture](docs/ARCHITECTURE.md), [MCP Contract](docs/MCP.md), and the [SDK Index](docs/sdk/README.md).

## MCP Device Tools

Jarvis registers a single MCP server (`jarvis_glasses`) exposing **16 focused tools** so Codex decides when to listen longer, ask a clarifying question, inspect your surroundings, or push visuals to the lens:

| Group | Tools | Purpose |
| --- | --- | --- |
| **State & Voice** | `glasses_status`, `glasses_listen_again`, `glasses_ask`, `glasses_end_conversation` | Query device/HUD state, extend listening, ask voice/choice questions, cleanly end the current glasses session |
| **Lens HUD** | `glasses_hud_show`, `glasses_hud_page`, `glasses_show_image` | Render paginated text, navigate/close documents, push host screenshots or charts to the lens without Meta login |
| **Camera & Media** | `glasses_take_photo`, `glasses_get_photo`, `glasses_list_captures`, `glasses_record_video`, `glasses_get_video` | Capture photos/videos on demand, browse capture metadata, retrieve full-res originals or videos with audio tracks |
| **Phone gallery** | `phone_list_photos`, `phone_get_photo` | Find local images and screenshots by date and request a single JPEG copy after granting photo access |
| **Shared files** | `phone_list_files`, `phone_read_file` | Enable all-files access under Phone permissions → Shared files. Codex can search and read selected files or ranges only. |

## Quick Start

### 1. Install & Start Jarvis Connector (macOS or Ubuntu 24.04)

The installer bootstraps an isolated Python 3.12 runtime and SHA-256-verified Codex tooling, then runs a silent MCP check:

```sh
git clone https://github.com/parallelarc/Jarvis.git
cd Jarvis
./install.sh --start
```

Follow the terminal prompts to sign in to Codex and Tailscale and pair your phone. Afterwards, use `jarvis start`, `jarvis status`, `jarvis doctor`, and `jarvis update` (waits for idle before reloading). See [server/jarvis/README.md](server/jarvis/README.md) for Linux `systemd` appliances, multi-Mac handoff, and IPv6 TLS setup.

### 2. Build & Install the Android App

Requires **JDK 21**, **Android SDK 37**, and the bundled Gradle Wrapper:

```sh
./gradlew testDebugUnitTest :app:assembleDebug :app:assembleRelease
```

Provide your own PKCS12 signing credentials via environment variables for installable Release builds:

```sh
export JARVIS_KEYSTORE="/path/to/your-release.p12"
export JARVIS_KEYSTORE_PASSWORD="your-password"
export JARVIS_KEY_ALIAS="your-key-alias"
./gradlew :app:assembleRelease
```

For offline Mei voice synthesis, prepare the NeuTTS bundle first per [docs/sdk/03-voice-wake-and-audio.md](docs/sdk/03-voice-wake-and-audio.md#手机离线音色构建). Pair your glasses inside Jarvis App (or restore an encrypted pairing backup).

### 3. Connect & Talk

Before the first voice command, open **My → Wake word → Enroll my voice** on the phone and read the three prompts. The build bundles the models. New glasses recordings are submitted only after local speech detection and speaker verification succeed.

Sign both your Android phone and host into the **same personal Tailscale account**—Jarvis App discovers and follows the active host automatically (or configure direct IPv6 TLS under *Settings → Mac Connection → Advanced Network Settings*). Put on your glasses, say your wake phrase, and ask a read-only question about your workspace.

## Current Status & Honest Boundaries

Jarvis tracks 15 end-to-end user scenarios in [docs/SPEC.md](docs/SPEC.md) and maintains an item-by-item gap matrix in [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md#当前实现与差距):

- **Verified hardware target**: Meta Ray-Ban Display (`greatwhite`). Optional [XiaoAI speaker integration](server/xiaoai/README.md) is verified separately on speakers capable of running custom Linux binaries; non-display Meta glasses remain future scope.
- **Full-screen lens app** requires one-time registration with a matching signature and a local HTTPS compatibility certificate. Closing it disables wake responses.
- **Native write approvals**: While voice/choice questions work, destructive file edits or external sends should not yet rely solely on glasses confirmation.
- **Speech & media**: Transcription runs on the host environment; verifying how a specific Codex model consumes full video frames and audio tracks remains model-dependent.

## Security & Privacy

Jarvis is designed for **single-user self-hosting**:

- Local pre-commit hooks ([`.githooks/pre-commit`](.githooks/pre-commit)) block secrets, keystores, private keys, and personal media from entering Git.
- User-captured media stays on-device unless explicitly requested by Codex.
- Public IPv6 listeners enforce TLS 1.2+, strict `Bearer` authentication, and a minimal phone-only route allowlist; Linux bridge services run under hardened `systemd` sandboxing with `nftables` filtering.

Read **[SECURITY.md](SECURITY.md)** before exposing any network listener or reporting a vulnerability.

## Contributing & License

Contributions, field reports, and PRs are welcome! Please read **[CONTRIBUTING.md](CONTRIBUTING.md)** and enable local Git hooks (`git config core.hooksPath .githooks`) before committing.

- Licensed under **[GNU AGPL-3.0](LICENSE)**.
- The Android AirShield / DataX glasses protocol stack is derived from the open-source **Visor** project. See **[core/NOTICE.md](core/NOTICE.md)** for full attributions and bundled font licenses.
