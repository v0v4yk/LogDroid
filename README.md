# LogDroid

English · [Русский](README.ru.md)

LogDroid is an offline Log4j viewer for Android. It opens UTF-8 logs and ZIP archives through the system file picker and Share menu. Logs and their index stay in the app's private cache. The import cache is cleared when a new app process starts.

On startup, LogDroid checks the public GitHub release API for a newer stable APK. The check works independently of log viewing and sends no log or file information.

The interface supports English and Russian. LogDroid follows the Android language setting and uses English for other languages. On Android 13 and later, you can choose a language specifically for LogDroid in system settings.

## Installation and build

Signed APKs are distributed through GitHub Releases. Open the APK on Android 8.0 or later and approve installation from the selected source.

Local builds require JDK 17 and Android SDK 35. Set the SDK path through `ANDROID_HOME` or `local.properties`.

- Windows — `gradlew.bat testDebugUnitTest lintDebug assembleDebug`
- Linux and macOS — `bash gradlew testDebugUnitTest lintDebug assembleDebug`
- Debug APK — `app/build/outputs/apk/debug/LogDroid-<version>-debug.apk`

## Log formats

Log4j XML events are supported in loose `.log4j` files and inside ZIP archives. Each event includes its decoded message and any stack trace. The plain-text layouts expect a timestamp with milliseconds, a level, and the full logger name before the ` - ` separator. The level may appear before the timestamp. A thread name in square brackets may appear between the timestamp and the level or logger name. Structured plain-text logs attach continuation lines to the preceding event. Other formats are displayed line by line.

Each log is limited to 3 GiB after extraction and 12 million events. Dense logs can reach the event limit first. The ZIP cache and index require additional storage. During imports, the app checks that 128 MiB of free space is available.

## Releases

Configure `ANDROID_KEYSTORE_B64`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, and `ANDROID_KEY_PASSWORD` in the GitHub Actions `release` environment. Keep a separate backup of the signing key. Push a tag such as `v0.1.3`. Gradle derives the APK filename, `versionName`, and `versionCode` from the tag. To build for a specific tag locally, pass `-PreleaseTag=v0.1.3` to Gradle. Keep the same `applicationId` and signing key for updates.

## Contributing

Write commit messages in English.

## License

Apache-2.0. See [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) for dependency notices.
