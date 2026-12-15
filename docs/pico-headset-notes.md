# PICO headset build (PICO OS 6, Space Pro)

Branch `pico-main`, flavour `pico`. Started 2026-12-14 on the PICO emulator 6.3.0; not yet run
on a headset.

## What it is

The app stays an ordinary Android app. PICO OS shows its activities as flat windows, exactly as
it shows any phone app. One thing is added: a second window, the **stereo screen**, which takes a
video `Surface` and shows the left half of each frame to the left eye and the right half to the
right. The stream is decoded straight into that surface. Nothing is captured from the display.

```
decoder ──► stereo screen surface ──► PICO VideoMaterial (flat / side by side / top-bottom)
decoder ──► headset 2D-to-3D converter ──► stereo screen surface      (3D Source = 2D to 3D)
```

| Piece | Where |
|---|---|
| Stereo screen window, per-eye panel, converter bridge, self-test | `picostereo/` (Kotlin, PICO Spatial SDK 6.3.4) |
| Panel driver for PICO | `app/src/pico/java/com/limelight/utils/PanelDriver.java` |
| The one change in shared code | `StreamContainer.init`: on PICO the driver owns the picture for every stream |

`picostereo/` is shared, file for file, with the PICO build of DepthFlix (`pico` branch of
nautymac/DepthFlix, `app3d/picostereo`). Change it in one and copy it to the other.

## The screen as the viewer has it (2026-12-15)

The first version was a tablet's screens in windows: the picture opened above one's head and an
empty control window stood straight ahead. Now:

- **The picture is straight ahead**, one 16:9 window in front of the app's own, covering it.
- **Under it is one small button.** A pinch on the picture is a click on the PC, so it cannot open
  a bar. The button unfolds into back, 3D, keyboard, right click (for the next pinch) and menu.
  Back closes an open panel first; with none open it ends the stream and returns to the apps. It
  is kept inside the fold because it would otherwise sit right under the PC's taskbar.
- **Nothing may be shown on the activity while a stream is open**: a dialog or toast there is
  behind the picture. `StreamOverlay` carries the menu, questions, errors, progress, toasts and
  performance figures to the screen. Only the PICO driver sets a host; without one, every other
  device behaves as before.
- The menu leaves out what works on the activity's own window (zoom, on-screen buttons, touch
  modes, rotation).
- **Every screen but the first has a back button** (`PicoBackButton`). A headset window has
  neither Android's back button nor its gesture.
- The PC and app lists and the settings use larger copies of their layouts in `src/pico/res`.

## Build and install

```
gradlew :app:assembleNonRoot_gamePicoDebug        # JDK 17
adb install -r app/build/outputs/apk/nonRoot_gamePico/debug/app-nonRoot_game-pico-arm64-v8a-debug.apk
```

Package `com.limelight.pico.noirdebug`. Only the arm64 APK is of use: the Spatial SDK ships
arm64 libraries only. The pico variants are not shrunk (`minifyEnabled` is switched off for them).

## Settings that mean something else here

| Setting | On PICO |
|---|---|
| 3D Output (`stereo_output_mode`) | How the eyes sit in the frames the PC sends: flat, side by side, top-bottom. Can also be changed under the picture while streaming. |
| 3D Source (`render_mode`) | "As sent", or "2D to 3D": the headset's own converter turns a flat stream into a pair. The MiDaS depth model of the other builds is never started. |

The converter is chosen when the stream starts, because the decoder keeps the surface it was
started with. The eye layout can change at any time.

## Self-test (no PC needed)

```
adb shell am start -n com.limelight.pico.noirdebug/com.nautymac.picostereo.PicoStereoTestActivity --es mode sbs
```

Modes `sbs`, `tb`, `mono`, `convert`. With `sbs` the left eye must see only "L" on red and the
right eye only "R" on blue. `--es make sbs` writes a six-second test video to
`Movies/PicoStereoTest`.

## The headset's 2D-to-3D converter

PICO ships the converter inside its video player (`com.picoxr.videoplayer`), not in the Spatial
SDK, and publishes no interface. `PicoConverter` loads the player's code into this process as it
is installed on the headset and calls `Mono2StereoManager` by name. Nothing of PICO's is bundled
or changed. A player update that renames anything makes it throw, and the picture is then shown
flat.

- **It refuses to start on an emulator, by PICO's own design.** `initAlgorithm` asks an
  `EmulatorDetector` first and returns -1 without touching the native pipeline. So on the
  emulator everything up to that call can be checked and nothing after it.
- It only works on frames this app decoded. Protected video never reaches it.
- The interface names and call order were learned from wzp21142/Kazumi-for-pico-space-pro
  (GPL-3.0). No code was taken from it.

## Things PICO OS does that matter

- **Opening the screen pauses the app's own activity.** Only the focused window's activity of an
  app is resumed; the other is paused though it stays visible. `Game` switches 3D off on its way
  through `onPause`, which the PICO driver undoes. The stream itself keeps running until `onStop`.
- Keys and gamepad input go to whichever window has the focus, which is the screen once the
  viewer looks at it. `PicoScreenActivity` passes them on to the stream.
- **Pinching on the picture is a direct mouse on the PC.** PICO OS turns "look at a spot and
  pinch" into an ordinary pointer on the window; the screen reports it as a fraction of the
  picture and `Game.handleScreenPointer` sends the cursor there with the left button down
  until the pinch is let go. This ignores the touch mode setting on purpose. Left button
  only for now. The self-test draws a ring where the pinch landed.
- The screen opens where PICO OS puts any window, straight ahead (`Placement.none`). Started
  before the app's window has been placed (a cold start straight into a stream) it comes out
  lower and tilted; from the app list it does not.
- The bar and the panel are not focusable. If they take the focus, keys, the gamepad and the
  on-screen keyboard no longer reach the screen window.
- A plain Android launcher activity and a Spatial SDK window registered from `Application`
  coexist; no `DefaultWindowContainer` is needed.

## Checked and not checked

Checked on the emulator: build, launch, PC discovery, the screen opening above the app window,
per-eye split (side by side and top-bottom), frame updates at 30 fps, the stream screen reaching
"starting connection" with the screen's surface, converter bridge up to `initAlgorithm`, eye and
pinch input on the app's buttons, on the screen's layout switch and on the picture (the ring
lands where the pinch was aimed).

Not checked: a real stream (needs a paired PC), so also the pinch actually moving the PC's
cursor; the converter producing pairs (needs a headset); input from a gamepad while the screen
has the focus; decoder behaviour when the screen window is closed mid-stream.
