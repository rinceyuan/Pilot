# Pilot

<p align="center">
  <strong>Native Android Remote-Control Client for GitHub Copilot CLI</strong>
</p>

<p align="center">
  <img alt="Platform" src="https://img.shields.io/badge/Platform-Android%208.0%2B%20(API%2026%2B)-3DDC84?logo=android&logoColor=white" />
  <img alt="Kotlin" src="https://img.shields.io/badge/Kotlin-Jetpack%20Compose-7F52FF?logo=kotlin&logoColor=white" />
  <img alt="Protocol" src="https://img.shields.io/badge/Protocol-AHP%20v1.1.0%20%2B%20AWPS-0969DA" />
  <img alt="Release APK" src="https://img.shields.io/badge/Release%20APK-~2.8%20MB%20(R8)-2EA043" />
  <img alt="License" src="https://img.shields.io/badge/License-MIT-blue" />
</p>

<p align="center">
  <strong>English</strong> | <a href="README_CN.md">简体中文</a>
</p>

**Pilot** is a native Android client (Kotlin + Jetpack Compose) purpose-built for **remotely controlling GitHub Copilot CLI sessions from your phone**.

No port forwarding, reverse tunnels, or public IPs required. Pilot connects directly to your machines running Copilot CLI through GitHub Mission Control + Azure Web PubSub (AWPS) reliable transport and **Agent Host Protocol (AHP v1.1.0)** — giving you real-time streaming, tool approval, steering, photo attachments, diff review, and cross-host session switching on the go.

---

## Key Features

### 1. Multi-Host Fleet & Instant Cold Start
* **Unified Multi-Host Management**: Automatically discovers all online Copilot CLI hosts and reconciles cloud sessions against live host `listSessions` state (distinguishing active vs. sleeping sessions).
* **Cross-Host Completion & Attention Badges + Deep-Link OS Notifications**: While backgrounded, chatting in another session or in the image studio, sessions on other hosts that finish (`Completed`) or pause for approval/input (`Needs attention`) both light up an in-app badge and post a per-session Android notification (`Completed` / `Needs attention`) — tapping the notification jumps directly into that target session.
* **Cold-Start Snapshot Cache**: Caches the last session/host list locally (with HPKE keys stripped) so the home screen renders immediately on launch while fresh data streams in silently.
* **Fast Switching, Pinning & Remote Creation**: Tap the chat title bar to open the quick session switcher; pin cloud tasks or local-only sessions; browse remote directories (`resourceList` / `extensions/listProjects`) to create, rename, archive, or destroy sessions remotely.

### 2. End-to-End Security & Weak-Network Resilience
* **Hardware-Backed OAuth Token Encryption**: OAuth tokens are encrypted at rest via **Google Tink (`AES256_GCM`)** wrapped by **Android Keystore**, with `allowBackup="false"` and Android 12+ `dataExtractionRules` / `backup_rules` excluding all `SharedPreferences` from cloud backup and device-to-device transfer.
* **HPKE End-to-End Authentication**: Seals OAuth tokens to each host's public key using `DHKEM_X25519_HKDF_SHA256 + HKDF_SHA256 + AES_256_GCM` (`copilot-sealed.v1`), with automatic silent re-authentication on RPC `-32007`.
* **Sub-Second Network Handoff Recovery**: Listens to Android `ConnectivityManager.NetworkCallback` to trigger AWPS `reconnectionToken` + AHP `reconnect` delta replay within 350 ms on Wi-Fi ↔ 5G switches without waiting for heartbeat timeouts.
* **Bidirectional 900 KiB Auto-Chunking & Delivery Confirmation**:
  * Inbound `ChunkReassembler` + outbound `ChunkEncoder` (auto-splits payloads > 921,600 bytes into `kind: "chunk"`, up to 32 MiB) so multi-image uploads, long prompts, or large plans never trip AWPS's 1 MiB frame limit;
  * Full-chunk `ackId` confirmation automatically rolls back optimistic messages and restores your input draft on relay rejection or timeout.
* **>32 MiB Session Incremental Takeover**: When a session snapshot exceeds AWPS's 32 MiB ceiling, seamlessly falls back to cloud history backfill + incremental `reconnect` streaming + `extensions/readPendingMessages` queue recovery.

