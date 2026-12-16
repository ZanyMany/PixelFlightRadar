# VIPER Camera

A dedicated Android viewer for the VIPER night-vision goggles. It takes **one** external USB
camera feed and draws it into **two** eyepiece windows on a phone mounted sideways in the
headset. There is no recording, streaming, accounts, ads or cloud. It is a live viewer only.

> **Status:** compiles, 11/11 unit tests pass, Android Lint reports 0 errors.
> **Not yet run on a phone with a real USB camera.** See [Testing](#testing). USB
> compatibility is *not* verified until you run the hardware checklist below.

---

## 1. Hardware research: why Android

| Platform | Generic USB (UVC) camera through standard APIs? | Verdict |
|---|---|---|
| **iPhone** (incl. USB-C models, iOS 17 → 26) | **No.** `AVCaptureDevice.DeviceType.external` compiles on iOS 17+, but discovery returns nothing on iPhone. Apple engineers on the developer forums state external UVC devices are supported only on iPads with USB-C. A report against iOS 26 on an iPhone 15 Pro shows the same empty result. | Not viable. A USB-C port does not mean UVC support. There is no legitimate public API for this, and MFi/DriverKit don't cover it on iPhone. |
| **iPad with USB-C** (iPadOS 17+) | **Yes**, via AVFoundation `.external` devices. | Viable *if* VIPER uses an iPad mini as the display. Not built here: this container has no Xcode, so the code couldn't be compiled or checked. |
| **Android** (any phone with USB-C OTG) | Two routes: **(a)** Camera2 lists UVC cameras as `LENS_FACING_EXTERNAL`, but only if the phone maker enabled the external-camera HAL (`android.hardware.camera.external`). Many phones don't. **(b)** The **USB Host API** works on essentially every phone with OTG. The app opens the camera itself with libusb + libuvc. | **Chosen.** Route (b) means the app doesn't depend on the phone maker. |

Notes from the research:

* **Pixel "Connected cameras"** (Pixel 6+) accepts UVC cameras, but only *inside specific apps*
  (YouTube, Instagram, …). Google's help pages say it is not a system-wide camera. Don't
  count on Camera2 seeing the camera on a Pixel. The direct-USB route doesn't need it.
* **CameraX** doesn't support external cameras in practice. A CameraX engineer has said very few
  phones implement it. This app uses Camera2 directly, and only when the phone lists the camera.
* **UVC library**: [`com.herohan:UVCAndroid`](https://central.sonatype.com/artifact/com.herohan/UVCAndroid)
  1.0.13, a maintained descendant of saki4510t/UVCCamera (libusb, libuvc, libjpeg-turbo, Apache 2.0).
  Its API was checked by disassembling the published AAR, not assumed. Its arm64 native libraries
  are 16 KB-page aligned, so they load on Android 15+ devices that use 16 KB pages.

### Choosing hardware

* **Camera**: must be a **UVC** device (shows as USB class 14, or 239/2, "video"). Almost every
  generic "USB webcam" and USB camera module (ELP, Arducam UVC, etc.) is. For night vision,
  use one **without an IR-cut filter** ("NoIR" / "day-night" / 850 nm modules) plus IR illumination.
  Prefer a camera that offers **MJPEG at 1280×720 @ 60 fps** or at least @ 30 fps.
* **Cable**: a USB-C OTG adapter (USB-C male → USB-A female) or a USB-C-native camera. A phone
  that can't act as USB host (rare, mostly very cheap models) can't use the direct route.
* **Power**: a phone's USB-C port in host mode typically supplies 5 V at roughly 0.5–1.5 A. A
  camera module draws ~150–300 mA, but **IR illuminators can draw far more**. Power IR LEDs from
  their own battery, or use a powered USB hub, so they don't brown out the camera or drain the phone.
* **Bandwidth**: UVC cameras are mostly USB 2.0 (480 Mbit/s). Uncompressed **YUYV** fits only
  small sizes (e.g. 640×480 @ 30). **MJPEG** carries 720p/1080p at full rate; the phone decodes it.

---

## 2. Architecture

```
                      ┌──────────────── capture thread ────────────────┐
 USB UVC camera ──┬──▶│ Camera2ExternalSource  (system lists the camera) │
                  │   │   Camera2 HAL ──────────────────────┐            │
                  └──▶│ UvcUsbSource  (USB Host API)        │            │
                      │   libusb → libuvc → libjpeg-turbo ──┤            │
                      │          CaptureController: route choice,       │
                      │          hot-plug, retries, stall watchdog       │
                      └──────────────────────────────────────┼───────────┘
                                                             ▼  (one Surface)
                                    SurfaceTexture ─── ONE GL_TEXTURE_EXTERNAL_OES
                                                             │  (zero-copy)
                       GL thread: EyeRenderer, one pass ──────┤
                          clear black → draw texture into LEFT rect (scissored)
                                      → draw texture into RIGHT rect (scissored)
                          → single buffer swap → both eyes show the same frame
```

* **One camera connection, one texture, two draws.** Both eyes sample the same texture
  after a single `updateTexImage()`, in the same frame, on the same buffer swap. They can't
  drift apart.
* **No frame copies in Java.** Camera2 feeds the SurfaceTexture directly. For UVC, the native
  layer decodes MJPEG (or converts YUYV) straight into the Surface's buffer.
* **Newest frame wins.** If frames queue up, the renderer latches all of them and shows only
  the newest, so lag can't build up.
* **Redraw on demand.** The renderer redraws only when a camera frame arrives. It doesn't spin
  at the screen refresh rate.
* **Fail black, not frozen.** If no frame has arrived for 1.5 s, both eyes go black and show
  `NO SIGNAL`. After 2.5 s the controller restarts the stream. A frozen image in a headset is
  dangerous; a black one is obvious.
* **Route choice (Auto)**: if Camera2 lists an external camera, it is used. Otherwise the
  camera is opened directly over USB. On phones that declare external-camera support, a fresh
  plug-in waits 1.5 s first, because both routes can't hold the camera at once. The app never
  opens a built-in phone camera: Camera2 IDs are filtered to `LENS_FACING_EXTERNAL`, and the
  check is repeated at open time.
* **Hot-plug**: Camera2 availability callbacks and the USB monitor's 150 ms device poll detect
  connects and disconnects. Retries back off 0.5 → 1 → 2 → 3 → 5 s.
* **Latency measures**: a 60 fps format is preferred when offered, the fastest display refresh
  mode is requested, sustained-performance mode is enabled (steady clocks for long sessions),
  and the screen stays on. Digital adjustments run in the same shader pass; sharpening is a
  separate shader that only runs when turned on.

| File | Role |
|---|---|
| `capture/CaptureController.kt` | Route selection, connect/reconnect, permission flow, watchdog |
| `capture/Camera2ExternalSource.kt` | System external-camera route; only reports controls the camera supports |
| `capture/UvcUsbSource.kt` | Direct USB route; reads formats and UVC controls from the camera's descriptors |
| `render/EyeRenderer.kt`, `render/Shaders.kt` | Single-texture, two-viewport GL renderer |
| `render/EyeLayout.kt` | Pure geometry for the three layouts (unit-tested) |
| `ui/SetupPanel.kt`, `MainActivity.kt` | Viewer, status line and setup panel |
| `ViperSettings.kt` | All settings, saved between launches |

---

## 3. Using it

### Build and install

Requires JDK 17+ and the Android SDK (platform 35, build-tools 35). The app runs on Android 6.0 (API 23) and newer; the Camera2 route needs Android 9+, the direct USB route works on all of them.

```bash
cd viper-camera
echo "sdk.dir=/path/to/Android/sdk" > local.properties
./gradlew assembleRelease          # → app/build/outputs/apk/release/app-release.apk
adb install -r app/build/outputs/apk/release/app-release.apk
```

The release build is minified and signed with the debug key so it can be sideloaded directly.
Use your own keystore if you distribute it.

### First run

1. Launch **VIPER Camera** and allow **camera** access. Android requires this permission for
   USB video devices too.
2. Plug in the camera. Android asks whether to open VIPER Camera / allow USB access.
   **Tick "Always open"**: this grants lasting access, so later plug-ins connect with no prompt.
3. The picture appears in both eyepieces. The status line (top centre, between the eyes) shows
   route, resolution, measured fps and queue age.

### Main view

* **Hold ⚙** (top-right) to open setup. A single tap only shows a hint, so a bump can't
  open it.
* With a Bluetooth keyboard or remote: **S** or **Menu** toggles setup, **M** cycles layouts, **F** toggles Fit/Fill, **T** cycles tints.

### Setup panel

It covers half the screen while the live picture keeps running, so you can judge changes on
the real feed. **⇄** moves it to the other half.

* **USB camera**: status, device, route (Auto / System Camera2 / Direct USB), Reconnect or
  Grant USB access.
* **Video format**: every resolution × frame rate × encoding the camera reports.
* **Display**: layout (*Side by side* / *Independent eyes* / *Single*), picture fit (*Fit*: whole picture with black bars; *Fill*: fills each eye by trimming the edges), image width and
  separation **in millimetres** (from the screen's reported density), vertical position,
  keep-in-half clipping, crop on each edge, screen brightness, orientation lock, status line.
* **Left eye / Right eye**: horizontal and vertical offset, scale (Independent layout), mirror,
  flip (all layouts).
* **Camera hardware**: settings *sent to the camera*. Only controls the camera reports are
  shown, so the list varies by camera: exposure (auto/manual), gain, brightness, contrast,
  saturation, sharpness, gamma, backlight, white balance (auto/manual), focus (auto/manual),
  zoom, anti-flicker. Values are remembered per camera model.
* **Night vision look**: phosphor tint (green, white, amber, red, black & white) with a strength slider, and a round "tube" vignette. Same GPU pass, no added latency.
* **Digital image**: done by *this app* on the GPU and available with every camera:
  brightness, contrast, saturation, sharpness, digital zoom.

Settings save immediately and persist between launches.

---

## 4. Testing

### Done in this build environment (no phone, no camera)

| Check | Result |
|---|---|
| Debug and minified release APKs build | ✅ |
| Unit tests: eyepiece geometry for all three layouts, Fit/Fill, mm→px, per-eye offsets/scale/flips, clipping, crop, zoom, clamping, default format choice | ✅ 14/14 |
| Android Lint (incl. API-level checks against minSdk 23, Android 6.0) | ✅ 0 errors |
| GLSL shaders compiled with the Khronos reference compiler (`glslangValidator`) | ✅ |
| Release APK requests only `CAMERA`; library storage/audio permissions removed | ✅ |
| Native libraries present for arm64/armv7 and 16 KB-aligned (`zipalign -P 16`) | ✅ |
| UVC library API checked against the published binary (`javap`), not from memory | ✅ |

An emulator run wasn't possible here (no hardware virtualisation), and an emulator can't host
a USB camera anyway. **None of the rows above exercises a real camera.**

### Hardware checklist (run on the phone with the real camera)

Record the phone model, Android version, camera model, and which route the status line shows.

| # | Test | Expect |
|---|---|---|
| 1 | Launch with no camera | Both eyes: `NO CAMERA …`; amber dot; no crash |
| 2 | Plug camera in after launch | USB dialog (first time) → picture within ~2 s |
| 3 | Launch with camera already plugged in | Picture with no prompt (if "Always" was ticked) |
| 4 | Unplug, wait, replug | Black + `NO CAMERA` immediately; picture returns on replug |
| 5 | Switch formats in setup | Picture resumes at new size; refused formats fall back |
| 6 | Cycle the three layouts | Instant switch, feed never stops |
| 7 | Independent layout: move/scale/flip each eye | Only that eye changes |
| 8 | 60+ min continuous viewing | fps steady, no growing `q` value, phone warm but not throttling hard |
| 9 | Flip phone 180° with orientation = Auto | Image re-orients without reconnecting |
| 10 | Open setup, change things, Back to view | Feed never interrupted |

**Measuring latency:** film the phone screen and a millisecond timer (on another screen) in
the camera's view with a third, high-speed camera (240 fps slow-mo). Glass-to-glass latency
is the difference between the two timers. The `q…ms` figure in the status line covers only
the phone side: frame queued → latched for display. It excludes camera exposure, the
camera's own encode, USB transfer and display scan-out.

---

## 5. Limits and honest caveats

* **Phone-maker dependence (Camera2 route only).** Whether Camera2 lists USB cameras is
  decided by the phone maker. The direct USB route avoids that dependence.
* **Camera control quality varies.** Some cheap cameras claim controls in their descriptors
  that they ignore. The app hides only controls the camera does *not* report; it can't detect
  ones the camera reports but doesn't act on.
* **MJPEG decode runs on the CPU** (libjpeg-turbo, SIMD). 720p is cheap; 1080p @ 60 is heavier.
  If fps drops, pick 1280×720.
* **Millimetre sizes** rely on the screen density the phone reports. A few phones report it
  inaccurately; the sliders still work, but the mm labels will be off.
* **Display latency floor.** Android composites through SurfaceFlinger, which typically adds
  1–2 refresh periods. The app requests the highest refresh rate to shrink this; front-buffer
  rendering wasn't used because it tears on many devices.
* **One camera at a time**, by design: both eyes always show the same feed.
