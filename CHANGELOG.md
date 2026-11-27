# Changelog

The app's version follows the game it carries ([upstream](https://github.com/CyberspaceVii/wheel-of-misfortune/blob/main/CHANGELOG.md)).

## 1.1.0 — 2026-11-26

First release of the Android app, carrying Wheel of Misfortune 1.1.0.

- The whole game runs from inside the APK, with no server and no internet permission. The wheel API (upstream's `server/api.php`) is ported to run on the phone, with the same routes, checks and storage layout.
- Spoken results in the same Piper voice as the web version. The starter wheels' lines are bundled, and slots added on the phone use Android's text-to-speech until their Piper line is rendered (`./build.sh voices`).
- Vibration through Android's vibrator. Single pin clicks use the phone maker's tuned tick and click effects.
- Portrait on phones; tablets and foldables can rotate. Full screen, keeps the screen on while the wheel is showing, and pauses music and sound when the app goes to the background.
- The back gesture closes the open dialog.
- Workshop pictures are scaled and re-encoded on the phone (EXIF and GPS removed). Uploaded sounds are kept as uploaded.
- Assets can be swapped without rebuilding, with `adb push` into the app's override folder (music, wallpapers, voice lines).
- A little more room between the clock and the header on phones.
