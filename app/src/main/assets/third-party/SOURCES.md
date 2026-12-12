# Native media libraries

MihuraCast uses the unmodified [FFmpegKit Min Android 8.1.9](https://github.com/ffmpegkit-maintained/ffmpeg/releases/tag/v8.1.9-lts-android) package. The ARM64 and x86-64 libraries come from the same Android archive.

- [FFmpegKit build scripts and source tree](https://github.com/ffmpegkit-maintained/ffmpeg/tree/469e560b89a9ba4cab357d2c306c676b0c611745/android-8.1-lts)
- [Upstream corresponding source](https://github.com/ffmpegkit-maintained/ffmpeg/tree/corresponding-source/469e560)
- [FFmpegKit notices](FFmpegKit-NOTICES.txt)
- [GNU LGPL version 3](https://github.com/ffmpegkit-maintained/ffmpeg/blob/469e560b89a9ba4cab357d2c306c676b0c611745/LICENSE) and [GNU GPL version 3](GPL-3.0.txt)

The APK includes the LGPL and CPU Features license texts as Android raw resources. To build with a modified library, replace the FFmpegKit dependency in `app/build.gradle.kts` with your local Android library and run `./gradlew :app:assembleDebug`. Install the resulting debug APK under its separate application ID.
