# Changelog

## 0.5

A robustness release. The bridge now notices a computer that went away, repairs a tailnet node that stopped working, and can run without a visible notification.

### Added

- **Keepalive on the link to the computer.** A computer that sleeps, loses power or drops off its network without closing the link is detected after about a minute. KDE Connect then reconnects as soon as the computer is back, instead of waiting for TCP to time out after about two hours.
- **Health check of the tailnet node.** The bridge checks that its node is running and receiving from its relay. A node that fails for 3 minutes is restarted inside the app, at most every 10 minutes. The node keeps its identity and needs no login. The status shows the result in a new `health` line.
- **Key expiry warning.** The status shows when the node's tailnet key expires. A notification appears 14 days and 3 days before, and when it has expired.
- **Quick Settings tiles.** **KDEC Bridge** starts and stops the bridge; **TCP ADB** turns TCP ADB on and off. Long-press opens the app.
- **Hide status notification.** A button opens the **Bridge status** notification setting. With it off, the bridge keeps running and the tiles replace the notification's **Stop** button.
- **Status page.** An optional, read-only page on tailnet port 1765 shows the bridge's state and the last 100 event log lines to the computer, and only to the computer. Off by default.
- **Pause log.** When the bridge ran much later than expected, the event log says for how long, and whether the phone was asleep or the app was paused.
- **Self-test.** Buttons simulate a network change, a node restart and a process kill, and log the time to recovery.
- The event log names what started the service: the app, a tile, a reboot, an app update, the watchdog or Android.

### Fixed

- **A revoked ADB key went unnoticed on Wireless debugging.** With TLS 1.3, adbd refuses the app's certificate only after the handshake has completed on the app's side, so the refusal arrived as a plain TLS error. The app retried instead of showing the **TCP ADB needs your approval** notification. It now recognizes the refusal, and the **TCP ADB** tile opens the app to allow the key again.

### Changed

- Debug builds also include an x86_64 library, so that they run on emulators. Release builds are unchanged and contain arm64 only.
- The Go library builds and tests on a desktop. Tests run against an in-process test tailnet.

### Updating

Install over the existing app; settings are kept. To use the tiles, add them in the Quick Settings editor.

## 0.4

A reliability release. It addresses connections that did not come back by themselves after a network change, a restart or a long idle period.

### Fixed

- **The phone stayed unreachable after a network change.** On Android, the tailnet node cannot observe the network and re-reads its interfaces only every 10 minutes. The app now reports every network change to it, including changes underneath a connected VPN app, and the node looks for its new endpoints at once.
- **The app's ADB key stopped being trusted.** Android removes an ADB key that has not connected for seven days. The bridge used its key only to open the port after a restart, so the key could be gone by then, and the port stayed closed until the key was allowed again. While TCP ADB is on, the app now turns that timeout off. The new option **Keep ADB authorizations while TCP ADB is on** controls this; it is ticked by default and applies to all ADB authorizations on the phone. The app also checks its key every 12 hours and shows a notification if adbd refuses it.
- **Repeating lines filled the event log.** A connection attempt that keeps failing the same way is now logged at most every 10 minutes.
- **A stop from outside the app was recorded as a requested stop.** The bridge was then not restarted after a reboot or when the app was opened. Only **Stop bridge** and the notification's **Stop** action count as requested now.

### Added

- **Opening the ADB port on demand.** When `adb` or scrcpy connects from the tailnet and port 5555 is closed, the bridge opens it and holds the connection for up to 9 seconds, so the first attempt usually succeeds. If the port cannot be opened, further connections start a new attempt only after a pause of 1 to 30 minutes.
- **Retries.** A failed attempt to open the port is repeated after 15, 30, 60, 120 and 300 seconds, instead of waiting for the next 10-minute check.
- **Retry on unlock.** Android asks about an unknown Wi-Fi network only while the phone is unlocked. A refusal with the screen locked is tried again at the next unlock.
- **Wakelock while opening the port.** Attempts that start with the screen off no longer fail because the phone suspends halfway. The wakelock is held for the attempt only.
- **Watchdog.** A repeating alarm restarts the bridge if Android ended it. It does not wake the phone.
- **Notifications when action is needed.** A separate **Action needed** category reports an ADB key that has to be allowed again, a Wi-Fi network that has to be allowed for Wireless debugging, a pending tailnet login, and a restart that Android refused. Tapping the ADB notifications starts **Turn on TCP ADB**.

### Changed

- The app requests the `WAKE_LOCK` permission.
- While TCP ADB is on, Android's ADB authorization timeout is off unless **Keep ADB authorizations while TCP ADB is on** is unticked. The previous setting is put back when TCP ADB is turned off.
- To hide the status notification, turn off the **Bridge status** category rather than all of the app's notifications, so that **Action needed** notifications still appear.

### Updating

Install over the existing app; settings are kept. If the `adb` line in the status shows that the app's key is not allowed, tap **Turn on TCP ADB** and allow it again. See [docs/setup.md](docs/setup.md#10-allow-the-apps-adb-key).

## 0.3

- ADB over the tailnet for scrcpy: the bridge keeps adbd listening on TCP port 5555 and forwards it from the tailnet.
- The app's own ADB key, trusted through the "Allow USB debugging?" prompt or by pairing with Wireless debugging.
- The bridge restarts after an app update.

## 0.2

- First release: KDE Connect between a phone and a computer over a userspace Tailscale node, without using the phone's VPN slot.
