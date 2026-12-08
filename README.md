# AdvanceHotspot

Advanced Wi-Fi hotspot control for one rooted Pixel: route hotspot clients through a VPN, choose each device's egress with a kill switch, run a custom intranet with local DNS names, and see per-device traffic with optional rate limits. The UI follows the device language: Traditional Chinese (default), Simplified Chinese, or English.

Full documentation: [繁體中文](docs/zh-TW/README.md) · [English](docs/en/README.md)

## Requirements

- Pixel 9 Pro XL on Android 17 (API 37), rooted with KernelSU, or Shizuku started with ADB for the limited Shizuku mode
- JDK 17 or newer, Android SDK platform 37

## Install

Download the signed APK from [Releases](https://github.com/yeeeee0529/AdvanceHotspot/releases) and install it, or build it yourself:

```bash
./gradlew :app:assembleDebug
```

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

A debug build is signed with a different key than the releases, so uninstall a release first; this drops the root grant and settings. The package name is `net.oh4ma.advancehotspot`. After the first install, enable superuser for AdvanceHotspot in the KernelSU manager, then pull down on the Environment tab to refresh.

## Features

- Hotspot settings: band, channel, maximum client count, hidden SSID, security type
- Hotspot traffic through any VPN app already running on the phone
- Connected device list with nicknames, blocking and temporary disconnect
- Per-device internet switch and egress (Wi-Fi, mobile data, VPN, Ethernet), kill switch, IPv6 leak protection
- Custom subnet, static IP binding by MAC, `.lan` names, client isolation
- Per-device traffic statistics and rate limits
- Public IP and total hotspot speed on the Hotspot tab
- Password-protected web settings page, so a laptop or another phone on the hotspot can configure the app when the phone is out of reach
- Shizuku mode without root: hotspot settings, on/off and device management only

## Status

All planned features are implemented. Only the Pixel 9 Pro XL on Android 17 is supported. Known limits, such as IPv4-only rate limits and unhandled 464XLAT, are listed in the full READMEs.
