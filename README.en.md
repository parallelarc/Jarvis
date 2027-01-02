<p align="center">
  <img src="docs/logo/jarvis-wave.svg" width="104" height="104" alt="Jarvis waveform" />
</p>

<h1 align="center">Jarvis</h1>

<p align="center">
  <strong>Bring your main Codex conversation to your glasses.</strong><br />
  Ask a question on Meta Ray-Ban Display, read or hear the answer, then follow up. Your phone can stay locked in your pocket.
</p>

<p align="center">
  <a href="README.md">简体中文</a> ·
  <a href="#architecture">Architecture</a> ·
  <a href="#quick-start">Quick start</a> ·
  <a href="#try-the-hud-prototype-no-hardware-needed">Try the prototype</a> ·
  <a href="#mcp-device-tools">Device tools</a> ·
  <a href="#security--privacy">Permissions and privacy</a>
</p>

## Architecture

Ask “How much faster was today’s build than Monday’s?” Your phone checks the speech locally and sends the recording to your host. Codex can inspect build logs you’ve authorized it to read. Your phone speaks the reply as it arrives and displays it on the glasses.

```mermaid
flowchart LR
    G["Meta Ray-Ban Display<br/>Mic · Lens · Camera"]
    P["Jarvis App · Android<br/>Link · Speech synthesis"]
    H["Jarvis Connector<br/>Mac or Ubuntu 24.04"]
    C["Main Codex thread<br/>Reasoning · Approval · Tasks"]
    M["jarvis_glasses MCP<br/>16 device tools"]
    G <-->|Bluetooth and on-demand Wi-Fi| P
    P <-->|Tailscale or IPv6 TLS| H
    H <-->|Audio and context · Streamed text| C
    C <-->|Tool calls and results| M
    M <--> H
```

<p align="center">
  <img src="docs/images/home-en.png" width="31%" alt="Ready for the wake word" />
  <img src="docs/images/answer-en.png" width="31%" alt="The build took 48 seconds less" />
  <img src="docs/images/choice-en.png" width="31%" alt="Choose whether to inspect the slowest step" />
</p>

*These examples use the actual display page with sample build data. Swipe to select an option and tap to confirm.*

The **glasses** handle audio, display and camera input. The [Android app](app/) uses the [device protocols](core/) to connect to them and manages speech, media and history. [Jarvis Connector](server/jarvis/) runs on your Mac or Linux host, where Codex continues the same main thread and calls tools as needed.

