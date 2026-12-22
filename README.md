# Budget Head Unit Launcher (Car Home)

A tiny (about 60 KB), ad-free home screen and USB music player for **budget Android car head units**: the 2 GB RAM, Android 10 screens that come pre-loaded with laggy launchers, bloatware and pop-up ads.

It replaces the slow stock home screen with two big cards:

- **Music:** album art fills the card, with ⏮ ⏯ ⏭ and a progress bar. **It resumes the song from where it stopped when you start the car.**
- **Speed:** GPS speed (usually more accurate than the car's speedometer), weather, clock and trip distance. **Tap it to open Google Maps.**

![layout](https://img.shields.io/badge/layout-Music%20%7C%20Speed-blue) ![size](https://img.shields.io/badge/APK-~60%20KB-brightgreen) ![ads](https://img.shields.io/badge/ads-none-brightgreen)

## Features
- **Auto-resume:** when the car starts, the same song continues from the same second. It waits for the USB drive to mount first, and works with "fast boot" units that sleep instead of shutting down.
- **Source switch:** a USB ▾ pill switches between **USB · Bluetooth · Radio FM · Android Auto**. The first time you pick Bluetooth, Radio or Android Auto, you choose the unit's app for it and it's remembered.
- **Steering-wheel buttons:** next, previous and play/pause work, as long as your unit passes those buttons to apps.
- **Updates over the air (from v1.1):** if the unit has internet (SIM or hotspot), Car Home checks GitHub once a day. When a new version is out, an **Update** pill appears on the speed card. Tap it, allow **Install unknown apps** the first time, then tap **Install**. It only accepts a genuine Car Home signed with the same key.
- **Songs list:** search, shuffle, and refresh when you plug in a new USB drive.
- **All apps** button, so you can still reach everything (radio, Bluetooth phone, your tracking app…).
- **Built for 2 GB RAM:** no animations, no ads, no analytics, no background tracking, and the unit is never kept awake (no battery drain while parked).
- **Works with your unit's own features:** the reverse camera, CAN-bus and other system apps are unaffected.

**Plays:** MP3, M4A, AAC, FLAC, WAV, OGG, OPUS, AMR. WMA is not supported by Android.

## Install
1. Download **CarHome-v1.0.0.apk** from the [Releases](../../releases) page.
2. Copy it to a USB pen drive and **eject the drive properly**. If you pull it out mid-copy, you get a "file format not supported" error.
3. In the car, open **File Manager**, go to the USB drive and tap the APK. If installing unknown apps is blocked, tap **Settings → Allow from this source**.
4. Open **Car Home** and **Allow** access to files (for songs) and location (for speed and weather).
5. Press **Home**, choose **Car Home** and then **Always**. If it doesn't ask, go to **Settings → Apps → Default apps → Home app**.

**To undo:** set the Home app back to the original in Settings, or uninstall Car Home.

## Tips for budget head units
- **Turn off animations:** Settings → About → tap **Build number** 7 times, then in **Developer options** set all three *animation scale* options to **Off**.
- **Pop-up and video ads:** go to Settings → Apps → Special app access → **Display over other apps** and switch off apps you don't recognise (often named things like "System health manager"). Keep Bluetooth, Phone, CanBus, the DVR/camera, your Android Auto app and your tracking app.
- **Steering middle button does nothing?** Many units keep it for themselves. In the unit's **Car settings → Steering wheel learning**, assign it to **Play/Pause**.

## Privacy
- **No accounts, ads, analytics or trackers.**
- **Location** is used on the device for speed and trip distance. For weather only, a rounded location (about 1 km) is sent to [Open-Meteo](https://open-meteo.com), which needs no account or key, about once every 30 minutes.
- **Updates:** once a day the app asks GitHub for the latest release version (a few KB). Nothing about you or your car is sent.
- **Files:** the app only reads audio files to build the song list.

## Status
**Tested on one 2 GB / Android 10 head unit**, and on an Android phone for the layout. Other units may behave differently, especially with steering buttons and fast boot. If something doesn't work on yours, please open an issue with your unit's Android version and a photo.

This project isn't affiliated with any head-unit maker, Google or Android Auto. Use it at your own risk, and **don't operate the screen while driving**.

## Build from source
It needs a JDK and the Android SDK (`platforms;android-29`, `build-tools;37.0.0`). Gradle isn't needed.
```bash
./build.sh
```
The script tells you how to create your own signing key the first time. Keep that key private: it's what lets updates install over an existing copy.

## License
[MIT](LICENSE)
