#!/usr/bin/env python3
"""Renders a stereoscopic 360° test panorama — a lit grid room, holodeck style.

Openly licensed 360° footage is almost all monoscopic, and the little that is
stereoscopic is low resolution. That makes it hard to tell a bug in a player
apart from a bad source file. This renders a reference instead: geometry that is
known exactly, lines that are sharp by construction, and disparity computed from
the scene rather than faked, so anything wrong on screen is the player's fault.

The output is an over-under or side-by-side equirectangular pair, ready to encode
and hand to any 360° player.

## Omnidirectional stereo

A stereo panorama cannot be rendered from two fixed eye positions. Two fixed
eyes give correct disparity straight ahead, none at 90° — where the eye offset
lies along the view direction — and inverted disparity behind. The standard
answer, and what camera rigs like Jump produce, is omnidirectional stereo: each
column of the image is rendered from an eye that sits on a small circle, offset
perpendicular to that column's viewing direction. Every azimuth then gets the
same horizontal disparity it would have if you were facing it.

The offset tapers with elevation, `cos(latitude)`, so both eyes converge to one
point at the zenith and the nadir. Without the taper the two images disagree
about which way is up near the poles, and the result cannot be fused.

Usage:
    holodeck_ods.py out.png [--width 4096] [--layout sbs|ou|mono] [--samples 3]
"""

from __future__ import annotations

import argparse
import sys

import numpy as np

# --- The room ---------------------------------------------------------------
#
# Eye height is the origin, so the floor is below zero. A room a little wider
# than it is tall puts the walls at a comfortable few metres — near enough for
# the parallax to be obvious, far enough not to feel like a box.

FLOOR_Y = -1.6
CEILING_Y = 1.5
HALF_EXTENT = 4.0

#: Metres between grid lines, and between the brighter major lines.
GRID_STEP = 0.5
MAJOR_STEP = 2.0
#: Line half-width in metres, on top of the one-pixel floor applied per hit.
LINE_HALF_WIDTH = 0.006
MAJOR_HALF_WIDTH = 0.011

#: The horizontal grid is shifted half a cell so that no line passes through the
#: room's vertical axis. Directly overhead is a single point that equirectangular
#: projection smears across the whole top row of the image, so a line crossing
#: there paints the entire row — a bright band across the sky, from geometry that
#: is perfectly correct. The vertical grid keeps its phase, which puts a major
#: line at eye height: a horizon to judge the rest against.
HORIZONTAL_PHASE = GRID_STEP * 0.5

#: Interpupillary distance. The adult median; also what the renderer assumes.
IPD = 0.063

GRID_COLOUR = np.array([1.00, 0.72, 0.22], dtype=np.float32)
MAJOR_COLOUR = np.array([1.00, 0.88, 0.55], dtype=np.float32)
PILLAR_COLOUR = np.array([0.30, 0.85, 1.00], dtype=np.float32)
PILLAR_MAJOR = np.array([0.70, 0.95, 1.00], dtype=np.float32)

#: Fill colour per face, indexed by the axis its normal lies along, so the
#: surfaces between the lines are still distinguishable. A pure black room reads
#: as lines floating in a void; a faint fill reads as a room.
FACE_FILL = np.array(
    [
        [0.030, 0.032, 0.042],  # side walls, neutral
        [0.042, 0.036, 0.028],  # floor and ceiling, a shade warmer
        [0.026, 0.030, 0.040],  # end walls, a shade cooler
    ],
    dtype=np.float32,
)
PILLAR_FILL = np.array([0.030, 0.055, 0.070], dtype=np.float32)


def boxes() -> list[tuple[np.ndarray, np.ndarray, bool]]:
    """The solid objects, as `(min, max, is_pillar)` axis-aligned boxes.

    A ring of pillars at 2 m and three cubes at 1, 1.6 and 3 m. Their whole job
    is to sit at known, different distances: disparity is the only depth cue in
    a scene with no shading, and objects at several depths make a wrong
    interpupillary distance or a swapped eye immediately visible.
    """
    out: list[tuple[np.ndarray, np.ndarray, bool]] = []
    for i in range(8):
        angle = i * np.pi / 4.0 + np.pi / 8.0
        cx = 2.0 * np.sin(angle)
        cz = -2.0 * np.cos(angle)
        half = 0.09
        out.append((
            np.array([cx - half, FLOOR_Y, cz - half], dtype=np.float32),
            np.array([cx + half, CEILING_Y, cz + half], dtype=np.float32),
            True,
        ))
    for distance, size, height in ((1.0, 0.16, -0.35), (1.6, 0.24, 0.30), (3.0, 0.40, -0.05)):
        angle = {1.0: -0.6, 1.6: 0.9, 3.0: 2.4}[distance]
        cx = distance * np.sin(angle)
        cz = -distance * np.cos(angle)
        out.append((
            np.array([cx - size, height - size, cz - size], dtype=np.float32),
            np.array([cx + size, height + size, cz + size], dtype=np.float32),
            True,
        ))
    return out