You can switch networks and keep talking as long as you reconnect to the same host. When you change hosts, your tasks, files and conversation stay on the first machine. Switch back to pick up where you left off. See [system design](docs/ARCHITECTURE.md) and [terminology](docs/SPEC.md#项目术语).

## Quick Start

You need **Meta Ray-Ban Display**, a phone running **Android 12 or later** and a **Mac or Ubuntu 24.04 host** that can run Codex. You can also [try the display in a browser](#try-the-hud-prototype-no-hardware-needed) without any hardware.

### 1. Install & Start Jarvis Connector (macOS or Ubuntu 24.04)

Run these commands on the machine where you want Codex to work. If you already have a checkout, run the last line from the repository root.

```sh
git clone https://github.com/parallelarc/Jarvis.git
cd Jarvis
./install.sh --start
```

First-time setup requires internet access and permission to read the repository. Both platforms support ARM64 and x86_64. Ubuntu also needs systemd and an account with sudo access.

The installer sets up uv, an isolated Python 3.12 environment, Codex CLI and the tool executors. Follow the prompts to sign in to Codex and Tailscale and link your phone. At startup, the connector checks the tool list and calls `glasses_status` without taking photos or playing audio. It can wait for the phone to connect.

### 2. Build & Install the Android App

Follow [Android Build and Deployment](#android-build-and-deployment) to install a signed build. **The Jarvis pairing wizard works without the official Meta AI app.** Android Bluetooth pairing alone is insufficient. Jarvis also needs a pairing key the glasses accept.

- **Moving to a new phone?** While the old phone is connected, go to **Profile → Pairing backup → Back up glasses pairing only**. Set a password and save the encrypted file. On the new phone, choose **Restore from a backup → Restore glasses pairing only**. Select the file, enter the password and follow any Android Bluetooth prompts. A valid backup lets you reconnect without signing in to Meta again. Keep the original pairing until the new phone connects.
- **No valid backup?** Meta must issue a pairing credential. The repository does not include a Meta app configuration. If your build has none, select **Import pairing config**, open an authorized `.properties` file and sign in with the owner’s Meta account. Without a valid configuration, installing the APK alone cannot complete first-time pairing. See [pairing requirements and recovery](docs/sdk/06-settings-and-mobileconfig.md#眼镜配对与恢复).

A pairing-only backup contains the glasses identity. Accounts, voiceprints and host settings stay on the old phone. A reset or a change of owner may invalidate a backup.

- **Jarvis missing from the glasses’ app list?** Follow the [one-time registration steps](app/src/webProbe/README.md#真实对话试用). You need a release build with `-PwebProbe=true`, the same signing key and a separately imported HTTPS development certificate. You can switch back to a regular build afterward.
- **Change the display language** under **Profile → Language**. Choose **Follow system**, **简体中文** or **English**. Jarvis on the glasses follows the phone without changing your page, selection or conversation text. After an upgrade, reopen Jarvis from the glasses’ app list once to load the new page.

### 3. Connect & Talk

Sign in to the same Tailscale account on your phone and host. Open Jarvis on the phone. Under **Profile → Mac connection**, check the host name and address Jarvis found. Linux hosts appear here too.

For a paired cloud host, you can also set up [direct IPv6 over TLS](server/jarvis/README.md#ipv6-加密直连) in advanced network settings. Automatic mode tries IPv6 first and falls back to Tailscale on the same host.

### 4. Try a question and a follow-up

Under **Profile → Wake word**, choose [voice verification](docs/sdk/03-voice-wake-and-audio.md#本人声纹) or **Speech detection only**. To enroll, read three sentences and pass a separate fourth trial. **With speech detection only, Jarvis may submit someone else’s words as your request.** Your phone waits for a mode selection and a successful local check before sending speech.

1. Open Jarvis on the glasses. When the idle animation appears, say the wake word or press and hold the right temple. Wait for the rising two-note chime.
2. Say “Number one is mint. Number two is basil. Just tell me what number one is.” You should hear and see “mint.”
3. After the reply, ask “What about number two?” You should hear “basil.” Check both turns under **Chats** on the phone.

This test uses only what you just said. It needs no access to private files.

## Highlights

- **Read as you listen.** The display supports text, images, charts and choices. [Turning a page](docs/sdk/05-display-hud-and-virtual-band.md#手动阅读) stops playback so you can read at your own pace.
- **Show Codex what you see.** Ask the glasses to take a photo, record a video or find an older photo by time. The phone gallery can also combine both Display Recording tracks locally.
- **Return to a conversation.** Search **Chats**, jump to the original text or resume playback. Confirm a context reset while the host is idle to start a fresh main thread. Your history, recordings, media and settings stay available.
- **Connect a XiaoAI speaker.** XiaoAI handles home controls. You can send more complex questions and computer tasks to the same Codex thread. See [speaker setup](server/xiaoai/README.md) and [voice routing](server/xiaoai/ROUTING.md).

## Try the HUD Prototype (No Hardware Needed)

Download the repository and open [`prototypes/lens/index.html`](prototypes/lens/index.html) in a browser. Try waking Jarvis, following up, turning pages and confirming choices with sample data. The prototype runs without a host or glasses and never calls real tools. See the [keyboard shortcuts](prototypes/lens/README.md).

## Current Status & Honest Boundaries

| Goal | What to do |
| --- | --- |
| Resume after the display sleeps | If you left Jarvis open, try the wake word. If you exited, reopen the app manually. |
| Know when to speak | A rising two-note chime means the mic is ready. A short sound marks detected speech. A falling chime means Jarvis is thinking. |
| Interrupt or follow up | Turn the page to stop playback. Ask a follow-up when playback ends. Leaving the waiting screen does not cancel a task already running on the host. |
| Recover a missing reply | Give **Reconnecting** a moment. If you see **Still offline · Check phone**, check **Chats** for the previous result before checking the host connection. This helps avoid taking a second photo or repeating a task. |
| Approve an action | Select a response on the glasses. Follow any separate approval prompts on the host for file changes, outgoing messages or other actions. |

The supported device is Meta Ray-Ban Display. Glasses without a display are outside the current scope. Retrieving a video does not guarantee that the selected model can interpret both its picture and audio. See [supported scenarios](docs/SPEC.md#范围边界) and [remaining checks](docs/ARCHITECTURE.md#当前实现与差距).

### Manage the host

| Goal | Command |
| --- | --- |
| Identify the active host and check its connection | `jarvis status` |
| Check sign-in, dependencies, tools and the main thread | `jarvis doctor` |
| Install missing dependencies and start the connector | `jarvis start`. Starting another Mac takes over the connection. Wait for the current conversation to finish. |
| Update | `jarvis update`. An active host waits until idle before reloading. An offline host stays offline. |

Choose the terminal language independently with `JARVIS_LANG=en jarvis doctor` or `JARVIS_LANG=zh jarvis doctor`. See the [Connector guide](server/jarvis/README.md) for host handoff, Linux deployment and migration.

## Security & Privacy

Jarvis is designed for **single-user self-hosting**. Android controls the permissions on your phone. The tools exposed to Codex have the following scope.

| Data | Access and destination |
| --- | --- |
| Speech | After local checks pass, the phone sends the full utterance and relevant context to the bound host. The host archives recordings for search and playback. Speech detection alone may accept another speaker. |
| Glasses gallery | Importing shutter photos, video and dual-track recordings keeps them local. Media captured or retrieved at Codex’s request goes to the host for processing. |
| Phone gallery | Grant photo access separately to let Codex find local images and screenshots by time and fetch a JPEG copy of a selected image by ID. |
| Shared files | The shared files setting requests Android’s all-files access. Jarvis exposes only search and read operations on shared storage to Codex. The tools cannot write, delete or access other apps’ private directories. |

Public IPv6 connections require TLS 1.2 or later, a `Bearer` token and an allowlist of phone routes. The Linux cloud setup uses a restricted systemd service and nftables filtering. Read the [security and vulnerability reporting guide](SECURITY.md) and check your configuration before exposing a listener.

Keep credentials, private keys, signing files, actual device identifiers, personal audio and photos out of the repository. Enable the [local pre-commit check](.githooks/pre-commit) and review your changes.

## MCP Device Tools

Codex calls 16 tools through a single `jarvis_glasses` MCP server. The [tool contracts](docs/MCP.md) cover parameters, results, permissions and failure conditions.

<details>
<summary>View all 16 device tools</summary>

| Group | Tools | Purpose |
| --- | --- | --- |
| **State & Voice** | `glasses_status`, `glasses_listen_again`, `glasses_ask`, `glasses_end_conversation` | Query device/HUD state, extend listening, ask voice/choice questions, cleanly end the current glasses session |
| **Lens HUD** | `glasses_hud_show`, `glasses_hud_page`, `glasses_show_image` | Render paginated text, navigate/close documents, push host screenshots or charts to the lens without Meta login |
| **Camera & Media** | `glasses_take_photo`, `glasses_get_photo`, `glasses_list_captures`, `glasses_record_video`, `glasses_get_video` | Capture photos/videos on demand, browse capture metadata, retrieve full-res originals or videos with audio tracks |
| **Phone gallery** | `phone_list_photos`, `phone_get_photo` | Find local images and screenshots by date and request a single JPEG copy after granting photo access |
| **Shared files** | `phone_list_files`, `phone_read_file` | Search and sort by metadata, then read a selected file or byte range using its ID for this connection |

</details>

## Android Build and Deployment

Use **JDK 21**, **Android SDK 37**, the included Gradle Wrapper and `adb`. Set `JAVA_HOME` and `ANDROID_HOME`, add the platform tools to your path and work from the repository root.

**Prepare speech playback first.** To bundle the offline Mei voice, [prepare the models](docs/sdk/03-voice-wake-and-audio.md#手机离线音色构建) before building. Development builds without NeuTTS require the XiaoAI speech engine and an offline Chinese voice on the phone.

**First installation.** Use your own PKCS12 signing keystore and keep it for future upgrades. Replace the path and alias below, then enter the password in Bash. The key and keystore must share a password.

```bash
export JARVIS_KEYSTORE="/path/to/your-release.p12"
export JARVIS_KEY_ALIAS="your-key-alias"
read -r -s -p 'Keystore password ' JARVIS_KEYSTORE_PASSWORD
printf '\n'
export JARVIS_KEYSTORE_PASSWORD
./gradlew :app:assembleRelease
unset JARVIS_KEYSTORE_PASSWORD
```

Connect one phone with USB debugging authorized. Once the build succeeds, run `adb -d install app/build/outputs/apk/release/app-release.apk`.

**Upgrading a paired phone.** Keep the same package name and signing key. Never uninstall Jarvis or clear its data. Finish any active conversation first because Android restarts the app during replacement. With the maintainer signing setup, run [`app/deploy.sh`](app/deploy.sh). It transfers the APK, waits for three consecutive idle checks, installs it and verifies the result. It skips identical packages and stops if the signature differs or the app state cannot be verified.

Check the version, pairing and automatic reconnection. If the display page changed, [reopen and verify it](app/src/webProbe/README.md#本机验证). Developers can repeat the [CI checks](.github/workflows/build.yml) locally.

```sh
./gradlew testDebugUnitTest :app:assembleDebug :app:assembleRelease
```

## Documentation

Most detailed guides are currently in Chinese.

| Guide | What it covers |
| --- | --- |
| [Product specification](docs/SPEC.md) | Terms, 15 acceptance scenarios and scope |
| [Architecture](docs/ARCHITECTURE.md) | Responsibilities, interaction states and gaps by scenario |
| [MCP contracts](docs/MCP.md) | Definitions and checks for the 16 device tools |
| [Device and bridge SDK](docs/sdk/README.md) | AirShield, DataX, voice, camera, display, bridge API and troubleshooting |
| [Connector guide](server/jarvis/README.md) | Mac and Ubuntu setup, host handoff, IPv6 TLS, updates and migration |
| [Phone design system](core/design/README.md) | Theme, typography and font licenses |
| [Contributing](CONTRIBUTING.md) · [Project guidelines](AGENTS.md) | Workflow, commit rules, tests and collaboration |

## Contributing & License

Contributions, field reports, and PRs are welcome! Please read **[CONTRIBUTING.md](CONTRIBUTING.md)** and enable local Git hooks (`git config core.hooksPath .githooks`) before committing.

- Licensed under **[GNU AGPL-3.0](LICENSE)**.
- The Android AirShield / DataX glasses protocol stack is derived from the open-source **Visor** project. See **[core/NOTICE.md](core/NOTICE.md)** for full attributions and bundled font licenses.

<!-- When entry points, runtime requirements or capability boundaries change, check the introduction, quick start and Android build instructions against the actual workflow. Keep plans and implementation details in the linked guides. See AGENTS.md. -->
