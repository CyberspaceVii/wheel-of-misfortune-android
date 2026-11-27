#!/usr/bin/env bash
# Wheel of Misfortune for Android. Plain SDK tools (aapt2, javac, d8, apksigner): no Gradle, no
# dependencies, no network.
#
#   ./build.sh [debug]         build build/wom.apk (debug: debuggable, WebView inspectable)
#   ./build.sh install         adb install -r build/wom.apk, then start it
#   ./build.sh voices          pull the phone's voice-queue.txt, render those lines with Piper,
#                              push them to the override folder (no rebuild needed)
#   ./build.sh push SRC [DEST] copy SRC into the override folder at www/DEST (default: SRC's name)
#   ./build.sh overrides       list what's in the override folder
#
# The game itself is upstream/ (a git submodule, untouched): public/ becomes assets/www/,
# server/starter-wheels.json becomes assets/starter-wheels.json. Update it with
#   git -C upstream pull   (or: git submodule update --remote)
# and rebuild. Piper lines for the starter wheels are rendered once into .cache/tts/ and bundled.
#
# The phone: $ANDROID_SERIAL, else the serial in .local/device (one line). adb always gets -s.
# Local settings (e.g. WOM_VOICE_MODEL, ANDROID_HOME) can go in .local/build.env.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
cd "$HERE"
# shellcheck source=/dev/null
[[ -f .local/build.env ]] && source .local/build.env

PKG=org.cyberspace7.wom
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/opt/android-sdk}}"
BT="$(ls -d "$SDK"/build-tools/* | sort -V | tail -1)"
PLATFORM="$(ls -d "$SDK"/platforms/android-* | sort -V | tail -1)"
JAR="$PLATFORM/android.jar"
MIN_SDK=30
TARGET_SDK=36
OUT="$HERE/build"
KS="$HERE/.local/wom.keystore"
KSPASS="$HERE/.local/wom.keystore.pass"
EXT="/sdcard/Android/data/$PKG/files"

adb_() {
  local s="${ANDROID_SERIAL:-}"
  [[ -z "$s" && -f "$HERE/.local/device" ]] && s="$(tr -d '[:space:]' < "$HERE/.local/device")"
  [[ -n "$s" ]] || { echo "set ANDROID_SERIAL or write the phone's serial to .local/device" >&2; exit 1; }
  adb -s "$s" "$@"
}

keystore() {
  [[ -f "$KS" ]] && return
  mkdir -p "$HERE/.local"
  umask 077
  head -c 24 /dev/urandom | base64 | tr -d '/+=' > "$KSPASS"
  keytool -genkeypair -keystore "$KS" -storepass:file "$KSPASS" -keypass:file "$KSPASS" -alias wom \
    -keyalg RSA -keysize 3072 -validity 18250 -dname "CN=Wheel of Misfortune" >/dev/null 2>&1
  echo "build: new signing key in .local/ (keep it: updates must be signed with the same key)"
}