ROOM_MIN = np.array([-HALF_EXTENT, FLOOR_Y, -HALF_EXTENT], dtype=np.float32)
ROOM_MAX = np.array([HALF_EXTENT, CEILING_Y, HALF_EXTENT], dtype=np.float32)


def _slab(origin: np.ndarray, direction: np.ndarray, lo: np.ndarray, hi: np.ndarray):
    """Ray-box distances, as `(t_near, t_far)`. Misses have `t_near > t_far`."""
    # A direction component of exactly zero would divide by zero; nudging it is
    # cheaper than masking and gives the same answer everywhere it matters.
    safe = np.where(np.abs(direction) < 1e-9, 1e-9, direction)
    t0 = (lo - origin) / safe
    t1 = (hi - origin) / safe
    near = np.minimum(t0, t1).max(axis=-1)
    far = np.maximum(t0, t1).min(axis=-1)
    return near, far


def _line_distance(coord: np.ndarray, step: float, phase: float) -> np.ndarray:
    """Distance from `coord` to the nearest grid line of this spacing."""
    scaled = (coord - phase) / step
    return np.abs(scaled - np.round(scaled)) * step


def _coverage(coord: np.ndarray, step: float, phase: np.ndarray, half_width: float,
              pixel: np.ndarray) -> np.ndarray:
    """Whether a point lies on a grid line of this spacing.

    `pixel` is the world size of one output pixel there. A line thinner than that
    is widened to it, so distant lines stay solid instead of breaking into dashes
    as they drift across the sampling grid.
    """
    scaled = (coord - phase) / step
    distance = np.abs(scaled - np.round(scaled)) * step
    return (distance < np.maximum(half_width, pixel)).astype(np.float32)


def _shade(hit, normal_axis, distance, pillar, pixel_angle: float):
    """Colour for a set of hit points."""
    pixel = distance * pixel_angle

    # The two coordinates lying in the hit face. `a` is the vertical one on the
    # x-normal walls, `b` on the z-normal ones; everywhere else both are
    # horizontal and take the half-cell phase shift.
    a = np.where(normal_axis == 0, hit[..., 1], hit[..., 0])
    b = np.where(normal_axis == 2, hit[..., 1], hit[..., 2])

    minor = np.zeros(a.shape, dtype=np.float32)
    major = np.zeros(a.shape, dtype=np.float32)
    for coord, vertical in ((a, normal_axis == 0), (b, normal_axis == 2)):
        phase = np.where(vertical, 0.0, HORIZONTAL_PHASE).astype(np.float32)
        minor = np.maximum(minor, _coverage(coord, GRID_STEP, phase, LINE_HALF_WIDTH, pixel))
        major = np.maximum(major, _coverage(coord, MAJOR_STEP, phase, MAJOR_HALF_WIDTH, pixel))

    fill = np.where(pillar[..., None], PILLAR_FILL, FACE_FILL[normal_axis])
    colour = np.where(
        minor[..., None] > 0,
        np.where(pillar[..., None], PILLAR_COLOUR, GRID_COLOUR),
        fill,
    )
    colour = np.where(
        major[..., None] > 0,
        np.where(pillar[..., None], PILLAR_MAJOR, MAJOR_COLOUR),
        colour,
    )

    # Gentle falloff, so the far wall reads as far even before the eyes disagree
    # about it. Barely a third of a stop across the room — enough to separate the
    # planes, not enough to hide the grid.
    falloff = (1.0 / (1.0 + 0.06 * distance))[..., None].astype(np.float32)
    return np.clip(colour * (0.78 + 0.40 * falloff), 0.0, 1.0)


