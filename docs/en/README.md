# AdvanceHotspot

[Overview](../../README.md) · [繁體中文](../zh-TW/README.md)

AdvanceHotspot is an Android app that extends the system Wi-Fi hotspot on a rooted phone. It keeps the system SoftAP for the radio and uses root to add the controls Android does not expose: routing hotspot traffic through a VPN, choosing each device's egress, a custom intranet, and per-device traffic statistics and rate limits.

## Requirements

- Pixel 9 Pro XL on Android 17 (API 37). Other devices are not supported, because the app relies on hidden APIs of one Android release
- Root through KernelSU. Without root, [Shizuku mode](#shizuku-mode) is available, limited to hotspot settings, on/off and device management
- To build: JDK 17 or newer and Android SDK platform 37

## Install

Signed APKs are attached to each [release](https://github.com/yeeeee0529/AdvanceHotspot/releases). To build a debug APK yourself:

```bash
./gradlew :app:assembleDebug
```

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

A debug build is signed with a different key than the releases and cannot be installed over one. Uninstall the release first, which drops the root grant and the app's settings.

The package name is `net.oh4ma.advancehotspot`. KernelSU does not prompt for root. Open the KernelSU manager, enable superuser for AdvanceHotspot, then pull down on the Environment (環境) tab to refresh.

To run without root, see [Shizuku mode](#shizuku-mode).

## Features

- Hotspot settings: SSID, passphrase, security type, band, channel, maximum client count, hidden SSID
- Route hotspot traffic through the tunnel interface of any VPN app already running on the phone
- Connected device list with name, IP address and MAC address, with nicknames, blocking and temporary disconnect
- Per-device internet switch and egress interface (Wi-Fi, mobile data, VPN, Ethernet)
- Kill switch: a device loses connectivity instead of falling back to another interface when its egress goes down
- IPv6 leak protection
- Intranet: custom subnet and gateway, static IP binding by MAC, local DNS names, client isolation
- Per-device traffic statistics and rate limits
- Public IP and total hotspot speed on the Hotspot tab
- Web settings: devices on the hotspot can configure the app in a browser after entering a password, for when the phone is out of reach
- Shizuku mode: hotspot settings, on/off and device management without root

## Usage

The UI uses Material 3 Expressive (Compose Material 3 `1.5.0-rc01`, dynamic color). A floating navigation bar at the bottom has four tabs; tap one, or press and drag across the bar to switch.

The UI follows the device language: Traditional Chinese (default), Simplified Chinese, or English. The labels below match the English UI.

| Tab | Contents |
| --- | --- |
| Hotspot | Status and on/off switch, public IP (IP, organization, country), the hotspot's total upload and download rate and totals, hotspot settings. Unsaved changes bring up a save toolbar at the bottom |
| Devices | Connected, offline and blocked devices. Connected and offline devices are sorted by total traffic, highest first. Tap a device to open a sheet with its traffic, routing, details and actions |
| Network | Switches and global settings for per-device routing, custom intranet, and traffic statistics and rate limits, plus the traffic total reset |
| Environment | Root status, system information, network tools and active interfaces |

Saving while the hotspot is on restarts it, so connected devices drop briefly.

Rates and totals appear only when traffic statistics are on in the Network tab.

### Temporary disconnect

"Disconnect temporarily" in the device sheet adds the device to the blocklist for three minutes so the system kicks it, then removes only that device from the blocklist so it can reconnect. Other blocklist changes made during those three minutes are kept. If the app process is killed during the three minutes, the device stays blocked until you unblock it by hand.

### Background service and notification

While the hotspot is on, the app runs a foreground service that applies the routing, intranet and traffic rules and shows a persistent notification: "Hotspot is on", the current egress interface, and a "Turn off hotspot" button. The egress is the default egress when per-device routing binds one, otherwise the phone's default network interface.

Turning the hotspot off in the app stops the service and clears the notification. Turning it on in the app, or opening the app while it is on, starts the service. A stopped service does not watch the hotspot:

- After turning the hotspot on from Quick Settings, open the app once to apply the rules
- After turning it off from Quick Settings, the notification stays until you use the app's switch or open the app again

### Public IP

The public IP comes from public lookup services, tried in order: ident.me, ipwho.is, api.ip.sb. The request uses the phone's current default network, so with a VPN up it shows the VPN's exit. It is looked up again when the app opens, when the default network changes, and on refresh. This is the app's only outbound connection and the reason it holds the `INTERNET` permission.

### Web settings

When the phone is out of reach, a laptop or another phone connected to the hotspot can configure the app in a browser.

1. Under Web settings on the Network tab, set a password (at least 8 characters), then turn on Enable web settings
2. Once the hotspot is on, the same section shows the address, for example `http://10.77.0.1:8080`; with the custom intranet on it is the intranet gateway
3. Open the address on a device connected to the hotspot and enter the password

The page offers the same functions as the app: hotspot status, settings and turning it off; device nicknames, blocking, temporary disconnect, routing, rate limits and static IPs; and the switches and global settings for routing, intranet and traffic. The page is in Traditional Chinese only.

The page is built with [Material Web](https://github.com/material-components/material-web) components and follows the app's layout: segmented lists, the hotspot status card, speed tiles, a floating navigation bar (a navigation rail on the left when the browser is at least 840 px wide), a floating save bar for unsaved changes, and device details in a dialog. Its colors come from the phone's current dynamic color (Material You) and follow the browser's light or dark setting. The components are bundled in the APK, so no internet access is needed.

- It runs only while the hotspot is on and accepts only connections that arrive on the hotspot interface. Devices on the phone's Wi-Fi, mobile data or VPN cannot reach it
- Turning the hotspot off from the page also stops the page; turn the hotspot back on from the phone
- Saving hotspot settings from the page restarts the hotspot, so connected devices, including the one showing the page, drop briefly
- The port defaults to 8080 and can be changed in the same section. Changing the password or port signs out every open page
- Web logins are checked against a PBKDF2 hash of the password; the app also keeps the password in its private storage so the Network tab can show it
- From Android 17 the app needs the "local network devices" permission before devices on the hotspot can reach the page; it is requested when web settings are switched on
- After 5 wrong passwords in a row from one address, logins from that address are refused for 5 minutes
- The page shows the current hotspot passphrase behind a show/hide button, as the app does
- In Root mode the helper listens on the hotspot as the shell user and relays connections to the app, so devices on the hotspot can still reach the page while a VPN that covers this app (for example a non-bypassable WireGuard tunnel) is on; in Shizuku mode the app listens itself and such a VPN blocks the page

### Shizuku mode

Switch between Root and Shizuku under Privilege mode (特權模式) on the Environment tab. Root is the default.

| Feature | Root | Shizuku |
| --- | --- | --- |
| Hotspot settings and on/off | ✓ | ✓ |
| Device list, nicknames, blocking, temporary disconnect | ✓ | ✓ |
| Foreground notification with the Turn off hotspot button | ✓ | ✓ |
| Per-device routing, kill switch, IPv6 leak protection | ✓ | ✗ |
| Custom intranet | ✓ | ✗ |
| Traffic statistics and rate limits | ✓ | ✗ |

To use it:

1. Install [Shizuku](https://shizuku.rikka.app/) and start it with ADB or wireless debugging. Shizuku started with root does not work; see below
2. On the Environment tab, choose Shizuku, tap Request permission (請求授權), and allow the app in Shizuku's dialog

In Shizuku mode the three switches on the Network tab are disabled. Their saved settings are kept and come back when you switch to Root mode. Switching modes restarts the foreground service; switching from Root to Shizuku first removes the applied rules.

## Known limits

- Only the Pixel 9 Pro XL on Android 17 is supported
- Traffic statistics and rate limits cover IPv4 only. IPv6 traffic is neither counted nor limited
- Devices with a non-default routing policy have no IPv6 connectivity
- A device bound to a specific egress has its DNS redirected to that network's DNS server and cannot resolve `.lan` names
- A device that uses its own encrypted DNS (DoH or DoT) is still routed through the chosen egress, but the DNS redirect does not apply to it
- Mobile data as an egress is untested, and carriers that provide IPv4 through 464XLAT are not handled yet
- The intranet subnet is always a /24
- Shizuku must be started with ADB or wireless debugging. When it is started with root, its processes run as uid 0, the hidden hotspot APIs reject the calls, and the Environment tab shows that Shizuku runs as root
- Devices that are already connected keep their old address until they reconnect or their lease runs out. The same applies after turning the intranet off, so reconnect devices then
- Turning routing or traffic statistics off does not re-attach the system's tethering BPF offload programs. They return the next time the hotspot starts
- Only connected devices can be given a rate limit
- Material Web, used by the web settings, is in maintenance mode and has no M3 Expressive components; the Expressive layout is imitated with CSS
- Web settings use plain HTTP and rely on the hotspot's Wi-Fi encryption. With an open hotspot, others on it can see the login traffic
- Not yet verified on the phone: that client isolation actually isolates devices (only the stored setting was checked), the effect of a rate limit on a real download (only the dropping of packets above the rate was checked), and on the web settings page anything beyond signing in and showing the passphrase, as well as the page in Shizuku mode

## Development

```bash
./gradlew :app:assembleDebug :app:lintDebug :app:testDebugUnitTest
```

GitHub Actions runs the same command on every push to `main` and on pull requests (`.github/workflows/ci.yml`) and keeps the debug APK as an artifact.

To publish a release, push a tag such as `v0.2.0`. `.github/workflows/release.yml` builds a signed release APK with `versionName` taken from the tag and attaches it to a GitHub release. The signing key is read from the repository secrets `RELEASE_KEYSTORE_BASE64`, `RELEASE_KEYSTORE_PASSWORD`, `RELEASE_KEY_ALIAS` and `RELEASE_KEY_PASSWORD`. A local `assembleRelease` without the matching `RELEASE_*` environment variables produces an unsigned APK.

Sources live under `app/src/main/kotlin/net/oh4ma/advancehotspot/`:

| Package | Role |
| --- | --- |
| `root` | Single entry point for root commands (libsu) |
| `privilege` | Privilege mode setting, the Shizuku connection, and the read-only command entry point that picks root or Shizuku |
| `helper` | Helper that calls hidden SoftAP and tethering APIs as the shell user: a command line run with `app_process` in Root mode, a UserService in Shizuku mode |
| `hotspot` | Hotspot model, validation, and the controller that invokes the helper |
| `devices` | Nicknames and last-seen hostnames stored by MAC address |
| `routing` | Routing policy, rule script generator, egress resolution and the foreground service |
| `intranet` | Custom subnet settings and the script generator that manages dnsmasq and the DHCP redirect |
| `traffic` | Counting and rate limit rules, counter parsing, stored limits and totals |
| `system` | Device and network probing, command output parsers, public IP lookup |
| `web` | Web settings: a minimal HTTP server, login and sessions, the JSON API; the page is `app/src/main/assets/web/index.html` |
| `ui` | Jetpack Compose screens, shared components and view models |

The web settings' Material Web components are bundled by `webui/` with Bun into `app/src/main/assets/web/material.js`, which is committed, so Gradle and CI do not need Bun. To add or remove components, edit `webui/src/components.js` and run:

```bash
cd webui && bun install && bun run build
```

Unit tests cover only the pure script generators and parsers, plus the web settings' HTTP parsing, sessions and password hashing. When a change touches the helper, routing, intranet or traffic code, test it on the phone.

## How it works

### Hotspot control

Hidden SoftAP and tethering APIs verify that the caller's package name belongs to the calling uid. Root (uid 0) has no package, so those calls are rejected. The app therefore uses root only to drop to the shell user (uid 2000) and runs a small helper from its own APK with `app_process`. The `com.android.shell` package holds `NETWORK_SETTINGS` and `TETHER_PRIVILEGED`, which is enough to write the SoftAP configuration and start tethering.

Shizuku mode uses a Shizuku UserService instead. Shizuku started with ADB runs as the shell user and so does its UserService process, so the same helper code runs there and returns results over AIDL; device watching uses a binder callback.

A forced hotspot channel takes effect even while the phone is connected to Wi-Fi on a different channel (verified on the Pixel 9 Pro XL).

### Per-device routing

The foreground service keeps a set of rules in sync with the connected devices and the phone's networks. It listens for client and network changes through a long-running helper process, so there is no polling.

Each device has an internet switch and an egress: the global default, follow the system, Wi-Fi, mobile data, VPN or Ethernet. Egress is chosen by network type, not interface name, because a VPN interface can come back under a different name after reconnecting. For a device bound to an egress the service installs:

- an `ip rule` that sends its traffic to that interface's routing table, followed by an `unreachable` rule
- filter rules that accept only traffic leaving through that interface and drop everything else from the device
- a DNAT rule that redirects its DNS queries to the egress network's DNS server, because the phone's own DNS forwarder would otherwise resolve them over the system upstream
- IPv6 drop rules, because IPv6 cannot be steered to the chosen egress

The kill switch is the filter rules: when the egress disappears the device is dropped entirely and never falls back to another network. The rules stay in the kernel if the service is killed.

The service also removes the system's tethering BPF offload program from the hotspot interface. Offloaded connections bypass netfilter, so without this an existing connection would keep flowing after a device is blocked.

### Custom intranet

With the custom intranet on, the same foreground service takes over address assignment on the hotspot interface:

- It adds a second address to the hotspot interface as the gateway, for example `10.77.0.1/24`
- It runs the phone's own `/system/bin/dnsmasq` twice: one instance for DHCP only, one for DNS only on the gateway address
- The system DHCP server holds UDP port 67 and cannot be turned off, so dnsmasq listens on port 1067 and NAT rules redirect DHCP to it. Broadcast requests keep their broadcast destination and only the port is rewritten; rewriting the address makes the kernel drop requests whose source is `0.0.0.0`
- NAT rules apply only to the first packet of a connection, and every device's DHCP broadcast shares one conntrack entry. If devices are already retrying DHCP when the rules change, the old entry never times out, so the app temporarily drops DHCP requests in the raw table until the old entry expires (up to about 30 seconds), then lets them through
- While the phone is on a VPN, the system routes packets from root processes into the VPN. The app adds an `ip rule` at priority 10500 so that packets from the phone to the intranet always leave through the hotspot interface; otherwise DHCP and DNS replies never reach the devices
- Static IP bindings are written to a dnsmasq hosts file keyed by MAC address
- Client isolation is a hotspot setting in the Hotspot tab. It takes effect the next time the hotspot starts

Local names resolve as `name.lan`, and the gateway is `hotspot.lan`. A name comes from the device's nickname, or from its own hostname when the nickname has no usable characters. Only letters, digits and hyphens are kept, so a nickname written entirely in Chinese falls back to the hostname. A device with neither (many phones send no hostname in DHCP) gets `device-<last octet of its IP>.lan`, for example `device-24.lan`.

### Traffic statistics and rate limits

The foreground service adds one counting rule per device and direction and reads the counters every two seconds to show live rates and running totals. Totals are stored per MAC address and survive restarts until you reset them.

A rate limit is a second rule in front of the counting rule that drops packets above the configured rate (`hashlimit`). This is policing, not queueing: TCP slows down to roughly the limit, and the measured speed fluctuates around it rather than sitting exactly on it.

The system's tethering BPF offload programs are removed from every interface while this is on, because offloaded packets skip netfilter and would be neither counted nor limited.