build() {
  local debug="${1:-}"
  [[ -f upstream/public/index.html ]] || git submodule update --init upstream
  rm -rf "$OUT"
  mkdir -p "$OUT"/{assets/www/android,assets/www/media/tts,res,classes,dex,gen}

  # ---- assets: upstream untouched + the shim + bundled voice lines
  cp -a upstream/public/. "$OUT/assets/www/"
  cp app/web/shim.js app/web/app.css "$OUT/assets/www/android/"
  cp upstream/server/starter-wheels.json "$OUT/assets/starter-wheels.json"
  python3 tools/voices.py .cache/tts upstream/server/starter-wheels.json
  cp .cache/tts/*.mp3 "$OUT/assets/www/media/tts/" 2>/dev/null || true

  # ---- resources: values + the icon, drawn from upstream's heart
  mkdir -p "$OUT/res-src/drawable-xxxhdpi"
  cp -a app/res/. "$OUT/res-src/"
  magick -size 432x432 xc:none \( upstream/public/img/brand/heart-ink.png -alpha extract -background '#d2042d' \
    -alpha shape -resize 250x250 \) -gravity center -composite "$OUT/res-src/drawable-xxxhdpi/ic_fg.png"
  "$BT/aapt2" compile --dir "$OUT/res-src" -o "$OUT/res/res.zip"

  local vcode vname
  vcode=$(( $(date +%s) / 60 ))
  vname="$(git -C upstream describe --tags --always --dirty | sed "s/^v//")"
  "$BT/aapt2" link -o "$OUT/base.apk" -I "$JAR" --manifest app/AndroidManifest.xml \
    --min-sdk-version "$MIN_SDK" --target-sdk-version "$TARGET_SDK" \
    --version-code "$vcode" --version-name "$vname" \
    ${debug:+--debug-mode} -A "$OUT/assets" -0 mp3 -0 webp -0 woff2 -0 png \
    --java "$OUT/gen" "$OUT/res/res.zip"

  # ---- code
  javac -nowarn -Xlint:-options --release 17 -cp "$JAR" -d "$OUT/classes" \
    $(find app/src "$OUT/gen" -name '*.java')
  local mode=--release
  [[ -n "$debug" ]] && mode=--debug
  "$BT/d8" --min-api "$MIN_SDK" --lib "$JAR" "$mode" \
    --output "$OUT/dex" $(find "$OUT/classes" -name '*.class')
  cp "$OUT/base.apk" "$OUT/unsigned.apk"
  (cd "$OUT/dex" && zip -q -X "$OUT/unsigned.apk" classes.dex)

  # ---- align + sign
  keystore
  "$BT/zipalign" -P 16 -f 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"
  "$BT/apksigner" -J-enable-native-access=ALL-UNNAMED sign --ks "$KS" --ks-pass "file:$KSPASS" --ks-key-alias wom \
    --out "$OUT/wom.apk" "$OUT/aligned.apk"
  "$BT/apksigner" -J-enable-native-access=ALL-UNNAMED verify "$OUT/wom.apk"
  rm -f "$OUT/wom.apk.idsig"
  echo "build: $OUT/wom.apk  ($vname, code $vcode${debug:+, debuggable}, $(du -h "$OUT/wom.apk" | cut -f1))"
}

case "${1:-build}" in
build|release) build ;;
debug) build debug ;;
install)
  [[ -f "$OUT/wom.apk" ]] || build
  adb_ install -r "$OUT/wom.apk"
  adb_ shell am start -n "$PKG/.MainActivity" >/dev/null
  ;;
voices)
  tmp="$(mktemp -d)"
  trap 'rm -rf "$tmp"' EXIT
  adb_ pull "$EXT/voice-queue.txt" "$tmp/queue.txt" >/dev/null
  mkdir -p .cache/tts-phone
  before=$(ls .cache/tts-phone | wc -l)
  python3 tools/voices.py .cache/tts-phone "$tmp/queue.txt"
  # push only lines the phone doesn't have yet
  python3 - "$tmp/queue.txt" > "$tmp/names" <<'EOF'
import hashlib, sys
for l in open(sys.argv[1], encoding="utf-8"):
    l = l.rstrip("\n")
    if l: print(hashlib.sha256(f"en_GB-cori-high\n{l}".encode()).hexdigest() + ".mp3")
EOF
  adb_ shell mkdir -p "$EXT/www/media/tts"
  n=0
  while read -r f; do
    [[ -f ".cache/tts-phone/$f" ]] || continue
    adb_ push ".cache/tts-phone/$f" "$EXT/www/media/tts/$f" >/dev/null 2>&1 && n=$((n + 1))
  done < "$tmp/names"
  echo "voices: pushed $n line(s) (rendered $(( $(ls .cache/tts-phone | wc -l) - before )) new); they're used from the next spin"
  ;;
push)
  src="${2:?usage: ./build.sh push SRC [DEST under www/]}"
  dest="${3:-$(basename "$src")}"
  adb_ shell mkdir -p "$(dirname "$EXT/www/$dest")"
  adb_ push "$src" "$EXT/www/$dest"
  ;;
overrides) adb_ shell "cd $EXT && find . -type f | sort" ;;
*) sed -n '2,20p' "$0"; exit 1 ;;
esac