def trace(origin: np.ndarray, direction: np.ndarray, pixel_angle: float) -> np.ndarray:
    """Colours for a batch of rays, shaped `(..., 3)`."""
    # The room, hit from the inside: the far intersection is the wall.
    _, t_room = _slab(origin, direction, ROOM_MIN, ROOM_MAX)
    best_t = t_room
    axis_of = np.zeros(direction.shape[:-1], dtype=np.int8)
    is_pillar = np.zeros(direction.shape[:-1], dtype=bool)

    hit = origin + direction * best_t[..., None]
    # Which face of the room: whichever coordinate is at its extreme.
    to_lo = np.abs(hit - ROOM_MIN)
    to_hi = np.abs(hit - ROOM_MAX)
    axis_of = np.minimum(to_lo, to_hi).argmin(axis=-1).astype(np.int8)

    for lo, hi, pillar in boxes():
        near, far = _slab(origin, direction, lo, hi)
        strikes = (near <= far) & (near > 1e-4) & (near < best_t)
        if not strikes.any():
            continue
        best_t = np.where(strikes, near, best_t)
        point = origin + direction * near[..., None]
        centre = (lo + hi) * 0.5
        extent = (hi - lo) * 0.5
        face = (np.abs(point - centre) / extent).argmax(axis=-1).astype(np.int8)
        axis_of = np.where(strikes, face, axis_of)
        is_pillar = np.where(strikes, pillar, is_pillar)

    hit = origin + direction * best_t[..., None]
    return _shade(hit, axis_of, best_t, is_pillar, pixel_angle)


def render_eye(width: int, height: int, eye_sign: float, samples: int, rows: int = 128):
    """One eye of an omnidirectional stereo panorama, as float RGB.

    `eye_sign` is -1 for the left eye and +1 for the right.
    """
    out = np.empty((height, width, 3), dtype=np.float32)
    half_ipd = IPD * 0.5 * eye_sign
    # Radians per output pixel, for keeping lines at least a pixel wide.
    pixel_angle = 2.0 * np.pi / width
    # Sub-pixel offsets for supersampling, on a regular grid.
    offsets = (np.arange(samples, dtype=np.float32) + 0.5) / samples

    for y0 in range(0, height, rows):
        y1 = min(y0 + rows, height)
        band = np.zeros((y1 - y0, width, 3), dtype=np.float32)

        for dy in offsets:
            v = (np.arange(y0, y1, dtype=np.float32) + dy) / height
            lat = (0.5 - v) * np.pi
            sin_lat = np.sin(lat)[:, None]
            cos_lat = np.cos(lat)[:, None]

            for dx in offsets:
                u = (np.arange(width, dtype=np.float32) + dx) / width
                lon = (u - 0.5) * 2.0 * np.pi
                sin_lon = np.sin(lon)[None, :]
                cos_lon = np.cos(lon)[None, :]

                direction = np.stack(
                    np.broadcast_arrays(
                        cos_lat * sin_lon,
                        np.broadcast_to(sin_lat, (y1 - y0, width)),
                        -cos_lat * cos_lon,
                    ),
                    axis=-1,
                ).astype(np.float32)

                # The eye sits perpendicular to this column's azimuth, tapered to
                # nothing at the poles so both eyes agree about up.
                radius = half_ipd * cos_lat
                origin = np.stack(
                    np.broadcast_arrays(
                        radius * cos_lon,
                        np.zeros((y1 - y0, width), dtype=np.float32),
                        radius * sin_lon,
                    ),
                    axis=-1,
                ).astype(np.float32)

                band += trace(origin, direction, pixel_angle)

        out[y0:y1] = band / (samples * samples)
        print(f"  rows {y1}/{height}", end="\r", file=sys.stderr, flush=True)

    print(file=sys.stderr)
    return out


def to_srgb(linear: np.ndarray) -> np.ndarray:
    """The grid is authored in display space already; only clamp and quantise."""
    return (np.clip(linear, 0.0, 1.0) * 255.0 + 0.5).astype(np.uint8)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", help="PNG to write")
    parser.add_argument("--width", type=int, default=4096, help="width per eye")
    parser.add_argument("--layout", choices=("sbs", "ou", "mono"), default="sbs")
    parser.add_argument("--samples", type=int, default=3, help="supersampling, per axis")
    args = parser.parse_args()

    width = args.width
    height = width // 2  # Equirectangular is 2:1 by definition.

    if args.layout == "mono":
        # One eye at the centre: the same panorama, all of the pixel budget spent
        # on resolution instead of on a second view. Sharper, and flat.
        print(f"single view {width}x{height}, {args.samples}x{args.samples} samples", file=sys.stderr)
        frame = render_eye(width, height, 0.0, args.samples)
    else:
        print(f"left eye  {width}x{height}, {args.samples}x{args.samples} samples", file=sys.stderr)
        left = render_eye(width, height, -1.0, args.samples)
        print(f"right eye {width}x{height}", file=sys.stderr)
        right = render_eye(width, height, +1.0, args.samples)
        axis = 1 if args.layout == "sbs" else 0
        frame = np.concatenate([left, right], axis=axis)

    from PIL import Image

    Image.fromarray(to_srgb(frame)).save(args.output)
    print(f"wrote {args.output} ({frame.shape[1]}x{frame.shape[0]}, {args.layout})", file=sys.stderr)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
