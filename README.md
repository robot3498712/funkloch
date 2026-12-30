<img src="music/src/main/assets/server/app_icon.svg" width="128" alt="Funkloch icon">

# Funkloch

Funkloch is an Android music player and an unofficial fork of [Felicity by Hamza417](https://github.com/Hamza417/Felicity), modified in 2026.

Alongside local playback, the fork adds Subsonic/gonic browsing and streaming, internet radio, podcasts, and ListenBrainz-compatible scrobbling. Downloads can use smaller transcoded files or the originals.

The app has no time limit, activation keys, store purchases or promotional links. The Wi-Fi player serves its icons locally. Optional lyrics and artist lookups remain off by default.

Pictures of the app are in the [wiki](https://github.com/robot3498712/funkloch/wiki).

## Build

Use JDK 21, Android SDK 37 and the Android native build tools. Run `./gradlew :music:assembleFossDebug` (`gradlew.bat :music:assembleFossDebug` on Windows). The APK is under `music/build/outputs/apk/foss/debug/` and requires Android 10 or later.

## Contributing

Contributions are welcome. Open an issue or a pull request.

## Licence

[AGPL-3.0](LICENSE)

**Felicity Music Player** Copyright © 2026 - Hamza Rizwan
