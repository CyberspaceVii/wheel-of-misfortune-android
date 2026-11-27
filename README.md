# Wheel of Misfortune for Android

[Wheel of Misfortune](https://github.com/CyberspaceVii/wheel-of-misfortune) as a self-contained Android app. The game, its wheel API, the starter wheels, the music and the spoken results are all inside the APK. It works the same with or without a connection, and it doesn't ask for network access at all.

**18+ only.** The six starter wheels are explicit BDSM and kink content, as in the web version, and every launch starts with the age gate.

Topics: adult party game, couples game, kinky BDSM and S&M game, dare wheel, spin the wheel, truth or dare for adults, offline Android app, APK, WebView, Piper TTS.

## Download

**[wheel-of-misfortune.apk](https://github.com/CyberspaceVii/wheel-of-misfortune-android/releases/latest/download/wheel-of-misfortune.apk)** (latest release, about 35 MB). Every release is listed on the [releases page](https://github.com/CyberspaceVii/wheel-of-misfortune-android/releases), with the APK's SHA-256 in the notes.

1. Download the APK on the phone, open it, and allow your browser or file manager to install apps when Android asks.
2. Or install from a computer: `adb install -r wheel-of-misfortune.apk`.

Needs Android 11 or newer. It isn't in the Play Store.

To check that an APK really came from here, compare the signing certificate:

```sh
apksigner verify --print-certs wheel-of-misfortune.apk | grep SHA-256
```

It should print `17f968a1b6c79e6b9ef04dbf2919b3b4bc94cb6aca3ec85d72d67d22d31efd1c`. Updates are signed with the same key, so they install over the previous version and keep your wheels and scores.

## What you get

Everything the web version has (see its [How to play](https://github.com/CyberspaceVii/wheel-of-misfortune#how-to-play)): the weighted wheels and the Workshop, spoken results, music, the timer, the Record, scenes and High Scores, and vibration. On top of that, the app:

- works with no connection and no server, keeping wheels, pictures and scores on the phone
- runs full screen in portrait, keeps the screen on while the wheel is showing, and pauses the music when you leave the app
- closes the open dialog with the back gesture

## Permissions and privacy

- **No internet permission.** The app can't go online. Links in slot descriptions (Wikipedia) open in your browser.
- **Vibrate**, for the pin clicks and the heartbeat. Switch it off in the game's settings.
- No accounts, analytics or ads. Wheels, pictures, the Record and the High Scores stay in the app's own storage and are removed when you uninstall it or clear its storage.
- Android's own backup is turned off for the app, so its contents aren't copied to a cloud backup.

## How it works

```
WebView ── https://appassets.androidplatform.net/…   (a host reserved for in-app content; nothing leaves the phone)
   │
   ├── pages, js, css, fonts, music, pictures ──► Files.java: override folder → app storage → APK
   │
   └── android/shim.js (injected into index.html, upstream untouched)
         fetch('api/…')       ──► Api.java   (server/api.php ported; same routes, same checks, same JSON)
         speechSynthesis       ──► Android TextToSpeech (fallback for slots without a Piper line)
         navigator.wakeLock    ──► keep the screen on while the wheel is showing
         navigator.vibrate     ──► the vibrator (single pin clicks use the maker's tuned tick/click effects)
         app to background     ──► music, voice and sound effects pause, and pick up again on return
         back gesture          ──► closes the top dialog (the Workshop still asks about unsaved changes)
```

- **The game is upstream, untouched.** `upstream/` is a git submodule of the web repo. `public/` goes into the APK as is, and so does `server/starter-wheels.json`.
- **Wheels** are stored the same way as on the server: `files/wom/wheels/<id>.json`, plus `media/` for pictures and sounds. A wheel file can be copied between a server's `$WOM_DATA` and the phone.
- **Pictures** added in the Workshop are scaled to 1024 px and re-encoded to WebP, which strips EXIF/GPS, just as on the server.
- **Uploaded sounds** are kept as uploaded, because there's no ffmpeg on the phone. The game still stops them at 10 seconds, but they aren't levelled.
- **Spoken results** use the same Piper voice as the server (`en_GB-cori-high`). The starter wheels' lines are rendered at build time and bundled. Slots you add on the phone are read by Android's text-to-speech until you render their Piper line (see below).
- **Things only the public server needs** are left out: rate limits and the cross-site checks. The only caller is the app's own page.

## Build and install

Needs the Android SDK (build-tools + a platform, found under `$ANDROID_HOME` or `/opt/android-sdk`), a JDK, ImageMagick, ffmpeg and Piper (`piper-tts`) with the `en_GB-cori-high` voice (`$WOM_VOICE_MODEL`). There's no Gradle and no dependencies.

```sh
git submodule update --init
./build.sh            # build/wom.apk (release)
./build.sh debug      # debuggable; the WebView shows up in chrome://inspect
echo SERIAL > .local/device     # or export ANDROID_SERIAL
./build.sh install    # adb -s SERIAL install -r, then start it
```

The first build creates a signing key in `.local/`. Keep it: Android only installs an update if it's signed with the same key. Minimum Android version is 11 (API 30).

## Updating

There are three levels, from no rebuild at all to a full rebuild.

**The game itself** (new upstream commits):

```sh
git -C upstream pull     # or: git submodule update --remote
./build.sh && ./build.sh install
```

Wheels made on the phone survive an update. The starter wheels are installed only on first run, as on the server.

**Assets, without rebuilding.** Anything in the override folder is used in place of the APK's copy with the same path:

```
/sdcard/Android/data/org.cyberspace7.wom/files/www/        ← mirrors upstream/public/
/sdcard/Android/data/org.cyberspace7.wom/files/starter-wheels.json   (used on first run only)
```

That's plain `adb push`, with no root. Some examples:

```sh
./build.sh push new-track.mp3 music/new-track.mp3
./build.sh push soundtrack.json music/soundtrack.json   # list the new track
./build.sh push wall-10.webp img/wall-10.webp
./build.sh push wall.js js/wall.js                      # the wallpaper list lives here
./build.sh overrides                                    # what's there now
```

Changes show up the next time the game loads that file, at the latest on the next launch. Delete a file from the override folder to go back to the APK's version.

**Voices for new slots.** Each time a wheel is saved, the app writes the labels that have no Piper line to `files/voice-queue.txt`. Then:

```sh
./build.sh voices     # pull the list, render the missing lines with Piper, push them over
```

The lines go to `www/media/tts/` in the override folder and are used from the next spin.

## Resetting

- **Back to the starter wheels** (this deletes the phone's wheels and pictures): *Settings → Apps → Wheel of Misfortune → Storage → Clear storage*. On a debug build you can also run `adb shell run-as org.cyberspace7.wom rm -r files/wom`.
- **Undo the asset overrides:** remove `files/www/` from the override folder.

## Files

```
app/AndroidManifest.xml
app/src/org/cyberspace7/wom/
  MainActivity.java   the WebView, file picker, back gesture, immersive mode, pause/resume
  Files.java          where each requested path is read from (override → storage → APK); injects the shim
  Api.java            the wheel API (upstream server/api.php)
  Bridge.java         window.WomNative: API calls, text-to-speech, vibration, keep-screen-on
app/web/shim.js       the page side of the bridge (served as android/shim.js)
app/web/app.css       phone layout tweaks loaded after upstream's CSS (served as android/app.css)
app/res/              app name, theme, adaptive icon (the foreground is drawn from upstream's heart)
tools/voices.py       Piper lines, same recipe and file names as upstream's worker.py
build.sh              build | debug | install | voices | push | overrides
upstream/             the web game (git submodule)
```

## Credits

The same as the web version: the music, fonts and photos belong to their creators and keep their own licences.

- Music by PianoCafe_Kumi, from Pixabay.
- Fonts: Echoes Dominion and Modern Typewriter (personal, non-commercial use), Homemade Apple (Apache 2.0), Courier Prime (SIL OFL 1.1).
- Spoken results by [Piper](https://github.com/rhasspy/piper) with the `en_GB-cori-high` voice.
- Full credits and licence files are in [upstream](https://github.com/CyberspaceVii/wheel-of-misfortune#credits).

## License

The code is under the [WTFPL](http://www.wtfpl.net/), version 2, like upstream: do what you want with it. It comes without any warranty, to the extent permitted by applicable law. Play safe: every dare is a suggestion, and both players' consent comes first.

Changes are listed in [CHANGELOG.md](CHANGELOG.md). The music, fonts and photos keep their own licences (see upstream's Credits). Echoes Dominion and Modern Typewriter are for personal, non-commercial use only, so they'd need replacing before the app is sold or put in a store.
