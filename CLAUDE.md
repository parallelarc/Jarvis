# Jarvis (`jarvisd` + Visor Android Hardware Bridge)

Android client for Meta Ray-Ban Display glasses paired with the macOS `jarvisd` central daemon.
The phone speaks the glasses' protocol over Bluetooth (LE L2CAP, RFCOMM) and Wi-Fi Direct, acting as a thin hardware peripheral bridge to `jarvisd`, which connects directly to the shared macOS Codex App-Server Daemon.

## Modules

- `core/protocol`: wire format, ciphers, handshake messages. Plain JVM.
- `core/transport`: LE L2CAP, RFCOMM and TCP byte pipes, and the wire log.
- `core/session`: the link: handshake, channel mux, reconnect ladder.
- `core/identity`: owner key store, svc36 trust, Meta login (`token/`), change owner (`provision/`).
- `core/connection`: `GlassesConnection` and `GlassesState`, svc100 canary, svc28 device status, `Teleprompter`, `Shutter`.
- `core/media`: airship (svc20) file receiver, svc18 capture list, `MediaImport`, and `GlassesConfig`.
- `core/settings`: glasses settings over svc31 and RLDrive (svc33), `settings_ui.json`, contacts.
- `core/assistant`: upstream assistant protocol (`svc15`) and `CustomWakeWord.streamContinuous` (wideband Opus mic streaming with automatic ~60s rollover).
- `app/.../jarvis`: `JarvisBridge` (single persistent multiplexed WebSocket to `jarvisd`) and `JarvisUi` (Home card & runtime settings).
- `server/jarvis`: `jarvisd.py` (Starlette single-port hub), `speech_engine.py` (Zipformer + SenseVoice + MLX Qwen3-TTS Serena), `codex_hub.py` (shared Unix-socket Codex client & Master Thread binding), `mcp_glasses.py`, `mcp_orchestrator.py`, and `jarvis.sh`.

## Working on it

- Keep local credentials (`secrets/`), model weights, media, logs and signed APKs outside Git.
- The Android application ID remains `com.macedonga.visor.lab` for in-place upgrade compatibility.
- Do not hardcode certificates or tokens into APK `BuildConfig` validation; connection URL and Bearer token are runtime-configurable in `JarvisBridge`.

## Verification Commands

```sh
export JAVA_HOME="$HOME/Library/Caches/visor-build/jdk21/Contents/Home"
./gradlew :core:assistant:testDebugUnitTest :app:testDebugUnitTest :app:assembleDebug :app:assembleRelease
(cd server/jarvis && "$HOME/Library/Caches/visor-build/p1/venv/bin/python" -m unittest discover -v)
```

## Key Protocol Notes

- EndLinkSetup UUIDs must be RFC 4122 v4: `(b[6] & 0xf0) == 0x40`, `(b[8] & 0xc0) == 0x80`.
- Only the opening frame carries service id and message type. Continuations report 0 and are padded.
- Framing is `4 + length`, not `header_len + length`.
- Trust is signed with `NONEwithECDSA` over a prehashed digest, coordinates fixed at 32 bytes, `s` low-half.
- Airship: accepting or refusing a file must end with a drop on type 7, or the glasses' send queue stalls.
- Display teleprompter (`svc28` StartApp `35`) renders native UTF-8 Chinese cleanly at `28 sp` in paged mode without requiring Meta AR manifest tokens.
- `svc15` `EV_CAPTURE_CONTROL (394)` sends an empty `6101` right after the `6106` header, and caps each take at ~60s with a second `6101`; `CustomWakeWord.streamContinuous` ignores the opening marker and automatically chains takes across 60s boundaries.
