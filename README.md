# FocusFeed

*Unofficial live-view focus monitor for the Canon EOS M50.* Not made, endorsed or supported by Canon.

An Android app that shows the live view of a **Canon EOS M50** as a low-latency focus monitor, over **USB (OTG)** or **Wi-Fi (PTP/IP)**, and can pull **RAW** files off the camera. Native Kotlin, no root, no NDK.

> **Vibe-coded.** This project was written almost entirely by an AI (Claude Code) in conversation with a human who tested it on real hardware. It has had no formal code review and no systematic testing beyond a handful of unit tests. That said: it works, and it feels like a game changer compared to the official app.

## ⚠️ Use at your own risk

This software is provided **as is, without warranty of any kind**. It talks to your camera with undocumented, reverse-engineered protocol commands. It can leave the camera in an odd state (stuck in remote mode, "busy", disconnected from Wi-Fi) that may need a power cycle or re-registering the Wi-Fi connection. I have no reason to think it can damage a camera, but **I can't promise it can't**. Don't use it on a shoot that matters, and don't use it with a camera you can't afford to have misbehave. You are responsible for whatever happens to your camera, memory card, files and phone.

Not affiliated with or endorsed by Canon Inc. "Canon" and "EOS" are trademarks of their owner.

## Why

Canon Camera Connect froze every few seconds for me. This app fetches the next frame the moment the previous one arrived, decodes it, and draws it with OpenGL ES, dropping frames instead of queueing them.

Measured by the on-screen overlay (request → shown), on the author's setup:

| Link | Result |
|---|---|
| USB (OTG) | ~33 ms, ~50 fps |
| Wi-Fi | ~26–30 fps; stalls depend heavily on the radio environment (phone hotspot + client Wi-Fi on one chip was the worst case) |

## Features

- Live view in fullscreen, portrait and landscape, fit or fill
- Focus peaking (Sobel edge shader) with threshold and colour sliders
- Camera-side focus loupe: double-tap cycles 1×/5×/10×, tap moves the zoom window
- Rule-of-thirds grid
- Exposure overlay: ISO, shutter speed, aperture, exposure compensation, battery level
- Camera display stays on (EVF output "TFT + MOBILE2" over Wi-Fi, TFT + PC over USB where it works)
- Wi-Fi: finds the camera itself in the local /24 (camera as access point, camera on your router, or camera on the phone's hotspot)
- RAW browser: thumbnails as tiles, tick the ones you want, download to `Download/CanonRAW` (CR3/CR2 only)
- One connection, switch between live view and RAW browser without reconnecting
- Home screen like the official app; long-press the camera picture to use your own photo of your camera (nothing from Canon is bundled)
- Exportable debug log with every PTP container as hex and timings

### What has been tested

Only on **one Canon EOS M50 (first generation)** and **one Samsung Galaxy S23 Ultra**:

| Works (tested) | Not tested / unverified |
|---|---|
| USB live view, Wi-Fi live view, fit/fill, peaking, portrait | Focus loupe: the zoom values and the coordinate space of `ZoomPosition` on the M50 are guesses |
| Wi-Fi discovery, camera as hotspot client of the phone | RAW transfer (file list, thumbnails, download speed) |
| | Exposure overlay values and battery steps (decoded from libgphoto2, not checked against the M50) |
| | Any other camera body, Android version or phone |

## How it works

Strictly layered (`app/src/main/java/app/canonlv/`; the internal package name is a leftover from an earlier working title):

| Layer | Files |
|---|---|
| Transport | `ptp/PtpTransport.kt` (interface), `transport/UsbTransport.kt` (USB host bulk), `transport/PtpIpTransport.kt` (TCP 15740, command + event channel), `transport/PtpIpDiscovery.kt`, `transport/FakeTransport.kt` (tests) |
| PTP | `ptp/PtpContainer.kt`, `ptp/PtpSession.kt` (serial transactions, transaction IDs), `ptp/DeviceInfo.kt`, `ptp/PtpFiles.kt` (GetObjectHandles/Info/Thumb/PartialObject) |
| Canon EOS | `canon/EosCodes.kt`, `canon/EosCamera.kt` (remote/event mode, properties, events, live view, zoom), `canon/ViewfinderParser.kt`, `canon/EosValues.kt` |
| Pipeline | `pipeline/LiveViewPipeline.kt`: fetch loop without pauses, decoding behind a conflated channel (drop, don't queue) |
| Rendering | `render/LiveViewRenderer.kt`: GLES 2, bilinear, peaking in the fragment shader |
| UI | `ui/MainActivity.kt` (plain Android views), `ui/DebugLog.kt` |

Protocol details worth knowing:

- Opcodes and property codes come from [libgphoto2](https://github.com/gphoto/libgphoto2) (`camlibs/ptp2/ptp.h`, `ptp.c`, `config.c`). The ISO/shutter/aperture tables in `EosValues.kt` were generated from `config.c`.
- `GetViewFinderData` returns several `{u32 length, u32 type, payload}` blocks; the JPEG block is picked out and decoded without copying.
- The Wi-Fi handshake (standard PTP/IP init, then `SetRemoteMode(0x15)`, `SetEventMode(2)`, `EVFOutputDevice = 9`, `GetViewFinderData(0x200000, 1, 0)`) was worked out from a packet capture of the official app talking to the camera.
- The camera only keeps one PTP/IP client and wants its event queue drained until empty (as libgphoto2 and the official app do).

## Build

Requirements: JDK 17, Android SDK (platform 35), a phone with USB host support.

```sh
echo "sdk.dir=/path/to/Android/Sdk" > local.properties
# if your default JDK is newer than 21, point Gradle at a JDK 17:
#   echo "org.gradle.java.home=/path/to/jdk17" >> ~/.gradle/gradle.properties
./gradlew assembleDebug test
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## Using it

- **USB:** camera on, connect with an OTG cable, tap *Per USB verbinden*, allow the USB permission.
- **Wi-Fi:** put the camera in its Wi-Fi remote mode and get phone and camera onto the same network (camera as access point, a router, or the phone's hotspot). Tap *Per WLAN verbinden*; leave the IP field empty to auto-discover. The first connection from a new device may need a confirmation on the camera's screen.
- Reconnecting to a camera that was used before is currently **not reliable** (see Known problems).
- Always leave with *Trennen* / *Zurück* so the app can put the camera back (display output to TFT, remote mode off). Killing the app mid-session (e.g. reinstalling it) can leave the camera hanging until you cycle its Wi-Fi.

The UI text is currently German.

## Known problems

- **Reconnecting with the same camera profile does not always work yet.** Sometimes the camera simply does not answer a new connection (the app shows "Read timed out"), especially after a previous session ended without a clean disconnect. Switching the camera's Wi-Fi off and on, or re-registering the connection on the camera, gets it going again. The cause is not understood yet.
- Wi-Fi stalls are a radio problem more than a software one; USB is much steadier.
- Only the M50 is known to work. Other EOS bodies behave differently (remote mode value, EVF output values, zoom).
- Opening the camera's playback mode pauses live view; the app waits and tries to restart it.

## License

[MIT](LICENSE). See [NOTICE.md](NOTICE.md) for third-party credits (libgphoto2) and trademarks.

## Credits

[libgphoto2](https://github.com/gphoto/libgphoto2) for the Canon EOS protocol knowledge. Built with Claude Code.
