# xmeye-client

A private, account-free Android client for **XiongMai-based CCTV recorders** (the devices served by the "XMEye" family of apps).

Built for one purpose: playing back recordings from your own recorder with the UX the vendor app lacks — **seconds-precision timeline scrubbing**, synchronized multi-camera playback, thumbnail previews while scrubbing, and direct jump-to-time. No Facebook login, no cloud account ceremony, no ads.

## How it connects

The app speaks to XiongMai devices in **guest mode**: you enter your recorder's **serial number + device admin password** once, and the vendor protocol engine (P2P transport + decoding) handles the rest. Your credentials never leave the device — nothing is sent to any account server, and nothing is stored in this repository.

## Building

```bash
./gradlew :app:assembleDebug
```

**Important:** the repository intentionally does **not** include the vendor's proprietary engine. The `:funsdk` module expects two artifacts you must extract from **your own device or APK copy**:

1. **Native libraries** — copy the `arm64-v8a` `.so` files from an XMEye-family APK's `split_config.arm64_v8a.apk` (from your own installed app) into `funsdk/src/main/jniLibs/arm64-v8a/`. Keep `libFunSDK`, `libvrsoft`, `libyuv*`, `libfisheye`; do not ship the ad/analytics libraries (`libpglarmor`, `libapminsight*`, `libnms`, `libtt_ugen_layout`).
2. **Java bridge jar** — run `client/tools/extract-bridge.sh` after placing your APK's `classes*.dex` files at `apk/dex/`. The script needs [`dex2jar`](https://github.com/pxb1988/dex2jar) on your PATH.

Both paths are `.gitignore`d — this repository ships none of XiongMai's proprietary code.

## Architecture

- `app/` — Jetpack Compose UI + domain layer. All device I/O sits behind a `Transport` interface, so the vendor transport (`FunSdkTransport`) can be swapped for a clean-room LAN protocol later.
- `funsdk/` — thin wrapper module holding the extracted vendor bridge (jar + native libs).
- Two-clock playback model: the UI cursor is authoritative and moves only when you move it; device-reported position draws the trail and never yanks the timeline back.

## Status

v0.1 — desktop-reviewed, device validation in progress.

## Notes

- This is personal interoperability tooling for hardware you own. You will need your recorder's serial number and admin password (printed on the device / available in the vendor app's device info).
- No accounts, no analytics, no ad SDKs, no crash reporters. The app makes network connections only to your recorder (directly or via the vendor's P2P relay).
