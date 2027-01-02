# Jarvis for iPhone

[简体中文](README.md) · [Xcode project](Jarvis.xcodeproj) · [Connector protocol](../docs/sdk/07-jarvisd-bridge-and-mcp-api.md)

This SwiftUI companion targets iOS 17 and later. It reads status and conversation history from an authorized Jarvis Connector. Android still handles glasses pairing, recording, speech output and the display. The iPhone companion never opens the exclusive `/ws/bridge` session or sends instructions.

## Try the offline demo

On a Mac with Swift 6 and macOS 14 or later, run the following commands from the repository root. The Mac window uses the same SwiftUI sources as the iPhone app. The demo uses local examples without loading credentials or contacting a host.

```sh
cd ios
swift run Jarvis --demo
```

- **Home** shows the host, Android relay and glasses state. A disconnected device does not display stale battery readings.
- **Chats** groups the latest 80 turns into voice segments, newest first. Search questions, answers and tool names. Select text in a detail view to copy it. In a real connection, tap a recording or picture to retrieve it. Leaving the detail view or backgrounding the app pauses playback.
- **Profile → Language** switches immediately between Follow system, 简体中文 and English. The preference persists. Actual questions and answers keep their original language. Only the phone in charge of the glasses controls their display language.

You can also start the offline demo from an unconfigured app. Exit it to return to setup.

## Connect a host

Use **Connect to host** with an authorized HTTPS origin and a certificate trusted by the system. Enter just the origin, optionally including a port, for example `https://jarvis.example.org:18770`. Enter its authorized access token separately. **Verify and connect** checks the server before saving the pair in the local Keychain, accessible when unlocked on this device only. Changing a host requires re-entering its token. A failed edit leaves the previous connection intact.

Use **Profile → Test connection** or pull to refresh. During a temporary outage the current in-memory history remains available. Changing or forgetting the host, or terminating the process, clears the in-memory history. **Remove connection** leaves server history, pairing and other devices unchanged.

The existing Linux automatic pairing path provisions a self-signed certificate and a phone-specific token for the bound Android phone. This version cannot import those credentials or replace that binding. Use the demo if that is your only endpoint. Live access requires a separately authorized endpoint trusted by the iPhone.

The [client](Sources/Jarvis/Connector.swift) sends bearer credentials in the Authorization header and permits only these HTTPS GET requests. It rejects redirects and does not fall back to HTTP. A read-only client does not narrow the permissions granted to a token on the server.

| Route | Purpose | Client limit |
| --- | --- | --- |
| `/api/v1/status` | Host status and Android device reports | 2 MiB |
| `/api/v1/history?limit=80` | Recent turns with voice segments | 10 MiB |
| `/api/v1/recordings/{name}` | Selected recording | 24 MiB each |
| `/api/v1/photos/{name}` | Selected image | 24 MiB each |

## Build and check

Open `Jarvis.xcodeproj` with Xcode 16 or later, select the Jarvis scheme, then choose an iPhone or simulator. Physical devices require a signing team and an available bundle identifier. The project includes no preset signing identity, live address or token.

```sh
# In ios/
./test.sh
JARVIS_PREVIEW_DIR="$PWD/.build/previews" ./test.sh --filter renderExamples
swift build -c release

# Requires full Xcode and an iOS SDK
xcodebuild -project Jarvis.xcodeproj -scheme Jarvis \
  -destination 'generic/platform=iOS Simulator' CODE_SIGNING_ALLOWED=NO build
```

The [test script](test.sh) uses Swift Testing and adds the bundled framework paths when running with standalone Command Line Tools. A local URLProtocol fixture intercepts requests. The second command renders bilingual samples offscreen with NSHostingView on macOS.

**Validation scope.** The [repository build checks](../.github/workflows/build.yml) run the Swift tests on macOS and build the unsigned app for the iOS Simulator with Xcode. Tests cover fixture requests, recovery, stale responses, localization and project membership. Verify Keychain access, certificate trust, media playback, audio routing, background recovery and Dynamic Type on an authorized iPhone.

## Next device work

An independent, revocable [host authorization flow](../docs/sdk/07-jarvisd-bridge-and-mcp-api.md#1-鉴权与网络接入点) should preserve the Android binding. Before direct glasses support, verify [identity](../core/identity/), [sessions](../core/session/) and a supported [transport](../docs/sdk/01-transport-and-airshield.md) on an authorized test device. Then test microphone routing, display sleep and recovery, background behavior and [media transfer](../docs/sdk/04-camera-and-media-pipeline.md). This build does not access the iPhone photo library or filesystem.

[Jarvis waveform](App/Assets.xcassets/AppIcon.appiconset/Jarvis.png) · [Design system](../core/design/README.md) · [License](../LICENSE)
