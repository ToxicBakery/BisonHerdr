# BisonHerdr — Agent Instructions

This file defines workspace-wide instructions and workflow rules for AI coding agents that work in the BisonHerdr repository (`bison-herdr`).

## 1. Definition of Done & Git Workflow (REQUIRED)

- **Zero-Warning Builds (Definition of Done):** Work is **not** complete until all relevant Gradle/Kotlin and Cargo/Rust builds and tests pass **with zero compiler, linker, or build warnings**. Fix all deprecation, unused-symbol, unchecked-cast, clippy, and build configuration warnings before considering any task done.
- **Use Git Worktrees & Pull Requests for All Changes:** Agents **must never** commit directly to `main`. All changes **must** be developed in an isolated `git worktree` on a dedicated branch and merged via a GitHub Pull Request (`gh pr create`) targeting `main`. Do not leave completed work uncommitted or unsubmitted.
- **Atomic, Verified Commits & PR Workflow:**
  1. Create an isolated worktree and branch from `main` for each logical unit of work (e.g., `git worktree add ../bison-herdr-<slug> -b <type>/<slug> origin/main`).
  2. Verify that all relevant builds and unit tests complete **without warnings** or errors before committing.
  3. Check `git status` and `git diff` to ensure only intended files are staged and no temporary files or plaintext secrets are included.
  4. Commit to the worktree branch with a clear, descriptive Conventional Commit message (e.g., `feat: ...`, `fix: ...`, `docs: ...`, `chore: ...`, `refactor: ...`).
  5. Push the branch to `origin` and open a Pull Request targeting `main` using `gh pr create`.
  6. Remove temporary worktrees (`git worktree remove`) once changes are merged.

## 2. Project Mission & Architecture

- **Mission:** Build **BisonHerdr** (`com.toxicbakery.app.bison`), a high-quality native Android tablet and foldable app for [Herdr](https://github.com/herdrdev/herdr) (against unmodified upstream Herdr servers) that:
  1. **Survives background moves and network changes** without loss of terminal state (`BisonSessionService` foreground service, pure-Kotlin Mosh UDP SSP backbone in `:core:mosh` with background park and 3-minute detach, `client_shell.surface.set` daemon lease (target; this version does not send it), and `NetworkCallback` UDP socket rebind plus lazy SSH control lane).
     - **Mosh UDP backbone (this version):** On direct Unix hosts with `mosh-server` and Herdr 0.9.0 or later, `MoshBootstrap` starts one `mosh-server` (`herdr terminal attach` after a UDP gate) for each visible pane. `:core:mosh` handles `AES-128-OCB` datagrams, SSP state sync, `MoshTerminal` diff emulation in Kotlin, `MoshSurfaceComposer`, and the hybrid `OrderedInputQueue`. When UDP is blocked or unavailable, the app uses the SSH endpoint path and shows the reason.
     - **Background surface lease (this version):** In `onStop`, the app turns off the lease of each connected machine. Mosh sessions park and send no datagrams unless a notification action wakes them; the app detaches all panes after 3 minutes so Herdr removes the size locks. On the SSH path, the client pauses its poll (`herdr api snapshot` and `pane.read`), and JSch sends a keepalive each 10 s while the session stays open. In this version, the app does not send `client_shell.surface.set`.
     - **Network change (this version):** On a network change, active Mosh sessions bind a new UDP socket to the new `Network` and send one datagram at once. The SSH control lane of a Mosh machine reconnects lazily (5 s settle in the foreground, or on an SSH-only operation or foreground move). If UDP gives no reply for 3 s while the SSH lane is live, the app switches the panes to `pane.read`. On an SSH endpoint machine, the app sends an SSH keepalive and runs `exec true` (3 s limit), and connects again at once when this check fails. On `onLost`, the app closes the SSH sockets.
  2. **Provides a strong, touch-first terminal experience as the primary input** ("Zen Canvas" terminal viewport (target: 96%+ of the screen; no code measures it), split-thumb modifier/navigation clusters, native Compose prompt composer, direct BSP split gestures, `MoshTerminal` in Kotlin for Mosh panes, and 120Hz `libghostty-vt` JNI rendering (planned; Compose draws the `PaneSurfaceFrame` cells in this version)).
- **Design Reference:** Always consult [`docs/plans/01-core-app-design.md`](docs/plans/01-core-app-design.md) and [`docs/plans/03-mosh-udp-backbone.md`](docs/plans/03-mosh-udp-backbone.md) before architectural, protocol, or module-graph changes.

## 3. Codebase Conventions

- **Root Package Namespace:** Use `com.toxicbakery.app.bison` as the root package across all modules (`:app:android`, `:core:*`, `:platform:*`, `composite`).
- **Strict Layered Module Graph:**
  - `:core:*` modules are Kotlin Multiplatform (`commonMain` / `commonTest`) and must **never** import from `:platform:*` or `:app:*`.
  - `:core:di` depends on `:core:common`, never the reverse.
  - `:core:fake-server` is wired into `:app:android` via `debugImplementation` only; release builds bind `NoDebugServer`.
- **Dependency Injection:** Use **Kodein** (`org.kodein.di`) across all modules (`coreDiModule`, `platformModule`, `screenModule`).
- **State Management:** Use unidirectional MVI (`BaseViewModel<State, Event, Action>`, `MutableStateFlow`, `StateMutation<State>`) and focused `*Delegate` classes.
- **License:** All new code in this repository is licensed under the **Apache License, Version 2.0** ([`LICENSE`](LICENSE)). Keep the dependency graph free of copyleft (GPL/AGPL) libraries.
