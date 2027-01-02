# BisonHerdr

**BisonHerdr** (`com.toxicbakery.app.bison`) is a high-performance, native Android tablet and foldable terminal workspace and multi-machine coding-agent control center powered by [Herdr](https://github.com/herdrdev/herdr).

It is designed around two core principles:

1. **Survive Background Moves and Network Changes** — A foreground service keeps Mosh UDP sessions and SSH control sessions open when you switch apps or when the tablet sleeps. On hosts with `mosh-server` and Herdr 0.9.0 or later, each visible pane uses Mosh (`AES-128-OCB` over UDP) with no SSH reconnect on a Wi-Fi to cellular change. On SSH-only hosts or networks that block UDP, the app uses the SSH endpoint path, checks each session on a network change, connects again at once on failure, and keeps the last terminal state on the screen.
2. **A Strong, Touch-First Terminal Experience as the Primary Input** — The app does not shrink a desktop TUI onto the tablet, and touch is a main input. The terminal is an edge-to-edge native Compose canvas with ergonomic split-thumb controls, direct touch gestures, and a native prompt composer. With these controls, you can operate interactive shells, TUIs, and AI coding agents on a tablet.

---

## Core Goals

### 1. Resilience: Survive Backgrounding & Roaming
Traditional SSH clients on Android drop connections when you switch apps to inspect a browser preview, lock the tablet, or walk from Wi-Fi to 5G. BisonHerdr uses a layered lifecycle and transport design to keep each session open, and to connect again quickly when a network change closes it:

- **Android Foreground Service (`specialUse`)**: `BisonSessionService` keeps the transport sockets open while you use browsers, docs, or other apps. The ongoing notification has a *Disconnect All* action. When a coding agent on a real host goes to `Blocked` or `Done`, the app shows an agent alert ([issue #53](https://github.com/ToxicBakery/BisonHerdr/issues/53)). The alert also comes while the app is in the background. In the background, the app keeps one `events.subscribe` stream open through `herdr remote-api-bridge`. This stream sends no data while no agent changes. An agent alert has *Approve*, *Reject*, and *Reply* actions. Each action goes to the host over SSH, and a failed action shows its cause. The service stops itself when the app stays in the background for 30 s with no connected machine and no connection in progress.
- **Mosh UDP SSP Backbone and Background Park**: On direct Unix hosts with `mosh-server` and Herdr 0.9.0 or later, the pure-Kotlin Mosh client (`:core:mosh`) starts one `mosh-server` with `herdr terminal attach` for each visible pane. Each session encrypts UDP datagrams with `AES-128-OCB`, binds new sockets on network changes, and parses host diffs with `MoshTerminal` in Kotlin. Hybrid input sends text and standard keys over Mosh and mode-dependent keys over SSH `pane.send_keys` with an order barrier. In the background, each session parks and sends no datagrams unless a notification action wakes it, and the server stops about 40 s after the last client datagram. The app detaches hidden panes after 15 s and all panes after 3 minutes in the background so Herdr removes the pane size locks. When UDP is blocked, `mosh-server` is absent, or a machine uses a ProxyJump bastion, the app uses the SSH endpoint path and shows the reason. Speculative local echo is a follow-up item.
- **Background Surface Lease**: When `ON_STOP` fires, the app turns off the surface lease of each connected machine. Mosh sessions park, and the SSH client pauses its poll (`herdr api snapshot` and `pane.read`). Only the agent alert stream stays open while the SSH session is live, and it sends no data while no agent changes. When `ON_START` fires, the app shows the last frame at once. A parked Mosh session wakes on one UDP datagram (or starts fresh sessions after 3 minutes in the background), and an SSH endpoint machine reads the new state on the next poll. This version does not send `client_shell.surface.set` to the Herdr server.
- **Network Change Handler (`ConnectivityManager.NetworkCallback`)**: `BisonSessionService` watches the default network and gives each `Network` to the transport manager. For a Mosh machine, each active session opens a new UDP socket bound to that `Network` and sends one datagram at once, so terminal output and text input continue with no SSH reconnect. Its SSH control lane reconnects lazily: after 5 s of a stable network in the foreground, on an SSH-only operation, or on a move to the foreground. If UDP gives no reply for 3 s after a network change while the SSH lane is live, the app switches the panes to `pane.read` with a reason and tries Mosh again at the next network change. For an SSH endpoint machine, on `onAvailable` and `onLinkPropertiesChanged`, the app checks each connected machine a maximum of one time each second with an SSH keepalive and `exec true` (3 s limit), and connects again at once on failure. On `onLost`, the app closes the SSH sockets so no attempt waits for a TCP timeout.
- **Reconnect Loop with Backoff**: When an SSH session closes, the app connects again in the background and shows *Reconnecting…* (or *control lane offline* on a Mosh machine while Mosh panes stay live). The loop waits 1, 2, 4, 8, 16, and then 30 s between failed attempts, with a random jitter of up to 25 percent. It tries again only after a network failure. A changed host key, a failed login, or a missing key stops the loop and shows the cause. After a reconnect, the app sends the queued prompts, and an SSH endpoint machine reads the surface again while the surface lease is on.

### 2. Primary Input: Touch-First Terminal Experience
On a tablet, touch and the on-screen keyboard (or folio keyboard) are first-class inputs. BisonHerdr replaces tiny text-mode chrome with native, ergonomic touch controls:

- **Zen Canvas (Edge-to-Edge Pane Area)**: On Mosh machines, each visible pane attaches with `herdr terminal attach`, and `MoshTerminal` parses host diffs into a `PaneSurfaceFrame` with no Herdr borders. On SSH endpoint machines, the app reads each visible pane with `pane.read`. The app shows no Herdr sidebar or tab bar. The panes use all of the area between the top HUD and the thumb bar. A compact top HUD shows workspace and tab pills, agent attention badges, and a connection pill with measured Mosh RTT (`RTT n ms`) or SSH poll time (`poll n ms`).
- **Split-Thumb Ergonomic Floating Clusters**: Docked at the bottom-left (`Esc`, `Tab`, `Ctrl`, `Alt`, `^C`, `^B`, `/`, `|` by default) and bottom-right (`←`, `↓`, `↑`, `→`, `Enter`, and a drag trackpad for the arrows) corners, with the `Prompt` pill between them. The clusters are right under your thumbs when you hold a tablet in landscape, and the center viewport stays clear.
- **Native Prompt & Command Composer**: An expandable card above the thumb keys with a multi-line text field, so the Android IME gives voice dictation, swipe typing, and autocorrect. You select the target: the focused pane, the first agent of the snapshot, or a broadcast. The app sends the prompt as a paste with `pane.send_input`, and Enter 300 ms later with `pane.send_keys`.
- **Direct BSP Touch Manipulation**: Drag pane dividers with snap points (25% / 33% / 50% / 67% / 75%), and double-tap a divider to set its split to 50%. Double-tap a pane to zoom or unzoom it (`pane.zoom`), and pinch with two fingers to change the font size.
- **Text Selection, Copy & Paste**: A long press selects a word, a path, or a full URL, also when it goes across rows. Drag to select more text, or move the two handles. A small toolbar near the text has `Copy`, `Paste`, and `Select all`. With a mouse, drag to select, and press the secondary button for the toolbar. `Ctrl+Shift+C` and `Ctrl+Shift+V` work on a hardware keyboard, and the mouse wheel and the touchpad scroll the pane.
- **Native Compose Canvas**: `TerminalSurfaceCanvas` draws the cells of each `PaneSurfaceFrame` in Compose, with box-drawing geometry, 24-bit TrueColor, and 19 curated themes. On the Mosh path, `MoshTerminal` (a pure-Kotlin VT emulator in `:core:mosh`) parses server diffs into copy-on-write screen states for `MoshSurfaceComposer`. The app sets no frame rate: Compose draws a new frame when the cells change. **Gruvbox Dark** is the default theme, and **OLED Pitch Black** is a battery-saver theme.

---

## Architecture Overview

| Layer | Technology | Responsibility |
| :--- | :--- | :--- |
| **UI & Ergonomics** | Compose Multiplatform + Material 3 | `TerminalSurfaceCanvas`, BSP split-tree layout, split-thumb clusters, agent command drawer, multi-machine fleet screen |
| **Shared Client Logic** | Kotlin Multiplatform (`commonMain`) + Kodein DI | Unidirectional MVI state stores, session lifecycle orchestration, SSH host management, theme & keymap persistence |
| **Terminal & Transport Core** | Kotlin (`:core:mosh`, `:core:protocol`, `:platform:android:ssh`) + [JSch](https://github.com/mwiede/jsch) + BouncyCastle | Pure-Kotlin Mosh UDP SSP client (`AES-128-OCB` via BouncyCastle, `SspTransport`, `MoshTerminal`, `MoshSurfaceComposer`, hybrid `OrderedInputQueue`) with per-pane `mosh-server` + `herdr terminal attach` and lazy SSH control lane. SSH transport over JSch (`herdr api snapshot` and `herdr remote-api-bridge` on persistent `sh` channels) serves control RPCs and the automatic SSH fallback path. `:core:protocol` holds the Herdr Endpoint Generation 1 models and `SurfaceDeltaAssembler`. |
| **Remote Host Daemon** | [Herdr](https://github.com/herdrdev/herdr) (`herdr api snapshot` / `remote-api-bridge`) | Unmodified remote daemon providing persistent workspaces, BSP panes, PTY multiplexer, coding-agent status detection (`claude`, `codex`, `gemini`, `aider`, `opencode`), and JSON-RPC control plane |

For the complete technical specification, transport state machine, and implementation roadmap, see the **[Core App Design Document](docs/plans/01-core-app-design.md)**.

---

## Repository Structure

- [`docs/plans/01-core-app-design.md`](docs/plans/01-core-app-design.md) — Comprehensive architecture, UX, transport, and phased implementation plan.
- [`rust/`](rust/README.md) — `herdr-protocol`, a standalone Apache-2.0 Rust reference crate for the Herdr wire types. Gradle does not build it, and the app does not use it.

---

## License

This project is licensed under the **Apache License, Version 2.0** — see the [LICENSE](LICENSE) file for details.
