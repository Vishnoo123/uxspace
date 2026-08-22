# UxSpace — VITURE Gen2 fork

> **U✦Space** — *Your space. Any screen.*

A head-tracked spatial desktop for XR glasses: virtual monitors floating around you
that stay put in the room as you look about, plus a 360° video environment with
stereoscopic 3D.

This is a fork of [darkclad/uxspace](https://github.com/darkclad/uxspace). Upstream is
vendor-agnostic in design and built against VITURE's proprietary SDK in practice. **This
fork replaces that SDK with an open driver and takes the Android side further, aimed
squarely at one pair of glasses.**

---

## What is different here

### The vendor SDK is gone

Upstream needs VITURE's proprietary SDK — a 174 MB download you have to request
developer access for, vendor by hand into the build, and cannot redistribute. Without it
the Android app does not compile.

Here the glasses are driven by **[viture-v2](https://github.com/elasticjava/viture-v2)**,
an open Rust implementation of the Gen2 wire protocol, built from source as part of the
normal Gradle build. Clone and run `./gradlew assembleDebug`; nothing else to fetch, no
account, no blobs in the tree. CI fails the build if a vendor binary reappears.

The protocol was reverse engineered rather than licensed — see
[PROTOCOL.md](https://github.com/elasticjava/viture-v2/blob/master/PROTOCOL.md). That
also unlocked things the SDK does not expose, such as switching the panel into its
side-by-side 3D mode from software.

### 360° and VR180 video as the environment

Point UxSpace at an equirectangular video — from the phone's library, from any file
manager's "Open with", or a built-in demo — and it becomes the world around you rather
than a rectangle in front of you. Head tracking looks around it; pinch zooms by
narrowing the field of view, the way a lens does, because there is nothing to move
closer to.

Stereoscopic works where the footage carries it. Both eyes share a camera and differ
only in which half of the frame they sample: the depth is already encoded in the two
images, and displacing the camera inside the sphere would add parallax against geometry
that is not there.

**VR180 is supported**, and matters more than it sounds — almost all stereoscopic
material is VR180 rather than full-sphere, because two forward-facing lenses can be set
a real distance apart and a 360° rig cannot. Played on a full sphere, a VR180 file wraps
round the back at half scale; UxSpace builds the hemisphere instead. Coverage and frame
packing are both guessed from the file and both overridable, because neither is recorded
anywhere Android will show you.

What is *not* handled is mesh projection — the `sv3d`/`mshp` box a raw fisheye rig
writes. Those files play, distorted, and the log says so. Media3 can parse them, but
keeps `ProjectionDecoder` package-private behind a view that renders its own single
camera, which is no use when the camera comes from the glasses and the output is a
side-by-side pair.

The sphere and the per-frame camera are computed in the Rust driver and travel through
direct buffers, so neither crosses the JNI boundary as a copy.

### Stereoscopic 3D for the workspace too

Switching on side-by-side 3D renders a separate image per eye and puts the glasses into
their 3840×1080 mode, where each half of the frame reaches one eye at a full 1920×1080.
That applies to the desktop and its windows, not only to video.

### Head-motion prediction

A frame is not seen when it is drawn — it is queued, composited and scanned out, which
at 60 Hz is two or three refreshes. Uncorrected, the whole scene visibly trails a head
turn and then catches up when you stop.

The device only reports angular rate on a stream that cannot run alongside poses, so the
driver differentiates the 120 Hz pose stream instead and the renderer aims the camera at
where the head will be when the light arrives. The frame log reports the measured turn
rate, so this is checkable rather than a claim.

### It measures itself

`UxSpace/Frames` in logcat reports, every few hundred frames, the median, 95th
percentile and worst frame — split into how long a frame takes to build and how long
until the next one starts — with a per-phase breakdown and the head's turn rate. Stutter
in a head-locked display is a tail problem, and an average hides it.

### Test material you can trust

Openly licensed 360° footage is almost all monoscopic, and the little that is
stereoscopic is too soft to judge a player by. `tools/holodeck_ods.py` renders a
reference panorama instead — a grid room in proper omnidirectional stereo, sharp by
construction, with disparity computed from the scene. `tools/holodeck_encode.sh` turns
it into a file and puts it on the phone.

---

## The glasses this is tuned for

**VITURE Pro 2 XR** is the reference, and the only hardware this fork is tested on.

| | |
|---|---|
| Panel | 1920×1080 per eye, 60 Hz over USB-C DisplayPort |
| Field of view | 50° diagonal — about 44° across and 26° down, which is what the panorama's default view angle is set to so the image is life-size |
| Tracking | 3DOF, pose at 120 Hz over vendor-defined USB HID |
| 3D | 3840×1080 side-by-side, switched from software |

Its Gen2 relatives — the **VITURE Pro XR**, **VITURE One** and siblings that speak
protocol V2 — use the same driver and should work; they differ mainly in field of view.
The driver accepts any VITURE product id rather than an allow-list, so a new model does
not need a code change to be tried.

**Not supported here:** Carina and Luma Ultra. Their 6DOF comes from VIO running inside
the proprietary SDK, which this fork does not ship. The entry points remain so the code
still links, and report that they are unavailable.

Upstream's vendor-agnostic layering is intact, so another vendor is still one provider
away — but nothing besides VITURE Gen2 has been written or tested here.

---

## What you need

- A **Pixel 9** or comparable Android phone with USB-C DisplayPort alt mode. Android 13
  or newer.
- The glasses on the phone's USB-C port.
- **Wireless charging** if you want to run for long: the phone's only USB-C port is
  taken by the glasses. A USB-C hub with DisplayPort alt mode *and* Power Delivery
  pass-through works too, but a plain data hub does not — the video needs alt mode.
- ADB wireless debugging enabled once, so UxSpace can start its own shell-uid helper.
  That helper is what creates trusted virtual displays for the workspace; see
  [`Android/docs/PRIVILEGE.md`](Android/docs/PRIVILEGE.md).

```
git clone --recurse-submodules https://github.com/elasticjava/uxspace.git
cd uxspace/Android
./gradlew installDebug
```

The Rust driver is built for `aarch64-linux-android` as part of that. You need a Rust
toolchain with that target and the Android NDK; everything else Gradle fetches.

---

## Repository layout

```
UxSpace/
├── Android/                  the app — see Android/README.md
│   └── glasses/viture-v2/    the open driver, as a submodule
├── Windows/                  the Windows app and its IddCx display driver
└── tools/                    the holodeck panorama renderer
```

The Windows side is upstream's and is untouched by this fork; it still expects the
proprietary SDK.

Both projects were merged in with their full upstream histories preserved via
`git subtree`, so the original commits are reachable as ancestors.

---

## Licence

The Android project is Apache 2.0 (`Android/LICENSE`). The Windows `driver/` is a fork of
Microsoft's `IddSampleDriver` and keeps its MIT licence
(`Windows/driver/UPSTREAM_LICENSE`). The viture-v2 driver is MIT.

Upstream UxSpace is by Demian Vladi — [demianvladi@gmail.com](mailto:demianvladi@gmail.com).
