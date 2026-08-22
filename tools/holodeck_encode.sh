#!/usr/bin/env bash
# Encodes a rendered holodeck panorama into a video a 360° player will accept,
# and optionally installs it on a connected phone.
#
# The panorama is a still. That is deliberate: head tracking supplies all the
# motion a 360° test needs, and a static frame is the only way to judge sharpness
# without bitrate and motion estimation getting in the way. It also costs almost
# nothing to encode, because every frame after the first is empty.
#
# Usage:
#   holodeck_encode.sh <panorama.png> [--layout sbs|ou] [--seconds 20] [--push]
set -euo pipefail

PNG=${1:?usage: holodeck_encode.sh <panorama.png> [--layout sbs|ou] [--seconds N] [--push]}
shift

LAYOUT=sbs
SECONDS_LONG=20
PUSH=0
while [ $# -gt 0 ]; do
    case "$1" in
        --layout) LAYOUT=$2; shift 2 ;;
        --seconds) SECONDS_LONG=$2; shift 2 ;;
        --push) PUSH=1; shift ;;
        *) echo "unknown option: $1" >&2; exit 2 ;;
    esac
done

# The file name carries the packing. It is not decoration: the `st3d` box is the
# only authoritative record and ffmpeg cannot write one into MP4, so players fall
# back to reading the name — a convention cameras and editors already follow.
OUT="$(dirname "$PNG")/holodeck_360_3D_${LAYOUT}.mp4"

DIMS=$(ffprobe -v error -show_entries stream=width,height -of csv=p=0:s=x "$PNG")
echo "source panorama: $DIMS ($LAYOUT)"

# x265 at a low CRF on a still image costs nothing and leaves the grid lines
# alone; at default quality they pick up ringing that reads as softness.
ffmpeg -y -loglevel error -stats \
    -loop 1 -i "$PNG" \
    -t "$SECONDS_LONG" -r 30 \
    -c:v libx265 -preset medium -crf 16 -pix_fmt yuv420p \
    -x265-params "keyint=60:min-keyint=60" \
    -tag:v hvc1 \
    -movflags +faststart \
    "$OUT"

echo "wrote $OUT ($(du -h "$OUT" | cut -f1))"

if [ "$PUSH" = "1" ]; then
    adb push "$OUT" "/sdcard/Movies/$(basename "$OUT")"
    # Without this the file exists but MediaStore has not indexed it, so it does
    # not appear in the app's library.
    adb shell am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE \
        -d "file:///sdcard/Movies/$(basename "$OUT")" >/dev/null
    echo "installed as /sdcard/Movies/$(basename "$OUT")"
fi
