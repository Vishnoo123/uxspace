# Media — playing anything, anywhere in the room

Where the 360° player is now, what the established players do that it does not,
and the order in which to close the gap.

Written after a review of the field. Three of the four leading players are
closed, so what follows compares their *behaviour*; the architecture is taken
from the ones that are open.

---

## 1. What the review found

### The closed players

| | Skybox VR | DeoVR | HereSphere | Pigasus |
|---|---|---|---|---|
| Runs on | Quest, Pico, Vive | Quest, PC, Pico | Quest, PC | Quest |
| Local files | ✓ folders, thumbnails, resume | ✓ | ✓ | ✓ |
| Network | SMB, WebDAV, DLNA, Plex | streaming catalogue | SMB | UPnP/DLNA, Samba |
| Flat video | ✓ virtual cinema, adjustable screen | ✓ | ✓ | ✓ |
| 360 / 180 / fisheye | ✓ auto-detect | ✓ | ✓ best-in-class stereo | ✓ |
| Subtitles | ✓ | ✓ | ✓ | ✓ |
| HDR | ✓ | — | ✓ | — |

The consistent shape across all four: **a browsable library over several kinds
of source, a player that adapts its geometry to the file, and playback state
remembered per file.** None of them is only a renderer.

Two things stand out as genuinely ahead of what a first implementation reaches
for. HereSphere estimates depth per frame to adjust stereo convergence, which is
a different order of ambition. And every one of them treats **flat video on a
big virtual screen** as the main use, with 360° as the speciality — the reverse
of the assumption this player was built on.

### The open ones

**Kodi** is where the plugin idea comes from, and its contract is worth copying
almost exactly. An add-on is invoked with a `plugin://addon.id/path?query` URL
and must end in one of two ways: emit a **directory listing**
(`addDirectoryItem` … `endOfDirectory`), or **resolve a single playable item**
(`setResolvedUrl`). Which one is expected is decided by how the parent listing
declared the item. All state lives in the URL, because the add-on process is torn
down between calls.

The duality — *browse* or *resolve* — is the right abstraction and generalises
well; Kodi reuses it for metadata scrapers too. The stateless re-invocation is
not worth copying: it exists because add-ons are separate Python processes, and
its weakest point is exactly the seam it creates. An item declared playable
without the matching `isPlayable` property gets called back with an invalid
handle, which is a runtime failure for what a type system should have refused.
In one process, a sealed type makes the folder/leaf distinction unrepresentable
wrongly.

**Media3** already supplies the transport half of the plugin structure, which is
worth being clear about before building a second one. `DataSource` with its
`Factory` is the extension point; `DefaultDataSource` dispatches by scheme and
covers `file`, `content`, `asset`, `rawresource`, `data`, `http(s)`, `rtmp` and
`udp` out of the box. `ResolvingDataSource` exists precisely for late resolution
— a URI that must be turned into a real one, with headers, at open time. A
network source is therefore a `DataSource.Factory` plus a way to browse, not a
new player.

**VLC** solves the same problem one layer lower, in C, with modules for access,
demux and decode. Its breadth comes from decoding formats hardware will not, and
that is not where 360° material lives.

**Breezy Desktop** is the closest open project in spirit — head-tracked virtual
monitors, and it supports VITURE well — but it has no media path at all. Nothing
to take beyond the confirmation that the two halves have not been combined.

### Where this player stands

Ahead: an open driver, per-eye rendering into the glasses' own side-by-side
mode, prediction against the display pipeline, and mesh projections read out of
the file. Behind: everything about being a *library* rather than a *renderer*.

The honest summary is that the hard part — geometry, stereo, tracking — is done,
and the ordinary part is missing. Which suggests not building the ordinary part
twice: see section 10.

---

## 2. Problem definition

**Solve:** play any video the wearer can reach, from wherever it lives, with the
geometry the file actually calls for, and remember what was learned about it.

**Deliberately not solving:** a streaming catalogue of someone else's content;
DRM; transcoding; depth-estimated stereo convergence.

---

## 3. Ubiquitous language

| Term | Means |
|---|---|
| **Media provider** | A place things can be played from: this phone, a share, a server, a link. Browsable, and able to turn one of its entries into something playable. |
| **Node** | One thing in a provider's tree. Either a **folder** or an **item**; never both, never neither. |
| **Item** | A single piece of media, identified within its provider. |
| **Playable** | An item resolved to the point of playing: a URI, how to fetch it, and any headers. Short-lived — a signed URL may expire. |
| **Spatial format** | How a file maps onto geometry: its **projection** (flat, 360°, VR180, mesh-from-file) and its **frame packing** (2D, over-under, side-by-side). |
| **Verdict** | Where a spatial format came from: guessed, read from the file, or chosen by the wearer. A chosen verdict outranks the others and is remembered. |
| **Screen** | The geometry a flat item is played on — a rectangle at a distance, optionally curved. Not a *workspace* screen; those are virtual monitors. |

Note the collision to avoid: Media3 also has a type called `MediaSource`, and it
means something else entirely. The domain says **provider**; `MediaSource` stays
inside the infrastructure adapters.

