#!/bin/bash
# Runs Flux in GitHub's iPhone simulator with -FluxSelfTest, takes screenshots, then checks the results.
set -uo pipefail
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
OUT="$ROOT/ios/test/out"
mkdir -p "$OUT"
APP="$ROOT/ios/build/sim/Debug-iphonesimulator/Flux.app"
BID=app.flux.editor
[ -d "$APP" ] || { echo "no simulator app at $APP"; exit 1; }

# the newest iOS with an iPhone 16 (or any iPhone)
UDID=$(xcrun simctl list devices available -j | python3 -c '
import json, sys, re
d = json.load(sys.stdin)["devices"]
best = None
for rt, devs in d.items():
    m = re.search(r"iOS-(\d+)-(\d+)", rt)
    if not m: continue
    v = (int(m.group(1)), int(m.group(2)))
    for x in devs:
        if not x["name"].startswith("iPhone"): continue
        score = (v, x["name"] in ("iPhone 16", "iPhone 16 Pro", "iPhone 15"), x["name"])
        if best is None or score > best[0]: best = (score, x["udid"], x["name"], rt)
print(best[1]); print(best[2] + " / " + best[3], file=sys.stderr)
')
echo "simulator: $UDID"
xcrun simctl boot "$UDID" 2>/dev/null || true
xcrun simctl bootstatus "$UDID" -b > /dev/null
xcrun simctl install "$UDID" "$APP"
for s in photos-add photos microphone; do xcrun simctl privacy "$UDID" grant $s $BID 2>/dev/null || true; done

# first start makes Flux's folders
xcrun simctl launch "$UDID" $BID > /dev/null
sleep 8
xcrun simctl terminate "$UDID" $BID 2>/dev/null || true
DATA=$(xcrun simctl get_app_container "$UDID" $BID data)
FLUX="$DATA/Library/Application Support/Flux"
mkdir -p "$FLUX/test"
rm -rf "$FLUX/test-out"

# test media (the same as the Android test)
ffmpeg -v error -y -f lavfi -i testsrc2=size=1280x720:rate=30:d=6 -f lavfi -i sine=f=330:d=6 -c:v libx264 -profile:v high -pix_fmt yuv420p -c:a aac -shortest "$OUT/clip.mp4"
ffmpeg -v error -y -f lavfi -i "sine=f=220:d=8" -metadata artist="Some Band" -metadata album="Nights" -metadata track=3 -c:a libmp3lame "$OUT/song.mp3"
cp "$OUT/clip.mp4" "$OUT/song.mp3" "$FLUX/test/"

xcrun simctl launch "$UDID" $BID -FluxSelfTest
xcrun simctl io "$UDID" screenshot "$OUT/1-start.png" > /dev/null 2>&1 || true
last=""
for i in $(seq 1 180); do
  sleep 4
  [ -f "$FLUX/test-out/done" ] && break
  st=$(cat "$FLUX/test-out/stage" 2>/dev/null || true)
  if [ -n "$st" ] && [ "$st" != "$last" ]; then xcrun simctl io "$UDID" screenshot "$OUT/2-$st.png" > /dev/null 2>&1 || true; last="$st"; fi
  if [ $((i % 15)) -eq 0 ]; then xcrun simctl io "$UDID" screenshot "$OUT/t-$i.png" > /dev/null 2>&1 || true; tail -2 "$FLUX/test-out/results.json" 2>/dev/null | head -1; fi
done
xcrun simctl io "$UDID" screenshot "$OUT/9-end.png" > /dev/null 2>&1 || true
cp "$FLUX/test-out/"* "$OUT/" 2>/dev/null || true
EXP=$(cat "$FLUX/test-out/export-path.txt" 2>/dev/null || true)
[ -n "$EXP" ] && [ -f "$EXP" ] && cp "$EXP" "$OUT/export.mp4"
xcrun simctl spawn "$UDID" log show --last 20m --style compact --predicate 'process == "Flux"' > "$OUT/device-log.txt" 2>/dev/null || true
node "$ROOT/ios/test/check.mjs" "$OUT"
