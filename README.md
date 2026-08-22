# UxSpace

> **U✦Space** — *Your space. Any screen.*

Turn **any AR/XR glasses** (or any external display) into a **head-tracked spatial
workspace** — multiple virtual monitors floating in front of you, arranged in selectable
layouts, that stay fixed in space as you look around.

UxSpace is vendor-agnostic by design: head tracking sits behind an interface, so adding
another vendor (XREAL, Rokid, OpenXR, …) means writing one provider, not rewriting the
app. It was **developed and tested on [VITURE](https://www.viture.com) glasses**, which
is the current reference implementation.

> **Fork note.** This fork replaces VITURE's proprietary SDK on the Android side with
> [viture-v2](https://github.com/elasticjava/viture-v2), an open Rust driver built from
> source as part of the build. No developer-access request, no vendored binaries. It
> covers Gen2 glasses (Pro 2 XR and relatives); Carina/6DOF hardware still needs the
> vendor SDK and is therefore unsupported here. See
> [`Android/README.md`](Android/README.md#the-glasses-driver).

This is a monorepo with two independent implementations of the same idea, sharing a
common architecture vocabulary (`tracking` / `viture` / `spatial`), the `UxSpace`
identifier, and the proprietary VITURE SDK:

| Platform | Path | What it is | Status |
|----------|------|------------|--------|
| **Android** | [`Android/`](Android/) | A DeX-style spatial desktop driven from the phone — taskbar, app drawer, multi-window framework, phone-as-trackpad, BT keyboard/mouse. The glasses are a USB-C external display the app owns. | **Alpha PoC** — desktop, windowing, head tracking, hotkeys, raw-mouse path all work today. |
| **Windows** | [`Windows/`](Windows/) | Up to three **virtual monitors** captured and rendered into the glasses in stereo, with 6DOF head tracking. Uses a forked IddCx virtual-display driver. | **W3 in progress** — driver, capture, stereo output, head tracking, multi-monitor live; settings/lifecycle still ahead. |

Android is the canonical reference for the shared layering; the Windows side mirrors
its module contracts. See each project's `docs/ARCHITECTURE.md`.

## 360° video

The Android side plays equirectangular 360° video as the environment around you — with
head tracking, pinch to zoom, and stereoscopic 3D where the footage carries it. Hand a
video to UxSpace from any file manager ("Open with"), or pick one in the settings panel
under **360° & 3D**.

Zooming a panorama narrows the field of view rather than moving the camera; there is
nothing to move towards, because the image is at infinity.

Stereoscopic 360° files carry both eyes in one frame, usually stacked. UxSpace guesses
the packing from the file name and the frame's shape and lets you correct it — the
convention is recorded in an `st3d` box that Android's media APIs do not expose. A sender
that knows can declare it in the `com.uxspace.extra.PANORAMA_LAYOUT` intent extra.

Turning on **Side-by-side 3D** renders a separate image per eye and switches the glasses
into their side-by-side display mode, where each half of a 3840×1080 frame reaches one
eye at a full 1920×1080. That applies to the workspace as well as to video.

The geometry and the per-frame camera come from the Rust driver — see the
[`render` feature](https://github.com/elasticjava/viture-v2#the-render-feature).

## Repository layout

```
UxSpace/
├── Android/      Android app (Kotlin/Compose + native VITURE SDK)  — see Android/README.md
├── Windows/      Windows app + IddCx driver (C++17 / DX11 / WDK)   — see Windows/README.md
└── Viture/       Proprietary VITURE SDK (Android + Windows)        — NOT committed (see below)
```

Both projects were merged in with their full upstream histories preserved via
`git subtree`; the original per-project commits are reachable as ancestors of `main`.

## The VITURE SDK is not committed

`Viture/` holds the proprietary VITURE SDK (~174 MB: native `.so`/`.dll` binaries,
headers, demos). It **must not be committed or redistributed** and is git-ignored at
the repo root.

Download it from the [VITURE Developer portal](https://www.viture.com/developer) and
place it at `Viture/SDK/` so both builds can find it:

- **Android** vendors it into the `:glasses` module's `jniLibs` / `cpp/include` (paths
  git-ignored). See `Android/docs/ARCHITECTURE.md`.
- **Windows** resolves `Viture/SDK/Windows` automatically (`viture/CMakeLists.txt` tries
  a vendored `viture/sdk/` copy first, then this sibling path; override with
  `-DUXSPACE_VITURE_SDK_DIR=<path>`). Five runtime DLLs ship next to the exe.

## Hardware

UxSpace targets any AR/XR glasses that present as an external display and can supply a
head pose. The capability tiers it adapts to:

- **6DOF (rotation + translation)** — the full experience; the workspace stays fixed in
  world space as you move and look around.
- **3DOF (rotation only)** — the same tracker interface degrades gracefully; the UI
  hides translation controls.
- **No head tracker / any external display** — `PINNED` view + multiple virtual screens
  keep working.

**Reference hardware (developed and tested on):**

- **VITURE Luma / Luma Pro / Carina** — 6DOF via the SDK's bundled VIO.
- **VITURE Gen1 / Gen2** — 3DOF.

Other vendors (XREAL, Rokid, OpenXR, …) are not yet implemented but are a deliberate,
low-friction extension point — only `app` knows which vendor is in use.

## License

The Android project is licensed under the Apache License 2.0 (`Android/LICENSE`). The
Windows `driver/` is a fork of Microsoft's `IddSampleDriver` and retains its MIT license
(`Windows/driver/UPSTREAM_LICENSE`). The VITURE SDK is proprietary and is not part of
this repository.

## Contact

Maintained by Demian Vladi — [demianvladi@gmail.com](mailto:demianvladi@gmail.com).
