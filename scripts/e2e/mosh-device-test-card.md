# Manual device test card: Mosh UDP backbone (issue #22)

This card tests the Mosh UDP backbone (issue #22) on a physical Android device against a real
Herdr host. Automated CI tests run against `mosh-server` and Herdr on `127.0.0.1`, but CI cannot
test a minified release APK on a device, a real Wi-Fi to cellular change, Android 17 local network
access, CPU sleep, or the actual `SO_RCVBUF` size that the device kernel grants.

Fill in the result tables at the bottom of this card before you move pull request 15 out of Draft.

## Equipment

- An Android phone or tablet with Android 12 (API 31) or later, Wi-Fi, and cellular data (5G or
  LTE).
- For Card C (Target SDK 37 LAN check): a device with Android 17 (API 37) on the same LAN as a
  Herdr host.
- A Unix Herdr host reachable over both Wi-Fi and cellular (for example over a public IP, WireGuard,
  or Tailscale) with:
  - `mosh-server` 1.4.0 or later on `PATH`.
  - Herdr 0.9.0 or later (`herdr --version`) with at least two workspaces or tabs and a split pane.
  - UDP ports `60000:61000` open between the device and the host.
  - `htop` or `vim`, plus a kitty-mode test program (for example `kitty +kitten show_key` or an
    interactive TUI that sets kitty keyboard flag 1).
- A computer with this repository, the Android SDK, and `adb`.

## Step 0: Build and install the minified release APK

1. Connect the device to the computer with `adb`.
2. Build the minified release APK with R8:

   ```bash
   ./gradlew :app:android:assembleRelease
   ```

   If `ANDROID_KEYSTORE_FILE` is set, install the signed release APK:

   ```bash
   adb install -r app/android/build/outputs/apk/release/android-release.apk
   ```

   If no release keystore is set on this computer, install the `benchmark` build, which uses the
   same R8 minify and resource shrink rules with the debug key:

   ```bash
   ./gradlew :app:android:installBenchmark
   ```

3. Open the app and open the host editor (`Add Herdr Host`).
4. Confirm that `Mosh only` is selectable under transport mode and that the `mosh-server` path
   field shows.

## Card A: Minified release build, connect, RTT, and R8 check

| Step | Action | Expected result |
| --- | --- | --- |
| A1 | Add the real Herdr host with transport mode `Auto (prefer Mosh)`. | The host saves cleanly. |
| A2 | Tap `Connect Host` and open the workspace terminal. | The top HUD pill shows `MOSH · UDP` and `RTT <n> ms`. The pane header shows the size lock mark (`size set by this tablet`). |
| A3 | Type `echo mosh-ok` and press Enter. | `mosh-ok` shows in the terminal pane. The RTT value updates from measured round trips. |
| A4 | Open the pane menu and tap `Refresh pane`. | The pane repaints cleanly over Mosh with no SSH reconnect. |
| A5 | On the host, run `pgrep -af mosh-server`. | One `mosh-server` runs for each visible pane on the screen, each with `herdr terminal attach`. |
| A6 | On the computer, run `adb logcat -d \| grep -iE "ClassNotFound\|NoSuchMethod\|VerifyError\|AbstractMethodError"`. | The command finds no line for `com.toxicbakery.app.bison`. |

## Card B: Wi-Fi to cellular change (foreground and background)

Before Card B, start a live output command in the focused pane (for example
`while true; do date +%T; sleep 1; done`) and watch `sshd` logins on the host (for example
`journalctl -u ssh -f` or `sudo tail -f /var/log/auth.log`).

| Step | Action | Expected result |
| --- | --- | --- |
| B1 | Keep the app in the foreground on Wi-Fi. Turn Wi-Fi off so the device moves to cellular. | The timestamps continue to update in the pane within 2 s. |
| B2 | Type text in a second pane (or stop the loop with Ctrl+C and type `echo cellular-ok` and Enter) during the first 3 s after the switch. | Output and text input work at once over Mosh. The `sshd` log shows no new SSH session during the first 5 s. |
| B3 | Wait 5 s to 9 s on cellular with the app in the foreground. | After the 5 s settle, `sshd` logs at most one new SSH control-lane session. The terminal panes stay live throughout. |
| B4 | Turn Wi-Fi back on while the app is in the foreground. | Output and input continue with no drop. At most one new SSH session opens after the 5 s settle. |
| B5 | Put the app in the background (press Home). Turn Wi-Fi off so the device moves to cellular. Wait 30 s and do no SSH-only action. | The `sshd` log shows zero new SSH sessions while the app is in the background. |
| B6 | Return the app to the foreground (within 2 minutes of step B5). | The Mosh panes update at once on the first UDP datagram with no full reconnect. The `sshd` log shows at most one new SSH control-lane session for the foreground move. |
| B7 | On a host or firewall that blocks UDP `60000:61000` (or temporarily add a firewall rule that drops UDP to those ports on the host), connect with `Auto (prefer Mosh)`. | Within 3 s, the app falls back to `SSH · TCP` (`poll <n> ms`) and shows the UDP blocked reason. No stale `mosh-server` stays on the host. |
| B8 | While connected on Mosh in the foreground, add a firewall rule on the host that drops UDP `60000:61000`, then switch Wi-Fi off to trigger a network change. | After the SSH control lane verifies live and UDP stays silent for 3 s, the panes switch to `pane.read` with the UDP blocked reason and the `mosh-server` processes stop. Remove the firewall rule after this step. |

## Card C: LAN host on a Target SDK 37 build

Run this card on an Android 17 (API 37) device connected to the same local network as a Herdr host
(for example `192.168.x.y`).

| Step | Action | Expected result |
| --- | --- | --- |
| C1 | Confirm the app targets SDK 37 (`adb shell dumpsys package com.toxicbakery.app.bison \| grep targetSdk`). | Output shows `targetSdk=37`. |
| C2 | Deny `ACCESS_LOCAL_NETWORK` in system app settings if already granted. Connect to the LAN Herdr host. | The app requests the local network permission. When denied, connect stops with the local network permission cause (or Mosh falls back with `Local network access is off`). |
| C3 | Grant `ACCESS_LOCAL_NETWORK` and connect to the LAN Herdr host again. | SSH and Mosh UDP both connect. The HUD shows `MOSH · UDP` and `RTT <n> ms`. |

## Card D: Curses program and kitty-mode program

| Step | Action | Expected result |
| --- | --- | --- |
| D1 | In a Mosh pane, run `htop` (or `vim`). Use Up, Down, Left, Right, Enter, and Esc. | Navigation keys and screen diffs draw cleanly with no garbled cells. |
| D2 | Type `ab`, then press Up, then type `c` rapidly inside `vim` or a key probe. | Keys arrive in strict order (`ab`, Up, `c`). |
| D3 | Close `htop` or `vim`. Start a kitty keyboard flag 1 probe in the Mosh pane. | The program enters kitty mode. |
| D4 | Press `Shift+Enter` (from a hardware keyboard or key input), then press `Esc` and `Ctrl+A`. | `Shift+Enter` arrives as `CSI 13;2u` over SSH `pane.send_keys`. `Esc` (`0x1B`) and `Ctrl+A` (`0x01`) arrive over Mosh as legacy bytes (known limit 1). |

## Card E: Hidden pane detach (15 s) and background detach (3 min, also in CPU sleep)

| Step | Action | Expected result |
| --- | --- | --- |
| E1 | Connect to a Herdr host with two tabs (Tab 1 and Tab 2). Confirm Tab 1 has a `mosh-server` process on the host (`pgrep -af mosh-server`). | Tab 1 pane has a live `mosh-server` and size lock. |
| E2 | Switch to Tab 2 and wait 20 s. Run `pgrep -af mosh-server` on the host. | The Tab 1 `mosh-server` detached and exited after 15 s. Only the visible Tab 2 pane has a `mosh-server`. |
| E3 | Put the app in the background (press Home) with the device awake (or on USB power). Wait 3 minutes 15 s. Run `pgrep -af mosh-server` on the host. | All `mosh-server` processes for this tablet detached and exited after 3 minutes. Herdr removed all pane size locks. |
| E4 | Return the app to the foreground. | The app starts fresh Mosh sessions for the visible panes and shows `MOSH · UDP` again. |
| E5 | Unplug USB, put the app in the background, lock the screen, and let the device enter CPU sleep for at least 4 minutes (or force Doze with `adb shell dumpsys deviceidle force-idle` on a test device). | After wake and return to the foreground, the app detects the background time (`>= 3 min`), stops any stale `mosh-server` by PID, and starts fresh Mosh sessions with no `pane in use on another device` error. |

## Card F: Actual `SO_RCVBUF` receive buffer size granted by the device

`Application.kt` sows `LogCatSeedling` only when `BuildConfig.DEBUG` is true. Use the debug build
to read the Arbor log line from `JvmDatagramPort`.

1. Install the debug build:

   ```bash
   ./gradlew :app:android:installDebug
   ```

2. Clear logcat and connect to a Mosh host:

   ```bash
   adb logcat -c
   ```

3. Read the granted `SO_RCVBUF` value and kernel cap:

   ```bash
   adb logcat -d -s JvmDatagramPort:D
   adb shell cat /proc/sys/net/core/rmem_max
   ```

| Step | Action | Expected result |
| --- | --- | --- |
| F1 | Read the `JvmDatagramPort` line in logcat. | Log prints `Mosh UDP socket for <ip>:<port>: requested SO_RCVBUF 8388608 bytes, granted <N> bytes.` Record `<N>` below. |
| F2 | Run a large screen paint (for example `seq 1 2000` or `cat` a large colored file) while connected over Mosh. | The full frame updates cleanly with no stall or dropped paint. |

## Acceptance checklist (issue #22)

Record Pass or Fail for each acceptance item of issue #22 before you mark PR 15 ready for review.

| # | Acceptance item | Source | Result (Pass / Fail) | Notes |
| --- | --- | --- | --- | --- |
| 1 | The app connects to an unmodified `mosh-server` and shows the terminal output. | Card A, CI | | |
| 2 | `negotiateBackbone` returns `ActiveBackbone.MoshUdp` only after the client decrypts a reply from `mosh-server`. | Card A, CI | | |
| 3 | The RTT on the backbone comes from measured round trips, not from a fixed value. | Card A, CI | | |
| 4 | After a Wi-Fi to cellular change, Mosh panes continue to show output and accept text input with no SSH reconnect; SSH reconnects only in the four defined cases. | Card B, CI | | |
| 5 | When the network blocks UDP, the app uses the SSH endpoint path and shows the reason. | Card B (B7, B8), CI | | |
| 6 | CI builds all code with zero native requirements added and runs tests against a real `mosh-server`. | CI | | |
| 7 | The code contains no GPL Mosh code, and each dependency has a permissive license. | Licensee CI + clean-room review | | |
| 8 | All Gradle and Cargo builds complete with zero warnings. | CI | | |

## Result record

Fill in one row for each card and add the completed record to PR 15.

| Card | Device and Android version | Herdr and `mosh-server` version | Granted `SO_RCVBUF` (bytes) | Result (Pass / Fail) | Notes |
| --- | --- | --- | --- | --- | --- |
| A | | | N/A | | |
| B | | | N/A | | |
| C | | | N/A | | |
| D | | | N/A | | |
| E | | | N/A | | |
| F | | | | | |
