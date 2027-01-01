# RidePlayer

VibinStudios | com.vibinstudios.rideplayer | Android 8+

## Build

Use JDK 17 and set ANDROID_HOME to an SDK with platform 35 and build tools 35.0.0. Run `gradlew.bat assembleDebug`. The single phone APK appears at `build/outputs/apk/debug/RidePlayer-<version>-debug.apk`. It plays video with sound on the phone, and (0.5+) on the Android Auto car screen while parked. The separate Android Automotive build was dropped in 0.4; the AAOS notes below are kept for reference.

## Video on the Android Auto screen (0.5)

Fermata-style, sideload only. The APK adds a second Android Auto app, **RidePlayer Video**, built on the Car App Library navigation surface (`CarVideo.kt`): the car's surface backs a VirtualDisplay, and a Presentation draws the video (aspect-fit, black bars) with a title caption. Action strip: Library, -10 s, play/pause, +10 s; map strip: previous/next.

Safety rule (kept on purpose): the picture shows only while parked. Speed comes from the car (CarInfo speed, Car API 3+) or, if the car doesn't report it, the phone's GPS. Above ~3.6 km/h the video track is switched off and a "Driving – audio only" card is drawn; audio continues. The picture returns after 3 s stopped. No speed source (Location denied, no GPS) = audio only.

Setup: install APK, allow Location when the phone app asks, Android Auto > tap Version 10x > Developer settings > Unknown sources. Then RidePlayer Video appears in the Android Auto launcher.

## Codec pack (0.6)

Bundled FFmpeg decoders (`org.jellyfin.media3:media3-ffmpeg-decoder`, all four ABIs, +~6 MB). The player tries the phone's hardware decoders first, moves to the next decoder if one fails, and falls back to FFmpeg for audio the phone can't decode: AC-3, E-AC-3, DTS, TrueHD and MP2, which are common in MKV files. Video uses the hardware decoders for H.264, HEVC/x265, VP9 and AV1 where the phone has them. Verified on VS_Phone_API35: an HEVC + AC-3 5.1 MKV and an H.264 + DTS MKV both play picture and sound.

The Android Auto **media** player (the "RidePlayer" icon) can only show audio controls, because that is all Android Auto draws for media apps. Its library now starts with a hint: for the picture, open **RidePlayer Video** from the Android Auto launcher.

## Phone and projected Android Auto

1. Install the phone APK with `adb -s SERIAL install -r PATH_TO_APK`. Copy two known playable files into Downloads. Use Add files, select both, tap a title, seek and test next. Relaunch to check persistence. Removing an entry leaves its file intact.
2. On a phone with Android Auto, enable Android Auto developer mode and Unknown sources for the sideloaded media test. Start head unit server in developer settings.
3. Run `adb -s SERIAL forward tcp:5277 tcp:5277` then launch desktop-head-unit.exe from SDK extras/google/auto. Open RidePlayer in the launcher, select a title and verify audio, pause and next. No video surface is exposed to Auto. The separate audio player loads a snapshot when a title is selected. Reselect after edits. Phone foreground playback pauses when the activity pauses.

## Player controls (0.2)

Everything works by touch and by a rotary controller (Commander knob). The rotary service on Android Automotive moves focus through standard Views, so the player screen uses Views, not Compose. The selected control gets a thick teal ring.

- **Playlist toggle** (list icon, top bar) hides or shows the playlist. The video takes the freed space. The choice is remembered.
- **Full screen** (corner icon, or tap the video) hides every bar and control and shows only the video. Exit with a tap, a knob press or Back. In full screen, nudge/D-pad up/right raises the volume, down/left lowers it, and a short "Volume N%" pill appears.
- **Volume**: slider plus âˆ’ and + buttons (5% steps, saved). Turning the knob moves between controls, as on other car screens, so the âˆ’/+ buttons are how knob users change volume. Nudge left/right also moves a focused slider. This is the app's own playback volume, on top of the car's system volume.
- Transport: previous, back 10 s, play/pause, forward 10 s, next, and a seek bar. Steering-wheel media keys (play/pause/next/previous) also work.

Emulator knob test (VS_Automotive_API35): `adb -s SERIAL shell cmd car_service inject-rotary -c true` (turn clockwise; `-c false` turns counter-clockwise) and `adb -s SERIAL shell cmd car_service inject-key 23` (press).

## Android Automotive OS

1. Start an Automotive AVD in Park and install the automotive APK. Use Add files with local documents if available. Phone files do not transfer automatically.
2. The VS_Automotive_API35 image has a Files picker. AAOS runs the driver as user 10, so `adb push` to /sdcard lands in user 0 and the app never sees it. Insert the file into user 10's MediaStore instead (Git Bash: `export MSYS_NO_PATHCONV=1`), then use Add files > Videos:

    adb -s SERIAL push sample.mp4 /data/local/tmp/sample.mp4
    adb -s SERIAL shell content insert --user 10 --uri content://media/external/video/media --bind _display_name:s:sample.mp4 --bind relative_path:s:Movies/ --bind mime_type:s:video/mp4
    adb -s SERIAL shell content query --user 10 --uri content://media/external/video/media --projection _id
    adb -s SERIAL shell "content write --user 10 --uri content://media/external/video/media/ID < /data/local/tmp/sample.mp4"

   Scan Movies only works on non-multi-user images or on real hardware, where files can be placed in the app Movies folder.

3. Play and expand the video. In emulator extended controls simulate driving with gear Drive, parking brake off and speed above zero. Verify the OS blocks the activity and sound and video stop. Return to Park and verify playback requires manual resumption. Test missing and unsupported files too.

## Scope

One saved playlist per installation. MP4, MKV, MPEG and MPG names accepted. Media3 and device decoders determine actual support. MPEG program streams and older codecs may fail. Use H.264/AAC MP4 for the first smoke test.

[Google category table](https://developer.android.com/training/cars) separates projected audio from parked AAOS video. [Video guidance](https://developer.android.com/training/cars/parked/video) calls for appCategory video. The activity follows [parked activity lifecycle guidance](https://developer.android.com/training/cars/parked/automotive-os) and has no distraction optimization exemption. Google describes streaming video as the core use case. Confirm eligibility for local-only video and the companion audio catalog before [distribution](https://developer.android.com/training/cars/distribute). This is a development build.