---

## 4. Bounded contexts

```
   ┌─────────────────────┐        ┌──────────────────────┐
   │   Media library     │ item   │  Spatial playback    │
   │  providers, nodes,  ├───────►│  projection, stereo, │
   │  verdicts, resume   │        │  screen, head pose   │
   └─────────┬───────────┘        └──────────┬───────────┘
             │                               │
   ┌─────────▼───────────┐        ┌──────────▼───────────┐
   │ Adapters:           │        │ Adapters:            │
   │ MediaStore, link,   │        │ ExoPlayer, GL,       │
   │ Kodi JSON-RPC       │        │ viture-v2 driver     │
   └─────────────────────┘        └──────────────────────┘
```

**Media library** owns what exists and what is known about it. **Spatial
playback** owns how it is drawn, and is the existing `PanoramaLayer` grown a
flat case. They meet at one hand-off: an item plus a spatial format.

Anti-corruption layer at both lower edges. `Format`, `Tracks`, `DataSource` and
`Uri` are infrastructure vocabulary; the domain sees `Item`, `Playable` and
`SpatialFormat`.

---

## 5. Aggregates and their invariants

**`MediaProvider`** — aggregate root, identified by its id.
- Every node it returns is reachable from it; a path from one provider is
  meaningless to another.
- `resolve` is only defined for items. Folders have no playable form.

**`SpatialFormat`** — value object, `(projection, packing)`.
- Immutable. Correcting a format produces a new one with a stronger verdict, it
  does not mutate the old.
- A mesh-from-file projection ignores the projection setting entirely: the mesh
  states the coverage more exactly than any enum.

**`PlaybackMemory`** — aggregate over one item's history.
- Keyed by a stable item identity, not by a URI: a share remounts under a
  different path, and a signed URL changes every time.
- Holds the last position and any chosen format.
- A position within the last few seconds of the duration means finished, not
  resumable.

---

## 6. Domain events

| Event | Fires when | Carried to |
|---|---|---|
| `PlaybackStarted(item, format)` | a playable is handed to the renderer | telemetry, the in-view HUD |
| `FormatCorrected(item, format)` | the wearer overrides a guess | `PlaybackMemory`, so the correction survives |
| `PositionRecorded(item, ms)` | periodically, and on stop | `PlaybackMemory` |
| `ProviderFailed(provider, cause)` | a share is unreachable | the library UI, which must degrade rather than hang |

`FormatCorrected` is the one that pays for itself immediately. Today every
correction is forgotten the moment the file closes, and the same file is
mis-guessed the same way tomorrow.

---

## 7. Layers

- **Domain** (`:spatial`, no Android imports): `MediaProvider` port, `Node`,
  `Item`, `Playable`, `SpatialFormat`, `PlaybackMemory`, format inference.
- **Application**: `MediaLibrary` — the set of providers, browse navigation, the
  hand-off to playback.
- **Infrastructure**: `MediaStoreProvider`, `UrlProvider`, `SmbProvider`,
  `WebDavProvider`, `DlnaProvider`; the ExoPlayer and GL adapters.
- **Presentation** (`:app`): the library surface, the in-view playback HUD.

Format inference is domain logic and already unit-tested on a plain JVM; keeping
it free of Android types is what makes that possible, and it stays that way.

---

## 8. Test strategy

- **Unit, domain** — format inference against name and frame shape, verdict
  precedence, resume thresholds, path handling for each provider. On the JVM,
  no device.
- **Unit, format parsing** — mesh box decoding, already done by building files
  rather than asserting on fixtures.
- **Integration** — each provider against a fake of its protocol; a local HTTP
  server, an SMB container for the share provider.
- **On the glasses** — geometry and stereo. Not automatable, and the review of
  this session is a reminder why: an upside-down sphere, a letterboxed
  panorama and a dual-fisheye source all passed every automated check and were
  caught by looking.

TDD order per phase: inference and navigation first, adapters second, geometry
last, because geometry is the part a test cannot judge.

---

## 9. Risks

| Risk | Mitigation |
|---|---|
| Kodi absent, or its web server switched off | It is one provider among several; the local and link providers do not depend on it. The library shows it as unavailable and carries on. |
| Kodi's API drifting | `JSONRPC.Version` is checked once per connection; even version numbers are the stable ones. |
| A hung share freezing the library | Every provider call has a timeout and runs off the main thread; the UI shows a failed provider rather than waiting on it. |
| Credentials | Android Keystore, never in preferences. Nothing is logged. |
| Scope: this could become Kodi | The remit is playback in a spatial workspace. No transcoding, no scrapers, no catalogue. |
| The renderer path is the one thing that cannot be tested without hardware | Keep geometry changes small and separate from library changes, so a bad frame has an obvious cause. |

---

## 10. Kodi, rather than a plugin system of our own

The plugin structure this needs already exists, is twenty years old, and has
thousands of add-ons written against it. Building a second one would be the
wrong kind of work.

