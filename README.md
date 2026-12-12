<img src="assets/icon.svg" width="56" height="56" alt="">

# MihuraCast

<img src="assets/home.png" width="225" align="right" alt="MihuraCast with a rainbow banner, a video picker and two ways to connect">

MihuraCast plays videos stored on an Android phone on a TV. The interface follows the phone’s English or Spanish language setting. It works with 64-bit Android 8.0 or newer on ARM64 and x86-64.

## MihuraCast Alpha 1

[Download the signed APK](https://github.com/XMihura/MihuraCast/releases/download/v1.0.0-alpha.1/MihuraCast-1.0.0-alpha.1.apk) · [Release notes](https://github.com/XMihura/MihuraCast/releases/tag/v1.0.0-alpha.1) · [SHA-256](https://github.com/XMihura/MihuraCast/releases/download/v1.0.0-alpha.1/MihuraCast-1.0.0-alpha.1.apk.sha256)

Install **MihuraCast Alpha** on the phone. It has its own icon and storage and can coexist with Beta and Debug. The APK includes ARM64 and x86-64 libraries for Android 8 or later. The signed APK is available without a GitHub account.

**En español** · [Descarga la Alpha](https://github.com/XMihura/MihuraCast/releases/download/v1.0.0-alpha.1/MihuraCast-1.0.0-alpha.1.apk) e instálala en el móvil sin quitar ninguna otra versión. Necesitas Android 8 o posterior de 64 bits. Puedes descargar el APK sin iniciar sesión en GitHub. Conecta ambos dispositivos a la misma red de confianza y elige un vídeo.

- **Conectar** abre Google Cast. Elige una pantalla y pulsa **Ver en**.
- **Usar navegador o reproductor** crea un enlace temporal. En la tele, abre el enlace de **Navegador** o usa el de **Reproductor** en una app que acepte una dirección de red, como VLC.
- **Cambiar** permite elegir **Estándar**, **Reproducción fluida** o **Modo de compatibilidad**. Para un MP4 4K compatible a resolución original, usa Estándar y giro de 0°. Prueba Compatibilidad si falla la imagen o el sonido.

## Which devices can play a video?

| Device | How to connect | Playback controls |
| --- | --- | --- |
| Chromecast or a TV with Google Cast enabled | Tap **Connect** and select the screen | Phone, with receiver support for subtitles and speed |
| Smart TV, computer or tablet with an HTML5 browser | Choose **Use browser or player → Browser** and type the address | Browser controls. On supported remotes use OK, Play, Pause, or left and right to skip ten seconds |
| TV box or computer with a network player such as VLC | Choose **Use browser or player → Video player** and open the network stream | The player manages its own controls. The direct link does not attach the app’s WebVTT track or speed selection |

The same local link can serve independent viewers. Each viewer uses additional Wi-Fi bandwidth. Google Cast controls one receiver at a time. There is no synchronized multi-room playback, native AirPlay, DLNA or Miracast discovery. TV browser and network player links work without Google Play services. Devices must be able to reach the phone over local IPv4.

**Testing status** · Previous builds played videos on a Philips Android TV from a Samsung phone. Alpha 1 adds compatibility and recovery changes tested on a PC. Extended screen-off playback, individual TV models and remote controls still need physical verification. See the [device test checklist](#manual-checks) and [report your results](https://github.com/XMihura/MihuraCast/issues/new?template=compatibility.md).

## Watch on a TV with Google Cast

1. Install the APK on the **phone**. Connect the phone and TV to the same trusted Wi-Fi network.
2. Tap **Connect** and select the TV. MihuraCast uses the [Google Cast default receiver](https://developers.google.com/cast/docs/web_receiver). No separate TV app or developer account is needed.
3. Tap **Choose video** or share a video from another app to MihuraCast. Choose any subtitles, rotation or playback speed, then tap **Play on** followed by the TV name.
4. Use the phone to pause, seek or skip ten seconds. **Stop** ends the stream. The Cast button manages the connection.

If the TV does not appear, check Google Play services on the phone and Google Cast on the TV. Avoid guest networks that isolate devices. If the TV is listed but won’t connect, check that it’s awake and reconnect the phone to Wi-Fi.

You can lock the phone while casting. If playback stops shortly after the screen turns off, check whether the phone joins a different saved Wi-Fi network that cannot reach the TV. On Samsung phones check **Settings → Connections → Wi-Fi → ⋮ → Intelligent Wi-Fi → Switch to better Wi-Fi networks**. Changing this setting affects all apps. Both networks need local access to the TV for automatic switching to work reliably.

During Cast playback the phone periodically asks the TV for its actual status. After two missed replies, a lost Cast route or a network change, the sender allows up to 90 seconds to reconnect. If the Cast session fails, the app looks for the same receiver advertising the same title, even if the phone kept its IP address. It verifies the private video URL with the receiver before resuming. Healthy playback keeps the same URL. If the address changed, the phone reloads the stream at the last confirmed position and preserves pause, speed and subtitle settings.

If the TV keeps reporting a stalled video, the app tries one reload after 45 seconds without progress. It leaves paused videos and other senders’ streams alone. **Stop** cancels recovery. If reconnection fails, reconnect the TV and tap **Resume at** or **Play from the start**. The resume point stays in memory while the video is selected. Browser links expire when the local address changes.

While streaming, a foreground service keeps the CPU awake with a renewable, time-limited lock. A pause releases it after one minute. On Android 8–13, the service also requests a Wi-Fi performance lock during screen-off Cast playback on Wi-Fi. [Android 14 and newer](https://developer.android.com/reference/android/net/wifi/WifiManager#WIFI_MODE_FULL_HIGH_PERF) limit this lock to screen-on use, so MihuraCast skips it on those versions. The app never switches saved networks or changes battery settings.

## Subtitles, rotation and speed

- **Subtitles** lists the text tracks in the video, including SRT and ASS in MKV and timed text in MP4. Choose a track before playing or open an external SRT, VTT, ASS or SSA file up to 4 MB. MihuraCast converts only the selected track to WebVTT on the phone. Some formatting is lost. Image subtitles such as PGS need a separate text file. During Cast playback, tap **CC** to hide or show the selected track. Stop playback to choose a different one.
- **Rotate** turns the image clockwise by 90°, 180° or 270°. Choose the angle before playback. The phone creates a temporary H.264 version at up to 720p and keeps the original intact. This uses additional battery and can take time.
- **Speed** offers seven settings from 0.5× to 2×. You can also change it during playback using the phone for Cast or the speed menu in the TV browser. Support depends on the receiver. Select 1× if playback is uneven.

**En español** · Antes de reproducir, pulsa **Subtítulos** para elegir una pista o abrir un archivo. **Girar** aplica el giro en la tele y conserva el original. Durante la emisión puedes mostrar u ocultar los subtítulos con **CC** y ajustar la **Velocidad**.

## Other TVs

Choose **Use browser or player** and open the displayed address on another device. Use the **Video player** tab if the TV browser cannot load the page. If the picture or audio fails, stop sharing and try **Compatibility mode**. A link becomes invalid when you stop or switch to a different local address. You get a new link each time you share.

The link uses unencrypted HTTP on the local network. Anyone who has the complete address and can reach the phone can watch that video. Stop sharing to revoke the link. Browser links also expire after 15 minutes without transfers. A device may still play bytes already buffered.

<br clear="right">

## Playback decisions

MihuraCast checks the actual video and audio tracks before playback. An extension alone does not guarantee [receiver compatibility](https://developers.google.com/cast/docs/media). The phone must stay connected throughout playback.

The video screen shows the original file’s average bitrate when the size and duration are known. It includes audio and container overhead. When Android reports a Wi-Fi frequency, the screen also shows the phone’s current band. Android chooses the network. If the TV appears but won’t connect on one band, try the other saved home network before changing video quality.

| Source | What the phone does |
| --- | --- |
| High-bitrate 50–60 fps AVC or HEVC MP4 with mono or stereo AAC, or no audio | Normally selects **Smooth playback**. Prepares a local H.264 SDR copy at up to 720p, preserving source frame timing and orientation. Choose 0° rotation and **Standard** to play the original. |
| Compatible MP4 or WebM | Serves the original bytes directly with independent readers for seeks. |
| MKV, MOV or AVI with compatible tracks | Copies the tracks into a temporary MP4, preserving video quality. |
| Compatible video with multichannel audio, DTS, AC-3 or other unsupported audio | Copies the video and encodes the first audio track to AAC stereo. |
| Older video codecs such as MPEG-4 Part 2 in AVI | Uses Android MediaCodec to encode H.264 at up to 720p and 30 fps. |
| Compatibility mode | Prepares a complete MP4 up to 720p and 30 fps with H.264 video and AAC stereo when audio is present, even for clips that also offer Smooth playback. |

Tap **Change** under the playback controls to select a mode. **Standard** preserves compatible tracks. For supported high-frame-rate clips **Smooth playback** starts selected at 24 Mbps and above. The app also suggests a mode based on the [documented video limits](https://developers.google.com/cast/docs/media#video_codecs) of receivers reporting Chromecast, Nest Hub or Nest Hub Max. Model hints are approximate and you can override them. Unknown devices keep the regular file-based preference. In Smooth playback the phone targets 8 Mbps of video, and actual output depends on the encoder and the scene. Android Media3 handles conversion and HDR tone mapping. Preparation uses battery and temporary space before playback starts. Choosing Standard avoids that work on compatible originals. The app cannot add missing source frames or set the TV panel’s refresh rate.

In Standard mode on Cast, video conversion of clips with known duration normally produces a seekable HLS playlist. MihuraCast generates six-second segments on demand, prepares one ahead and retains up to three. For small rotated clips up to one minute, the app can prepare a temporary MP4 to reduce startup time. It falls back to segments if the storage check fails. Compatibility mode, repackaging, audio-only conversion, browser conversion and videos with unknown duration that require conversion need space for a complete temporary MP4 before playback. Large movies can take time to prepare. Temporary files are removed at the end of a session and leftover sessions are cleaned up on the next launch.

The sender uses the first non-cover video track and first audio track for conversions. Protected files, non-seekable cloud streams and audio track selection are outside this version. HEVC and newer WebM codecs depend on the receiver. The H.264 fallback depends on a working Android encoder.

## Build and test

Use JDK 17, Android SDK platform 35 and Build Tools 35.0.0. Set `ANDROID_HOME` or open the project in Android Studio. On NixOS, after accepting the Android SDK license, enter the included shell with `NIXPKGS_ACCEPT_ANDROID_SDK_LICENSE=1 nix-shell`.

```sh
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assemblePreview
./gradlew :app:connectedDebugAndroidTest
```

For additional host checks, run `./gradlew -PplatformTests :app:testDebugUnitTest`. Robolectric downloads the Android runtimes for API levels 26, 30, 33 and 35 on first use. These tests cover the CPU lock, journal and HTML player without a phone or Google account. Run `node --test tests/tv-player.test.cjs` with Node.js 20 or later to exercise the TV remote handlers.

The second command in the block needs a connected Android device or emulator. The instrumentation tests insert and delete their own synthetic clips using MediaStore on Android 10 or later. The tests decode the resulting video and audio and exercise MP4, WebM, MKV with AAC and AC-3, and AVI with and without audio.

The optimized preview APK is at `app/build/outputs/apk/preview/app-preview.apk`. It uses the local Android debug key for installation. The release target builds an unsigned APK for separate production signing. Run `./gradlew :app:assembleAlpha` to build the unsigned alpha (`dev.luma.cast.alpha`). Keep signing keys outside the repository. To update an installed edition, sign the new APK with the same key and increment `versionCode`.

## Debug over USB on Windows

**MihuraCast Debug** uses `dev.luma.cast.debug` and has its own settings and file permissions. It can coexist with the downloaded preview (`dev.luma.cast`) even if the PC has a different signing key.

1. Enable **USB debugging** in the phone’s Developer options, connect a USB data cable, unlock the phone and authorize your PC. If Windows cannot see the phone, check the [Android USB setup guide](https://developer.android.com/studio/run/device).
2. Open the project in Android Studio, select the **debug** build variant and your physical phone, then click **Debug**. To debug an already running instance, use [Attach Debugger to Android Process](https://developer.android.com/studio/debug) and select `dev.luma.cast.debug`.
3. Keep the phone and TV on the same Wi-Fi. USB carries the debugging connection. With a split VPN such as Tailscale, Cast works when Android routes the selected TV directly over the local Wi-Fi or Ethernet subnet. The app never overrides VPN routing. Browser and direct-link sharing require a non-VPN connection.

For a PowerShell session, run these commands from the repository root with JDK 17 on the path and `ANDROID_HOME` pointing to your Android SDK. Use the serial of the authorized USB phone listed as `device`.

```powershell
$adb = Join-Path $env:ANDROID_HOME 'platform-tools\adb.exe'
& $adb devices -l
$serial = Read-Host 'USB phone serial'
.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest
if ($LASTEXITCODE -ne 0) { throw 'Build or tests failed' }
& $adb -s $serial install -r .\app\build\outputs\apk\debug\app-debug.apk
if ($LASTEXITCODE -ne 0) { throw 'Install failed' }
& $adb -s $serial shell am start -W -n dev.luma.cast.debug/dev.luma.cast.MainActivity
$appPid = & $adb -s $serial shell pidof -s dev.luma.cast.debug
if ($appPid) { & $adb -s $serial logcat "--pid=$appPid" }
```

Press Ctrl+C to end log capture. If the app restarts, look up its new process ID before resuming capture.

## Checks on a real TV

- The opt-in `CastPlaybackTest` uses the real Cast receiver and changes what is playing on it. Use an idle TV with a unique name and a synthetic MP4, MKV or AVI at least 45 seconds long. The default run pauses for one second, resumes, seeks near the end and returns to 12 seconds. Add `-e continuous true` to play the first 40 seconds without any control commands. Logcat tag `CastPlaybackTest` reports sender state, position, process CPU time and bytes sent. Check picture and sound at the TV too.
- To test subtitles, rotation and speed, use a landscape clip with an embedded Spanish text track. Add `-e verifyOptions true -e rotation 90` to the instrument command below. The test checks the receiver’s dimensions, subtitle selection, speed changes and progress after seeking. Repeat with `-e rotation 0` for the original orientation. Add `-e continuous true` to watch the picture and subtitles for about 40 seconds at normal speed.
- For a screen-off test use a clip at least 90 seconds long and add `-e screenOff true`. For a six-minute test, add `-e screenOffSeconds 360` and use a clip at least 405 seconds long. Lock the phone within 25 seconds of `ready-to-lock` in Logcat. Leave the screen off until the test finishes. The test checks receiver progress with fresh Cast status requests and confirms a backward seek to 12 seconds. The default interval is 45 seconds.
- Filter Logcat with `adb logcat -v threadtime -s MihuraCast:I CastPlaybackTest:I` to correlate screen events, Cast status codes, the last receiver timestamp, time since the last HTTP transfer, reconnect attempts and the final outcome. These diagnostics omit filenames, private links and Wi-Fi names. Debug builds keep the last 24 Cast events in private storage. To read them after an interruption, run `adb shell run-as dev.luma.cast.debug cat no_backup/cast-events.log`. Alpha builds do not save this journal.
- To test a temporary Wi-Fi interruption use `-e reconnect true`. At `ready-to-reconnect`, briefly turn Wi-Fi off for at least five seconds and reconnect to the same network. The test checks the receiver identity, title, position and seek result. It also checks that the stream URL stays the same unless the phone changes address. Use USB debugging because the phone will briefly lose Wi-Fi.
- To verify the encoder without contacting a receiver, stage a synthetic high-bitrate 50 or 60 fps MP4 with AAC audio. Run `CastPlaybackTest` with `-e verifySmooth true -e castSample sample.mp4` and omit `castReceiver`. This compares all video timestamps, frame count, display rotation, audio and video duration, dimensions, and file size.
- To stress direct Cast playback, use `-e bitrateTest true` with an MP4 that can play directly and lasts at least 20 seconds. This mode bypasses **Smooth playback**. Capture `adb logcat -s CastBitrate:I` on a second terminal. The log includes average file bitrate, startup time, receiver resolution, clock drift, rebuffering, app traffic and CPU time. The test fails on a rebuffer after playback starts, a second of accumulated lag or an incomplete run. Check motion and audio at the TV because the receiver clock cannot measure displayed frames or audio sync.
- To compare Wi-Fi bands, repeat the same clips on each network, check the phone’s frequency before and after each run and allow room for bitrate peaks. Measure longer clips near the limit. Keep enough free space for both the staged file and the temporary MediaStore copy. When replaying the same clip manually, choose **Standard** to send the original video.
- On Android 10 or newer, after installing the debug APK as above, run the following from PowerShell. Replace the example TV name and use a test clip named `sync.mp4`. The test creates and removes its own pending MediaStore entry. The file staged in the debug app’s cache can be reused for another run.

```powershell
.\gradlew.bat :app:assembleDebugAndroidTest
if ($LASTEXITCODE -ne 0) { throw 'Test build failed' }
& $adb -s $serial install -r -t .\app\build\outputs\apk\androidTest\debug\app-debug-androidTest.apk
if ($LASTEXITCODE -ne 0) { throw 'Test install failed' }
$cache = '/sdcard/Android/data/dev.luma.cast.debug/cache/cast-check'
& $adb -s $serial shell run-as dev.luma.cast.debug mkdir -p $cache
& $adb -s $serial push .\sync.mp4 "$cache/"
if ($LASTEXITCODE -ne 0) { throw 'Test clip transfer failed' }
& $adb -s $serial shell am instrument -w -e class dev.luma.cast.CastPlaybackTest `
    -e castReceiver "'Living room TV'" -e castSample sync.mp4 `
    dev.luma.cast.debug.test/androidx.test.runner.AndroidJUnitRunner
```

### Manual checks

- Start with H.264/AAC MP4. Seek near the end, pause, lock the phone and resume.
- Check a full-length MKV for audio sync and preparation time. Try an AVI and seek beyond the first few segments.
- Stop from the phone notification and verify the TV can no longer fetch the video. Reconnect after a Wi-Fi interruption.
- Try a browser with autoplay blocked, then a network player. Check that changing the position in one player leaves the other player alone. Stop sharing and verify that new requests fail.
- Compare Standard and Compatibility mode on the same file. Include Smooth playback for eligible clips.
- Record the TV model, phone model, codec, resolution and time to the first frame for each test. Include the Android version, connection method and the last action before any interruption. Leave out personal filenames, Wi-Fi names and private stream URLs.

## Implementation

The Kotlin and Compose app lives in `app/src/main/java/dev/luma/cast`. The `media` package selects playback paths, `network` serves the active resource, `playback` coordinates Cast and the foreground service, and `ui` renders playback state. MihuraCast uses the Android document picker and remembers up to eight persisted file grants. **Clear** removes the recent list and releases those grants without deleting the originals.

The Android sender uses [Google Cast](https://developers.google.com/cast/docs/android_sender/integrate). Media processing uses the [maintained FFmpegKit minimal package](https://github.com/ffmpegkit-maintained/ffmpeg) version 8.1.9. See the [native library notices, licenses and source links](app/src/main/assets/third-party/SOURCES.md).
