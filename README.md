# camera-ui

Android app UI for MiCam Lisa — the AOSP camera app for Xiaomi 11 Lite 5G NE
(`lisa`, Android 17 / API 37). Package `org.micam.lisa.camera`.

Depends (Gradle composite builds, sibling checkouts):

- [`camera-core`](https://github.com/micam-lisa/camera-core) — CameraX/Camera2 capture pipeline
- [`eis-engine`](https://github.com/micam-lisa/eis-engine) — EIS negotiation + gyro fallback
- [`device-lisa-config`](https://github.com/micam-lisa/device-lisa-config) — `lisa` lens roles/defaults

Clone all four side by side:

```bash
mkdir micam-lisa && cd micam-lisa
for r in camera-ui camera-core eis-engine device-lisa-config; do
  git clone https://github.com/micam-lisa/$r.git
done
cd camera-ui && ./gradlew :app:assembleDebug
```

## Features exposed in the UI

Mode selector (Photo, Portrait, Night, Pro, Video, Slow-Mo, Time-Lapse,
Pano), lens switcher (Main/Ultrawide/Macro/Front from the HAL probe),
resolution picker (including the maximum advertised still size), EIS toggle
with a live badge (`HW EIS ON` / `HW PREVIEW EIS` / `SW EIS (fallback)` /
`EIS OFF` + negotiation reason), torch, watermark, voice shutter, burst
count, zoom, manual ISO/shutter sliders (Night/Pro, only when the HAL
advertises manual sensor control), and an in-app HAL capability dump.

Feature-by-feature portability (including what is *not* ported and why) is
the matrix in
[`re-camera-app/docs/feature-matrix.md`](https://github.com/micam-lisa/re-camera-app/blob/main/docs/feature-matrix.md).

## Install & verify

```bash
scripts/install.sh          # build + adb install + launch
scripts/capture-logcat.sh   # dumpsys media.camera + EIS logcat bundle
```

Captures go to `DCIM/MiCamLisa`. EIS software-fallback logs land in
`filesDir/eis_logs/*.csv` on device.

## ROM integration

Standalone APK is the supported path. For ROM builds, copy the built APK to
`product/priv-app/MiCamLisa/`; the optional
`src/main/res/xml/privapp-permissions.xml` reference lists the runtime
permissions a priv-app build may request (the community MiCam port needs
priv-app + campostproc SELinux because it binds a Xiaomi HAL service — this
app deliberately does not).

## License

Apache-2.0.