### 3. Complete Mobile Control Loop
* **Tool Call Approval & Steering**: Allow/deny in one tap, edit tool parameters inline (`editedToolInput`) before approving, deny with structured guidance (`userSuggestion`), toggle `Approve All` (`extensions/setSessionApproveAll`), interrupt, or resume (`chat/turnResume`).
* **Rich Markdown & Tool Outputs**: Renders GFM tables (horizontal scroll + header/striped rows), horizontal-scrollable code blocks with language headers and one-tap copy, left-accented blockquotes, clickable `[label](url)` and bare URLs, headings/rules/italic/strikethrough, and `SelectionContainer` partial text selection — alongside inline unified diffs, sub-agent summaries, and on-demand `resourceRead` expansion for truncated outputs.
* **Photo Attachments & Interactive Prompts**: Pick & compress photos from your gallery as `embeddedResource` attachments; full support for `ask_user` forms, plan rejection feedback, and cross-device draft sync (`chat/draftChanged` / `chat/inputAnswerChanged`).
* **Plan & Changeset Review**: View/edit/clear session Plan Markdown (`extensions/updatePlan` / `deletePlan`) and Todo checklists; inspect unified Changeset diffs and invoke remote changeset actions (`invokeChangesetOperation`).
* **Host Diagnostics & Recovery**: Three-segment context token breakdown, compaction checkpoints (`extensions/listCheckpoints` / `readCheckpoint`), linked GitHub PRs/Issues, live MCP server status, background tasks/Autopilot progress, plus one-tap **Repair Sandbox** (`extensions/repairSandbox`) and **Force Dispose Terminal** (`extensions/forceDisposeTerminal`).

### 4. Android Native Notifications & Live Updates
* **Android 16/17 Live Updates & HyperOS Super Island**: Foreground keep-alive service surfaces live execution status, approval prompts, and context usage.
* **Lock-Screen & Notification Actions**: High-priority approval alerts include native **Allow / Deny** buttons; interactive prompts attach Android `RemoteInput` **Direct Reply** so you can answer without opening the app. While that chat is open in the app, these alerts go quietly to the notification shade (no heads-up banner or sound).
* **Adaptive Portrait/Landscape Layout & Haptics**: Split-pane landscape composer and `LocalHapticFeedback` tactile cues on key control actions.

See [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) for detailed protocol handshake and reconnect internals.

---

## Requirements & Building

* **JDK**: 17+
* **Android SDK**: `compileSdk 37` (or adjust to your installed SDK), `targetSdk 36`, `minSdk 26`
* **Gradle**: Wrapper included (`src/gradlew` / `src/gradlew.bat`), Gradle 9.x

### Local Build & Verification

```bash
cd src
# Point to your Android SDK (or create src/local.properties with sdk.dir=...)
export ANDROID_HOME=/path/to/Android/Sdk

# Run Android Lint static checks (use .\gradlew.bat on Windows)
./gradlew lintDebug

# Build R8-minified Release APK (~2.8 MB)
./gradlew assembleRelease
```

Local builds reuse the warm Gradle daemon; add `--no-daemon` only for one-off CI builds.

Output APK: `src/app/build/outputs/apk/release/app-release.apk` (falls back to debug signing when no custom release keystore is configured, so local builds work out of the box).

### Optional Custom Release Signing

To sign `assembleRelease` with your own keystore, either create an untracked `src/keystore.properties`:

```properties
storeFile=/path/to/release.jks
storePassword=your-store-password
keyAlias=your-key-alias
keyPassword=your-key-password
```

or pass the equivalent environment variables: `PILOT_KEYSTORE_PATH`, `PILOT_KEYSTORE_PASSWORD`, `PILOT_KEY_ALIAS`, `PILOT_KEY_PASSWORD`.

---

## Authentication & Privacy

1. **Sign-in Options**:
   * **Browser Device Flow**: Authorizes via GitHub's public CLI OAuth App Client ID (`178c6fc778ccc68e1d6a`, no `client_secret`) using standard OAuth Device Flow;
   * **Paste Token**: Alternatively, run `gh auth token` on a signed-in workstation and paste the OAuth token directly.
2. **Security & Data Handling**:
   * All network traffic talks exclusively to official GitHub endpoints (`github.com` / `api.github.com`) and GitHub-issued Azure Web PubSub relays — zero third-party backends;
   * OAuth tokens are encrypted at rest with Android Keystore + Tink AES-256-GCM, excluded from cloud backups and device transfers, and HPKE-sealed before host authentication.

---

## Contributors

Thanks to everyone who has contributed to Pilot! Issues and pull requests are always welcome.

<a href="https://github.com/rinceyuan/Pilot/graphs/contributors">
  <img src="https://contrib.rocks/image?repo=rinceyuan/Pilot" alt="Contributors" />
</a>

---

## Disclaimer

This is an independent open-source community project built to improve mobile collaboration with GitHub Copilot CLI. It is not affiliated with or endorsed by GitHub or Microsoft. Please ensure your usage complies with applicable terms of service and your organization's security policies.

## License

[MIT](LICENSE)