**Kodi is adopted as the media application; this stays the display.** It supplies
the library, the network shares, the scrapers and the add-ons. Projection,
stereo and head tracking stay here, because that is the part nothing else does.

### How

Kodi exposes JSON-RPC over HTTP, and the shape of that API is the same
browse/resolve duality described above:

| Need | Call |
|---|---|
| Top-level sources | `Files.GetSources(media: "video")` |
| Browse a folder, a share, **or an add-on** | `Files.GetDirectory(directory, media, properties)` |
| Turn an entry into a stream | `Files.PrepareDownload(path)` → `http://host:port/<details.path>` |
| Compatibility | `JSONRPC.Version` |

`Files.GetDirectory` takes a `plugin://addon.id/...` path like any other, so every
installed add-on becomes a source here without a line of add-on code. That is the
whole of the "arbitrary media" requirement, answered by someone else.

It answers more than that. Requesting
`properties: ["file", "streamdetails", "resume", "thumbnail", "art", "duration"]`
returns, per entry:

- `streamdetails.video[].stereomode` — the frame packing, **from Kodi's own scan
  rather than guessed from a filename**. Note the key is lowercase in JSON-RPC
  even though Kodi's Python API spells it `stereoMode`.
- `streamdetails.video[].width` / `height` / `aspect` — the same numbers the
  coverage inference wants, before opening the file.
- `resume: {position, total}` — where it was left, in seconds.

So the two guesses this player currently makes become answers, and resume comes
for free for anything in Kodi's library.

### Licence

Kodi is GPL-2.0-or-later. This talks to it over a network API, as a separate
process. That is not linking and carries no obligation onto this codebase — the
same relationship any Kodi remote has. Nothing of Kodi's is bundled, and it is
the user who installs it.

### What Kodi cannot hand over

Some add-ons resolve to a `plugin://` stream only Kodi itself can play, and
anything with DRM will not leave its process. For those there is a second, much
simpler path that **already works today**: Kodi is an Android app, and UxSpace
already launches Android apps onto virtual displays in the workspace. Installing
Kodi and opening it gives a full media centre on a floating screen right now,
without any of the work below — just without projection, stereo or head-tracked
video.

The two paths are complementary: JSON-RPC for anything that resolves to a
stream, "open in Kodi" for the rest.

### What it does not remove

The port stays. Kodi is one provider among several, not the only way in — a
phone with videos on it should not need a media centre installed, and a pasted
link should not either. What Kodi removes is the need to write SMB, WebDAV and
UPnP providers, which was most of the original phase 3.

---

## 11. The plan

Each phase stands on its own and leaves the app working.

### Phase 1 — The port, and Kodi as its first serious provider

- `MediaProvider` port with the browse/resolve duality, as a sealed `Node` type.
- `MediaStoreProvider` (what `PanoramaCatalogue` does today) and `UrlProvider`.
- `KodiProvider` over JSON-RPC: sources, folders, add-ons, and the format and
  resume information that comes with them.
- `PlaybackMemory` for providers that cannot remember for themselves.

*Done when:* a film on a NAS, reached through Kodi, plays on the sphere with the
right packing, and resumes where it stopped — without SMB code here.

### Phase 2 — A library instead of a settings tab

- Move the library out of the settings panel into its own surface, reachable
  from the app drawer and the desktop.
- Thumbnails, durations, resume markers — all of which Kodi already provides.
- Playback controls that deserve the name: a seek bar, not two ten-second
  buttons.

*Done when:* a video can be found, played, left and resumed without opening
settings.

### Phase 3 — Flat video on a screen in the room ✓ built, unverified

- `Projection::Flat`: a screen sized by the angle it subtends, at an adjustable
  distance, curving from a plane to an arc every part of which is equidistant.
- The default now, rather than a sphere: a panorama has to show itself, through
  a name or a frame shape that ordinary pictures do not take.
- Side-by-side and over-under 3D on the screen, with an eye offset — a screen
  stands at a real distance, unlike a sphere, so each eye sees it from where
  that eye is.

Also fixed the packing heuristic, which read every frame as though it were
equirectangular and so called any four-by-three film over-under 3D.

*Still to check on the glasses:* whether the default size and curvature are
comfortable, and whether the eye offset places the screen where it should be.

### Phase 4 — The things that make it usable for an evening

- Subtitles, rendered into the scene rather than into a flat overlay.
- An in-view playback HUD, so the phone is not needed mid-film.
- Audio track selection.

### Phase 5 — Stereo quality

- Per-file interpupillary distance and convergence, remembered.
- HDR: establish whether the panel and the pipeline can carry it before
  promising it.

## 12. What is already done

For the avoidance of re-work:

- Decoding via ExoPlayer, with `st3d` stereo mode read from the container.
- Equirectangular 360° and VR180 spheres, generated in the driver.
- Mesh projections parsed from `sv3d`/`proj`/`mshp` and drawn from the file's
  own geometry.
- Per-eye rendering into the glasses' side-by-side mode.
- Frame packing and coverage inference from name and frame shape, overridable.
- Zoom as a field-of-view change, at the panel's true angle.
