<p align="center">
  <img src="docs/images/icon.svg" width="88" height="88" alt="">
</p>

<h1 align="center">KDEC Bridge</h1>

<p align="center">
  KDE Connect and scrcpy between an Android phone and a computer on another network,<br>
  without giving up the phone's VPN slot.
</p>

---

To connect a phone and a computer on different networks, the usual approach is to put both on a Tailscale network. On Android that requires the system `VpnService`, and only one VPN can be active at a time. If another VPN app holds the slot, KDE Connect on the phone cannot reach the computer, and `adb` and scrcpy on the computer cannot reach the phone.

KDEC Bridge removes the conflict. It runs a Tailscale node inside the app, in userspace and without a VPN interface, and carries two services over it:

- **KDE Connect.** The stock KDE Connect app sees the computer as a device on the local network. Pairing and encryption are unchanged.
- **ADB for scrcpy.** `adb` and [scrcpy](https://github.com/Genymobile/scrcpy) on the computer reach the phone by its tailnet name, on Wi-Fi or mobile data. The bridge keeps the phone's ADB port open across restarts.

<p align="center">
  <img src="docs/images/architecture.svg" width="100%" alt="On the phone, KDEC Bridge runs a userspace Tailscale node. KDE Connect connects to the bridge on loopback, and the bridge forwards the connection to kdeconnectd on the computer, with TLS end to end. adb and scrcpy on the computer connect to the phone's tailnet address on port 5555, and the bridge forwards the connection to adbd on loopback. A separate VPN app keeps the phone's VPN slot.">
</p>

## Contents

- [Features](#features)
- [How it works](#how-it-works)
- [Requirements](#requirements)
- [Quick start](#quick-start)
- [Configuration](#configuration)
- [Status and diagnostics](#status-and-diagnostics)
- [Transports](#transports)
- [Ports](#ports)
- [Battery use](#battery-use)
- [Privacy and security](#privacy-and-security)
- [Limitations](#limitations)
- [Building](#building)
- [Project structure](#project-structure)
- [Changelog](#changelog)
- [Support](#support)
- [License](#license)

## Features

### The bridge

- **Keeps the VPN slot free.** Runs alongside any VPN app.
- **No open ports.** Connects through Tailscale with NAT traversal. No port forwarding or relay server is required.
- **Encrypted in transit.** Over the tailnet, all traffic is carried inside WireGuard. KDE Connect's own TLS session also runs end to end, and the bridge cannot read it.
- **No root.** Works with the stock KDE Connect app and Android's own ADB daemon.
- **Low battery use.** Event-driven, with no polling. Nothing keeps the phone awake or wakes it while idle.
- **Follows the network.** Reports every network change to the tailnet node, which then looks for its new endpoints at once. Without the report, the node notices a change only at its next 10-minute check.
- **Recovers on its own.** Restarts after a reboot or an app update, and a watchdog restarts it if Android ends it. A tailnet node that stops working is restarted inside the app.
- **Tells you when it needs you.** A notification appears when only you can fix a problem, such as a tailnet login, an ADB key that has to be allowed again, or a tailnet key that is about to expire.
- **Runs without a visible notification.** The status notification can be turned off; the bridge keeps running. Quick Settings tiles start and stop it.
- **Shows its state on the computer.** An optional read-only status page on the tailnet reports the link, the tailnet node and the event log to the computer.
- **Tests its own recovery.** A self-test simulates a network change, a node restart and a process kill, and logs how long the bridge took to recover.

### KDE Connect

- **Works with the stock app.** No fork and no changes to the KDE Connect app.
- **Automatic identity setup.** Learns the computer's KDE Connect identity from the computer itself. Several computers can be used.
- **All plugins, including file transfer** in both directions.
- **Notices a computer that went away.** A computer that sleeps or loses its connection without closing the link is detected within about a minute, so KDE Connect reconnects as soon as the computer is back.

### ADB for scrcpy

- **Reach the phone from anywhere.** `adb connect` and scrcpy work over the tailnet, by the phone's tailnet name.
- **Stays on.** Opens the ADB port again after a restart, when Wi-Fi connects, or when USB debugging is turned back on. Failed attempts are repeated.
- **Opens on demand.** If `adb` or scrcpy connects while the port is closed, the bridge opens it and the connection goes through.
- **Keeps its key.** Android drops ADB keys that go unused for seven days. While TCP ADB is on, the bridge turns that timeout off, so its key is still trusted after the next restart. This can be switched off in the app.
- **One-time setup.** Allow the app's ADB key with one tap on the phone's "Allow USB debugging?" prompt, or pair it with Wireless debugging.
- **Simple to switch off.** **Turn off TCP ADB** closes the port on every network; **Turn on TCP ADB** opens it again.

## How it works

The bridge is a foreground service with an embedded Tailscale node. Each service uses the tailnet in its own direction:

| Service | Started by | Listeners on the phone | Other end |
|---|---|---|---|
| KDE Connect | KDE Connect on the phone | Loopback 1717 and 1739–1743, tailnet 1744–1764 for file transfers | `kdeconnectd` on the computer, port 1716 |
| ADB for scrcpy | `adb` or scrcpy on the computer | Tailnet 5555 | adbd on the phone, loopback port 5555 |

In both cases the bridge only forwards bytes. It takes no part in KDE Connect's TLS handshake or in ADB's authentication.

### KDE Connect

KDE Connect on Android opens its TCP connection to the address that sent it an identity packet, and it treats loopback as a local address. KDEC Bridge relies on this behavior:

1. The bridge sends the computer's identity packet to KDE Connect's UDP port, `127.0.0.1:1716`, advertising TCP port 1717.
2. KDE Connect connects to `127.0.0.1:1717`, where the bridge is listening.
3. The bridge forwards the connection to `kdeconnectd` on the computer over the tailnet.

```mermaid
sequenceDiagram
    autonumber
    participant K as KDE Connect (phone)
    participant B as KDEC Bridge
    participant C as kdeconnectd (computer)
    B->>K: Identity packet, UDP to 127.0.0.1:1716
    K->>B: TCP connect to 127.0.0.1:1717
    B->>C: TCP connect to computer:1716 over the tailnet
    Note over K,C: The bridge forwards bytes in both directions without inspecting them
    K->>C: Identity exchange and TLS handshake
    C-->>K: Encrypted KDE Connect session
```

The identity exchange and TLS handshake take place directly between KDE Connect and `kdeconnectd`, so existing pairings continue to work.

### ADB for scrcpy

adbd, Android's ADB daemon, listens on TCP port 5555 once it is switched to TCP mode, as `adb tcpip 5555` does. The bridge forwards the phone's tailnet port 5555 to it:

```mermaid
flowchart LR
    c["adb / scrcpy<br/>(computer)"] -->|"phone:5555<br/>over the tailnet"| l["Tailnet listener :5555<br/>(KDEC Bridge)"] -->|"127.0.0.1:5555"| d["adbd<br/>(phone)"]
```

Only an ADB client can switch adbd to TCP mode, so the bridge acts as one. Once adbd trusts the app's own ADB key, the bridge connects to adbd on the phone and sends the same request as `adb tcpip 5555`. Port 5555 then stays open on every network until the phone restarts or USB debugging is turned off.

**Allowing the app's key.** This is done once, in one of two ways:

- **From a computer.** Connect the phone by USB, run `adb tcpip 5555`, then tap **Turn on TCP ADB** and allow the "Allow USB debugging?" prompt with **Always allow** ticked.
- **By pairing with Wireless debugging.** No computer is needed. Open Settings and KDEC Bridge in split screen, tap **Pair device with pairing code** in Settings, and enter the code in the app.

**Keeping the port open.** While TCP ADB is on, the bridge checks port 5555 when the service starts (including after a reboot or an app update), when the phone joins a Wi-Fi network, when the phone is unlocked, when USB debugging is turned on, when `adb` or scrcpy connects from the tailnet, and every 10 minutes. If the port is closed, the bridge opens it again through Wireless debugging, and repeats a failed attempt after 15 seconds to 5 minutes. A connection that arrives while the port is closed is held for up to 9 seconds, which is usually enough for it to succeed. Opening the port needs:

- **Wi-Fi.** Android allows Wireless debugging only on Wi-Fi. Once port 5555 is open, it stays open on mobile data and on other networks.
- **A Wi-Fi network allowed for Wireless debugging.** Android asks once per network; tick **Always allow on this network**. On a network that is not allowed, Android refuses while the screen is locked and asks while it is unlocked.
- **USB debugging on.** Turning USB debugging off closes port 5555. The bridge never turns USB debugging on.

**Keeping the key trusted.** Android removes an ADB key that has not connected for seven days. The bridge needs its key only after a restart, which can be weeks apart, so the key would usually be gone by then. While TCP ADB is on, the app therefore turns that timeout off, which is the setting behind **Disable adb authorization timeout** in Developer options. It applies to every authorization on the phone, including your computer's. The option **Keep ADB authorizations while TCP ADB is on** controls this and is ticked by default; unticking it, or turning TCP ADB off, puts the previous setting back. The app also checks its key on port 5555 every 12 hours. If adbd ever refuses the key, the app shows a notification; allowing it again takes one tap while the port is still open.

**Turn off TCP ADB** closes port 5555 on every network, turns Wireless debugging off and stops the bridge from opening the port again.

[docs/architecture.md](docs/architecture.md) covers both services in detail: identity discovery, file transfer and link monitoring for KDE Connect, and the ADB client, key authorization and pairing protocol for ADB.

## Requirements

| | KDE Connect | ADB for scrcpy |
|---|---|---|
| Phone | The official [KDE Connect](https://kdeconnect.kde.org/) app, from Google Play or F-Droid | Developer options with USB debugging on. Android 11 or later for the bridge to open the port by itself |
| Computer | KDE Connect (`kdeconnectd`) running | `adb` and [scrcpy](https://github.com/Genymobile/scrcpy) |

Both services also need:

- **Phone:** Android 8.0 (API 26) or later on a 64-bit ARM (`arm64-v8a`) device.
- **Computer:** [Tailscale](https://tailscale.com/) installed and logged in.
- **Tailscale account:** the phone joins the same tailnet as the computer.

On Android 8 to 10, which have no Wireless debugging, ADB forwarding works, but port 5555 has to be opened with `adb tcpip 5555` from a computer after each restart.

KDEC Bridge is not on any app store. Download the APK from the [latest release](https://github.com/rnk-io/kdec-bridge/releases/latest), or build it from source as described in [Building](#building).

## Quick start

### The bridge

1. **Install the app.** Download the APK from the [latest release](https://github.com/rnk-io/kdec-bridge/releases/latest) and open it on the phone. To build it yourself instead, see [Building](#building).
2. **Find the computer's MagicDNS name.** On the computer, run:

   ```bash
   tailscale status --json | grep -m1 '"DNSName"'
   ```

   The name has the form `computer-name.your-tailnet.ts.net`. Omit the trailing dot.
3. **Configure the app.** Open KDEC Bridge, leave **Use Tailscale (tsnet)** checked, and enter the MagicDNS name as the computer address. Paste a Tailscale auth key, or leave the field empty to sign in from the app.
4. **Start the bridge.** If the status shows `LOGIN NEEDED`, tap **Authenticate tailnet** and approve the device.
5. **Allow background operation.** Tap **Exempt from battery optimization** and confirm.

### KDE Connect

6. **Pair.** Open KDE Connect on the phone. The computer appears as an available device; pair it as usual. Devices that were already paired reconnect automatically.

The banner turns green (`● CONNECTED`) once KDE Connect is linked.

### ADB for scrcpy

7. **Turn on TCP ADB and allow the app's key.** Connect the phone by USB and run `adb tcpip 5555` on the computer. In KDEC Bridge, tap **Turn on TCP ADB**, then tick **Always allow** on the "Allow USB debugging?" prompt and allow it. The `adb` line in the status changes to `on - :5555 open, forwarded from the tailnet`. To pair with Wireless debugging instead, see [docs/setup.md](docs/setup.md#10-allow-the-apps-adb-key).
8. **Connect from the computer,** using the phone's tailnet name, which is the **Tailnet node name** set in the app:

   ```bash
   scrcpy --tcpip=kdec-bridge.your-tailnet.ts.net:5555
   ```

   The USB cable is no longer needed.

[docs/setup.md](docs/setup.md) has the full walkthrough and troubleshooting for both services.

## Configuration

All settings are on the app's main screen, in the order listed.

| Setting | Description | Default |
|---|---|---|
| Use Tailscale (tsnet) | Selects the transport: userspace Tailscale when checked, plain TCP (`direct`) when unchecked. ADB forwarding needs tsnet | Checked |
| Computer address | tsnet: the computer's MagicDNS name. Direct: a LAN address or relay host | — |
| Tailscale auth key | Registers the phone as a tailnet node. Cleared after first use. Leave empty to sign in through the browser | Empty |
| Tailnet node name | Hostname the phone registers under, as shown in the Tailscale admin console. `adb` and scrcpy connect to this name | `kdec-bridge` |
| kdeconnectd port | Port on which `kdeconnectd` is reachable through the transport. Change only when a relay maps it elsewhere | `1716` |
| Reconnect interval | Seconds between KDE Connect reconnection attempts while disconnected (minimum 2) | `10` |
| Payload port offset | Added to file transfer ports when connecting. Only for relays that map 1739–1764 to another range | `0` |
| Proxy payload ports | Enables KDE Connect file transfer. When unchecked, all other plugins still work | Checked |

**Bridge and KDE Connect**

| Button | Action |
|---|---|
| Start bridge / Stop bridge | Starts or stops the background service. A stop from here is recorded as intentional |
| Authenticate tailnet | Opens the pending Tailscale login page. Only needed when no auth key was given |
| Learn computer identity | Asks the computer for its identity and stores it for the current address. This normally happens automatically. In tsnet mode the bridge must be running |
| Forget learned identity | Deletes the stored identity for the current address. Use this when the computer's KDE Connect identity has changed, for example after a reinstall |
| Inject once (test) | Sends a single identity packet to KDE Connect, for diagnostics |
| Exempt from battery optimization | Opens the system dialog. Required for reliable background operation |
| Hide status notification | Opens the setting of the **Bridge status** notification, where it can be turned off. See [Running without the notification](#running-without-the-notification) |

| Option | Description | Default |
|---|---|---|
| Status page for the computer | Serves a read-only status page on tailnet port 1765 to the computer set as the address. tsnet mode only. See [Status page](#status-page) | Unchecked |

**ADB for scrcpy**

| Button | Action |
|---|---|
| Turn on TCP ADB | Opens ADB on port 5555, forwards it from the tailnet and keeps it open. The first time, asks you to allow the app's ADB key |
| Turn off TCP ADB | Closes port 5555 on every network, turns Wireless debugging off and stops the bridge from opening the port again. KDE Connect is not affected |

| Option | Description | Default |
|---|---|---|
| Keep ADB authorizations while TCP ADB is on | Turns off Android's ADB authorization timeout, which removes keys that have not connected for seven days. Applies to all authorizations on the phone. The previous setting is put back when this is unticked or TCP ADB is turned off | Checked |

**Self-test**

| Button | Action |
|---|---|
| Simulate network change | Reports a network change to the tailnet node, as when the phone moves between Wi-Fi and mobile data |
| Restart tailnet node | Restarts the tailnet node inside the app, as the health check does |
| Simulate kill | Ends the app's process without a stop request, as Android does under memory pressure. Android starts the bridge again |

Each test writes its result to the event log: `PASS` with the time to recovery, or `FAIL` after 2 minutes.

## Status and diagnostics

### Status banner

The banner shows the KDE Connect link. TCP ADB has its own line in the status details.

```mermaid
stateDiagram-v2
    direction LR
    state "Killed by system" as Killed
    [*] --> Stopped
    Stopped --> Running: Start
    state Running {
        direction LR
        [*] --> Connecting
        Connecting --> Connected: Link up
        Connected --> Connecting: Link lost
    }
    Running --> Stopped: Stop
    Running --> Killed: Ended by Android
    Killed --> Running: Watchdog, app reopened or phone restarted
```

| Banner | Meaning |
|---|---|
| `● CONNECTED` | KDE Connect has a live link through the bridge |
| `○ CONNECTING…` | The service is running without a link: starting up, the computer is offline, or tailnet login is pending |
| `■ KILLED BY SYSTEM` | The service stopped without a request, usually because of Doze, memory pressure or a task killer. The watchdog restarts it within about 15 minutes of the phone being awake |
| `○ STOPPED` | Stopped from the app |

### Status details

| Field | Meaning |
|---|---|
| `mode` | `tsnet` or `direct` |
| `target` | Computer address and port |
| `listen` | Loopback port that KDE Connect connects to. If 1717 is taken, the service uses the next free port up to 1738 and advertises that one |
| `identity` | Identity in use, marked `[learned]` or `[not learned]`. Until an identity is learned, a placeholder is shown that cannot pair |
| `tailnet` | tsnet node state. Shows `LOGIN NEEDED` while authentication is pending |
| `health` | `ok`, or why the tailnet node is not working, for example `home relay not connected`. Shown while the bridge runs in tsnet mode |
| `key expiry` | When the tailnet node's key expires, and the days left |
| `started` | When the service started |
| `last beat` | Last heartbeat. After an unexpected stop, this is when the service was last running |
| `battery` | `exempt`, or a warning that Doze may stop the service |
| `adb` | `off`, `on - :5555 open, forwarded from the tailnet`, or why port 5555 is closed, for example `waiting for Wi-Fi` |
| `adb keys` | Whether Android keeps ADB authorizations, or after how many days without a connection it removes them |

The screen refreshes every second while it is open.

### Notifications

Besides the status notification, the app has an **Action needed** category for problems that only you can fix. Tapping the notification opens the app.

| Notification | Meaning |
|---|---|
| TCP ADB needs your approval | adbd no longer trusts the app's ADB key. Tapping starts **Turn on TCP ADB**, which asks you to allow the key again |
| Allow Wireless debugging on this Wi-Fi | Port 5555 is closed, and Android has not been told to allow Wireless debugging on this network. Tapping retries; tick **Always allow on this network** |
| Tailscale sign-in needed | The tailnet node has to be signed in, at first start or after its key expired. Tap **Authenticate tailnet** |
| KDEC Bridge stopped | Android ended the bridge and did not let the watchdog restart it. Opening the app restarts it |
| Tailnet key expires soon | The tailnet node's key expires within 14 days, then within 3 days, or has expired. Disable key expiry for the device in the Tailscale admin console, or re-authenticate after it expires |

### Running without the notification

Android shows a notification for every foreground service, and the bridge must be one to keep running. The notification can still be hidden:

1. Tap **Hide status notification** in the app.
2. Turn off the **Bridge status** category.

The bridge keeps running and is listed under **Active apps** at the bottom of Quick Settings. **Action needed** notifications are a separate category and still appear. Turning off all of the app's notifications also hides those, so turn off only **Bridge status**.

With the notification hidden, use the Quick Settings tiles in place of its **Stop** button.

### Quick Settings tiles

Add the tiles from the Quick Settings editor.

| Tile | Tap | Shows |
|---|---|---|
| KDEC Bridge | Starts or stops the bridge | `Connected`, `Connecting` or `Off` |
| TCP ADB | Turns TCP ADB on or off. Opens the app when the app's ADB key must be allowed first | `Port 5555` or `Off` |

Long-pressing either tile opens the app.

### Status page

With **Status page for the computer** checked, the bridge serves a read-only page on tailnet port 1765. Only the computer set as the address can open it; other tailnet devices get `403 Forbidden`.

```bash
curl http://kdec-bridge.your-tailnet.ts.net:1765/        # text
curl http://kdec-bridge.your-tailnet.ts.net:1765/json    # JSON
```

```
KDEC Bridge

version    : 0.5
bridge     : connected
mode       : tsnet
target     : computer-name.your-tailnet.ts.net
tailnet    : up as kdec-bridge
health     : ok
key expiry : 2027-06-14 (180 days)
adb        : on - :5555 open, forwarded from the tailnet
started    : 12-16 15:43:31
last beat  : 12-16 15:45:31 (just now)
battery    : exempt

Event log (newest last)
…
```

The page shows the same fields as the status details and the last 100 event log lines. It accepts only `GET` and `HEAD` and changes nothing on the phone.

### Event log

The event log is timestamped and stored in the app's private storage, so it survives the process being killed. Entries from the running service also go to logcat, where they can be read over USB:

```bash
adb logcat -s KdecBridge
```

**Bridge and KDE Connect**

| Message | Meaning |
|---|---|
| `service started by <source> (mode=…, target=…)` | The service started. The source is `app`, `tile`, `boot`, `app update`, `watchdog` or `Android (sticky restart)` |
| `tailnet up as <name>` | The tsnet node is authenticated and online |
| `forward :1717->1716 + payload :1739-1743` | Loopback listeners are ready |
| `reverse tailnet :1744-1764 -> loopback` | Tailnet listeners for transfers started by the phone are ready |
| `linked :1717 -> <target>` | KDE Connect connected through the bridge |
| `LINK UP` / `LINK DOWN` | Link state changed. Reported as it happens, without polling |
| `dial … failed: connection refused` | The computer is reachable, but `kdeconnectd` is not running. While an attempt keeps failing the same way, the line is repeated only every 10 minutes |
| `dial … failed: no such host` | MagicDNS does not resolve yet. Expected for a few seconds after start-up |
| `network changed - re-checking link` | The phone switched networks. The tailnet node is told, and the link is checked immediately |
| `tailnet: unhealthy - <reason>` / `tailnet: healthy again` | The tailnet node failed two health checks in a row, or recovered |
| `tailnet: restarting node - <reason>` | The node was restarted inside the app, by the health check or the self-test. It keeps its identity and needs no login |
| `tailnet: key expiry <date> (N days)` | The node's key expiry, logged when it is first read or changes |
| `loop paused 2h14m (phone asleep 2h10m)` | The bridge did not run for much longer than expected. `phone asleep` is deep sleep. `app paused while awake` means Android paused the app's process |
| `control link keepalive not set: …` | Keepalive could not be turned on for the link to the computer. The link works, but a vanished computer is noticed later |
| `status page: tailnet :1765 open` / `closed` | The status page was turned on or off |
| `status page: refused <address> …` | A tailnet device other than the computer tried to open the status page |
| `self-test: <test> - PASS, …` / `FAIL, …` | Result of a self-test, with the time to recovery |
| `app swiped out of recents` | The app was swiped away. The service keeps running |
| `SERVICE DESTROYED while running` | The service was stopped without a request |
| `identity: learned from <name>` | Discovery succeeded and the identity was stored for this address |
| `identity: adopted <name>` | A link came up with the current identity, which confirms it; it was stored |
| `identity: discovery failed … will retry` | Discovery is retried while no identity is stored and KDE Connect is disconnected |
| `port N busy, control channel on :M` | The preferred port was taken; KDE Connect is given the port in use |
| `!! previous session ended unexpectedly - last alive HH:MM:SS` | Written at the next launch after the service was killed. Check for this line first if the bridge keeps stopping |
| `restarting bridge after unexpected death` | The bridge was restarted when the app was opened |
| `watchdog: bridge is not running - last alive HH:MM:SS, restarting` | The watchdog found the bridge stopped and restarted it |
| `watchdog: Android refused the restart - …` | Android did not allow a restart from the background. Grant the battery optimization exemption |

**ADB for scrcpy**

| Message | Meaning |
|---|---|
| `adb: tailnet :5555 -> 127.0.0.1:5555 open` | The tailnet listener for ADB is ready |
| `adb: tailnet connection -> 127.0.0.1:5555` | `adb` or scrcpy on the computer connected |
| `adb: key allowed on the phone` | The app's key was allowed through the "Allow USB debugging?" prompt |
| `adb: paired with Wireless debugging` | The app's key was paired with Wireless debugging |
| `adb: granted WRITE_SECURE_SETTINGS` | The app can now switch Wireless debugging on and off, and set the ADB authorization timeout |
| `adb: turning TCP ADB on (…)` | Port 5555 was closed and the bridge is opening it, with the reason, for example `Wi-Fi connected`, `phone unlocked` or `incoming connection` |
| `adb: tailnet connection while adbd is closed - waiting for the port to open` | `adb` or scrcpy connected while port 5555 was closed. The connection is held while the bridge opens the port |
| `adb: could not turn on: …` and `adb: trying again in Ns` | An attempt failed and is repeated |
| `adb: the app's key is no longer allowed …` | adbd refused the app's key. Tap **Turn on TCP ADB** and allow it again |
| `adb: authorization timeout turned off …` | The app turned off Android's ADB authorization timeout, because **Keep ADB authorizations** is ticked |
| `adb: authorization timeout restored` | The app put the previous timeout back |
| `adb: connection refused - adbd is not listening …` | `adb` or scrcpy connected from the tailnet while port 5555 was closed and could not be opened. Repeated only every 10 minutes |
| `adb: TCP ADB on, :5555 open` | adbd is listening on port 5555 |
| `adb: waiting for Wi-Fi` | Port 5555 is closed, and opening it needs Wi-Fi |
| `adb: Wireless debugging is not allowed on this Wi-Fi network …` | Android refused Wireless debugging on this network. If the screen was locked, the bridge asks again when the phone is unlocked. Otherwise allow it once in Developer options |
| `adb: TCP ADB off, :5555 closed` | TCP ADB was turned off in the app |

## Transports

| Transport | Setup required | Open ports | Works away from home | ADB forwarding |
|---|---|---|---|---|
| `tsnet` (default) | Tailscale on the computer | None | Yes | Yes |
| `direct` to a LAN address | None | None | No | No |
| `direct` to a relay | A relay host and port forwarding | Yes | Yes | No |

**tsnet** embeds a complete Tailscale node in the app: WireGuard and a userspace TCP/IP stack, with no TUN device and therefore no `VpnService`. Tailscale sets up a direct peer-to-peer path where the network allows it, and otherwise falls back to its DERP relays. Traffic is end-to-end encrypted in both cases.

**direct** opens plain TCP connections to the configured host, for KDE Connect only. It is suited to a LAN, or to a TCP relay such as Nginx Proxy Manager; [`tools/npm-streams.sh`](tools/npm-streams.sh) creates the required streams through the Nginx Proxy Manager API. TCP ADB can still be turned on in direct mode, but port 5555 is then reachable only on the phone's local networks.

Tested on Android 16 with KDE Connect 26.08 on the computer:

- With Wi-Fi disabled, so that mobile data was the only route, Tailscale established a direct peer-to-peer path without a DERP relay, and a ping and a file transfer both succeeded.
- With a full-tunnel VPN active on the phone, scrcpy worked over the tailnet on Wi-Fi and `adb` on mobile data, and TCP ADB was turned back on automatically when Wi-Fi reconnected with the screen locked.

With a full-tunnel VPN active, a direct path may not be found; traffic then goes through DERP, which is slower but still end-to-end encrypted. For scrcpy through DERP, lower the bit rate and size, for example `--video-bit-rate=4M --max-size=1600`.

## Ports

| Port | Service | Listens on | Purpose |
|---|---|---|---|
| 1716 | KDE Connect | — | KDE Connect's UDP port on the phone. The bridge sends identity packets here |
| 1717 | KDE Connect | Loopback | Control channel. Falls back to the next free port up to 1738 |
| 1725–1738 | KDE Connect | Tailnet or LAN | Temporary listener during identity discovery |
| 1739–1743 | KDE Connect | Loopback | File transfers started by the computer |
| 1744–1764 | KDE Connect | Tailnet | File transfers started by the phone |
| 5555 | ADB | Tailnet | Forwarded to adbd on loopback. Only while TCP ADB is on |
| 1765 | Status page | Tailnet | Read-only status page for the computer. Only while the option is checked |

The file transfer range is split by direction. Holding 1739–1743 on loopback moves KDE Connect's own transfer server on the phone to port 1744 or higher, where the tailnet listeners accept the computer's connections. In direct mode, the bridge forwards the full range 1739–1764 from loopback. See [docs/architecture.md](docs/architecture.md#file-transfer).

While TCP ADB is on, adbd itself listens on port 5555 on all interfaces, not only on loopback. See [Privacy and security](#privacy-and-security).

## Battery use

Measured over 2 hours 47 minutes of service uptime:

| Metric | Result |
|---|---|
| Partial wakelocks held | None |
| Wi-Fi sleep time | 99.9% |
| Radio active time (Rx + Tx) | 6.9 s |

The figures were measured with KDE Connect linked and port 5555 open, which is the normal state. The app does not keep the phone awake and never wakes it from Doze. Most network activity is Tailscale's own keepalive traffic.

Two things run outside that steady state:

- **A wakelock while opening the ADB port.** Opening the port takes several seconds, and the phone could otherwise suspend halfway. The wakelock is held only for that attempt and is released after 2 minutes at most. The port is opened after a restart, not during normal use.
- **A watchdog alarm.** It checks about every 15 minutes that the bridge is still running. The alarm does not wake the phone; it is delivered the next time the phone is awake.

The bridge does not poll while connected. Its injection loop sleeps until a link opens or closes, the network changes, or a 120-second safety timeout expires; the timeout also serves as the heartbeat. While disconnected, it retries at the reconnect interval. Intervals below 2 seconds have no benefit, because KDE Connect accepts at most one connection per second from an address.

Keepalive on the link to the computer sends one small probe after the link has been idle for 30 seconds, and again every 30 seconds while it stays idle. The health check and the key expiry check read the node's local state and send nothing.

TCP ADB adds almost no background work. Its checks run when the network or the USB debugging setting changes and when the phone is unlocked, and otherwise at most every 10 minutes, as a single loopback connection while the port is open. Every 12 hours that connection also authenticates with the app's key.

A computer whose `adb` is still connected to the phone retries several times a second when it cannot reach port 5555. If the bridge cannot open the port, it starts a new attempt for such connections after 1 minute at first and at most every 30 minutes. Run `adb disconnect` on the computer when you no longer need the connection.

## Privacy and security

- **Traffic.** The bridge forwards bytes without inspecting them. KDE Connect's TLS session runs end to end between the phone and the computer, and ADB sessions are authenticated by adbd on the phone.
- **No telemetry.** Apart from connections to the computer, all network traffic is Tailscale's own: coordination, NAT traversal and DERP relays. Tailscale's diagnostic log upload is disabled.
- **Credentials.** The auth key is removed from the app's settings once the node has registered. The node's keys are kept in the app's private storage.
- **Backups.** App data is excluded from Android cloud backups and device-to-device transfers, so node keys, learned identities and the ADB key stay on the phone.
- **Exposure.** In tsnet mode, the bridge listens on no public interface. Loopback listeners accept connections only from the phone itself, and tailnet listeners only from the tailnet.
- **Status page.** Off by default. When on, it answers only the computer set as the address and shows the bridge's state and recent event log, which includes addresses and device names. It cannot change anything.
- **TCP ADB.** While TCP ADB is on, adbd accepts connections on port 5555 on every network the phone is connected to, not only through the tailnet. Each computer still has to be allowed on the phone. Classic ADB over TCP is authenticated but not encrypted; through the tailnet, WireGuard encrypts it. If the tailnet is shared, restrict port 5555 on the phone to your computer with a Tailscale access rule. Tap **Turn off TCP ADB** when it is not needed.
- **ADB key.** The app creates its own ADB key on the phone and keeps it in private storage. It uses the key only to connect to adbd on the phone itself: to open and close port 5555, and every 12 hours to check that the key is still trusted. The `WRITE_SECURE_SETTINGS` permission is granted to the app over ADB once its key is trusted. It is used only to switch Wireless debugging on and off and to set the ADB authorization timeout.
- **ADB authorization timeout.** While TCP ADB is on and **Keep ADB authorizations** is ticked, the app turns off Android's timeout that removes authorizations after seven days without a connection. Authorizations for computers you no longer use then stay until you revoke them in Developer options. Untick the option to keep Android's timeout; the bridge then cannot open the port by itself once its key has been removed.

## Limitations

- 64-bit ARM (`arm64-v8a`) only.
- Not available on app stores. The APK from GitHub Releases is installed by sideloading.
- KDE Connect identity discovery requires a path on which the computer can connect back to the phone, so it does not work through a relay. tsnet and LAN connections are unaffected. In relay setups, the identity is stored once a link has been established.
- Opening the ADB port automatically needs Android 11 or later and a Wi-Fi network allowed for Wireless debugging. After a restart on mobile data only, port 5555 stays closed until the phone joins such a network.
- Android requires a notification for foreground services. It can be hidden by turning off its category; see [Running without the notification](#running-without-the-notification).

## Building

Requirements: JDK 21, Android SDK platform 35, Android NDK 27, Go 1.27 or later, gomobile, and Gradle 8.11.

```bash
./tools/build-aar.sh      # builds the Go library: arm64 for release, arm64 + x86_64 for debug
gradle assembleDebug      # builds app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Debug builds also run on x86_64 emulators. Tests:

```bash
(cd tsbridge && go test ./...)   # Go library, against an in-process test tailnet
gradle testDebugUnitTest         # Kotlin unit tests
```

See [docs/building.md](docs/building.md) for toolchain setup and build details.

## Project structure

```
app/                         Android app (Kotlin)
  src/main/java/dev/kdecbridge/
    BridgeService.kt         Foreground service: transport, injection loop, link state
    MainActivity.kt          Settings, controls, status and event log
    Config.kt                Settings and protocol constants
    EventLog.kt              Persistent event log
    BootReceiver.kt          Restarts the bridge after a reboot or an update
    AndroidNetInfo.kt        Supplies network interfaces to tsnet
    Watchdog.kt              Restarts the bridge if Android ends it
    Attention.kt             Notifications for problems only the user can fix
    Policies.kt              Health restart, key expiry and pause detection rules
    StatusReport.kt          Content of the status page
    SelfTest.kt              Self-test of the recovery paths
    Tiles.kt                 Quick Settings tiles

    Injector.kt              KDE Connect: sends identity packets over loopback
    IdentityDiscovery.kt     KDE Connect: learns the computer's identity
    PortProxy.kt             KDE Connect: loopback TCP forwarder (direct mode)
    Transport.kt             KDE Connect: plain TCP transport (direct mode)

    AdbKeeper.kt             ADB: keeps adbd listening on TCP port 5555
    AdbPairing.kt            ADB: pairing with Wireless debugging
    AdbServices.kt           ADB: finds Wireless debugging services through mDNS
tsbridge/                    Go library: userspace Tailscale node, forwarders and ADB client
tools/
  build-aar.sh               Builds the Go library with gomobile
  npm-streams.sh             Creates Nginx Proxy Manager streams for relay setups
docs/                        Setup, architecture and build documentation
```

## Changelog

See [CHANGELOG.md](CHANGELOG.md) for what changed in each release.

## Support

KDEC Bridge is free and open source. If you find it useful, you can support its development on [Ko-fi](https://ko-fi.com/rnkio).

## License

Released under the [MIT License](LICENSE).

Developed with the assistance of Claude (Anthropic). KDEC Bridge is an independent project and is not affiliated with KDE or Tailscale.
