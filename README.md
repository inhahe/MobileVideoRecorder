# Video Recorder (Android)

A video recorder that takes its sound straight from the input **you** choose (a USB microphone,
say), at the **sample rate** you choose, with a mic gain, clip warnings and a live meter. It exists
because the phone's own camera apps take the sound through Android's video-recording path, which
some USB microphones give nothing to: their videos came out silent, while an app reading the mic
directly recorded it fine.

<p>
  <img src="docs/screenshots/camera.jpg" width="300" alt="The camera screen: the preview, and below it the input, the sound's format, the mic gain, the level meter, the next file's name and Record">
  <img src="docs/screenshots/settings.png" width="300" alt="Settings: the picture (camera, size, frame rate, bitrate, stabilization, mirroring) and the sound (input, sample rate, channels, bitrate, processing)">
</p>

*The camera screen and Settings, in Android's emulator, whose camera films a virtual room.*

## Features

- **Sound straight from the chosen input:** one `AudioRecord` reads it directly. Tap the
  **Input ▾** line at the top of the camera screen's panel (or Settings › *Microphone input*) to
  choose from every attached capture device (phone mic, wired or Bluetooth headset, USB
  microphones and interfaces). The choice is remembered across reconnects; *"Recording from: …"*
  shows while recording so you can see the USB mic is really in use, and the line turns red when
  the chosen input is missing.
- **No silent fallback to the phone's mic:** if the chosen input isn't connected when you press
  Record, the app asks you to plug it in or pick another. If it's unplugged during a video, the
  recording stops there and is saved, rather than carrying on with the phone's own microphone.
- **Sample rate:** tap the **Sound** line to choose. The rates offered are the ones this phone's
  AAC encoder really records (probed, since some claim rates they quietly don't do), and an input's
  own rates are marked. A warning shows when the input records at another rate than the one chosen.
- **Mic gain and clip lights:** −20 … +24 dB, adjustable while recording. Two **CLIP** lights:
  beside **Input** when the sound arrives already clipped (too loud for the mic, at any gain),
  beside **Mic gain** when the gain pushes it past full scale. After a video, the message says if
  and where it clipped.
- **Live meter** of the sound while recording, and before it: with the camera screen up, the app
  listens to the input as the take would, so the gain can be set and the clip lights watched
  before pressing Record, and *"Listening to: …"* shows the USB mic is the one heard (Settings:
  *Level meter before recording*, on by default).
- **Microphone processing** (Settings): Android's voice processing, or raw capture for a mic that's
  already clean.
- **Also save the sound as WAV** (Settings): a lossless copy of the sound beside the video, starting
  and ending with the video, so it can replace the video's sound in an editor frame for frame. Without
  "All files access" Android keeps sound files out of Movies, so the WAV then goes to
  Recordings/VideoRecordings instead, and the message after the video says so. Past 4 GB (six
  hours at 48 kHz stereo) the WAV is written as RF64, the long-file form of WAV that ffmpeg,
  Audacity and most editors read; on an SD card that can't hold a file that big (FAT32), it goes on in
  `_part2.wav` instead. Should writing the WAV fail, the video goes on; should the card fall
  more than 15 seconds behind with it, the WAV gets silence there rather than hold up the video,
  stays in step with it, and the message after the video says how much.
- **Picture:** back or front camera (**Flip**), 4K, 1080p or 720p, at the frame rates the camera
  can hold exactly (24, 25, 30, 60), with the bitrate of your choice (default: about what the
  phone's own camera uses). The **lock** (Lock AE/AF; it turns yellow) holds exposure, white
  balance and focus where they are, so the picture doesn't brighten, darken or refocus as you move;
  optional video stabilization. The front camera's preview shows the picture as the video records
  it, not mirrored; Settings › *Mirror front camera preview* shows it as a mirror would, as phones'
  camera apps do (Android 13 and later; before that it is always mirrored). The video itself is
  never mirrored.
- **Portrait or landscape:** the buttons turn to stay upright however you hold the phone (the
  screen itself stays portrait, as in the phone's own camera), and the video comes out the way
  they stand when you press Record. Held flat, to film something on a table, the phone keeps the
  way it was last held. A long press on a button says what it does.
- **Framing:** tap the preview to hide the controls and see the whole picture; tap again to bring
  them back.
- **File names:** **Next:** shows the name the next video gets (kept up to the second when the name
  holds the time), and **Recording:** the one being written; tap it to change it, or pick from the
  last 12 used. With **Reuse the last file name** on (the default), takes of one thing get the same
  name with `_2`, `_3`, …; nothing is ever overwritten.
- **Any folder:** choose where videos go with the built-in folder navigator (needs "All files
  access"); they also show up in the gallery.
- **Pause:** while recording, **Pause** holds the take and **Resume** goes on with it; the file
  plays straight through, the paused stretch left out of the picture and the sound alike, in step,
  and the timer counts only what is recorded.
- **After each video:** its name and length, a **Play** button, and what went wrong if anything did,
  in a message above the controls; tap it or swipe it away to close it (the next video closes it too).
- **Next to nothing lost to a crash or a dead battery:** the video is written in one-second
  fragments as it records, so a take cut off any way at all still plays: the picture to a second
  or two before the end, the sound to a couple of seconds less (it is held back a moment, to put
  silence exactly where an input lost some), and the WAV likewise. A phone that loses power at
  once may also lose the last few seconds Android hadn't yet written to the storage. A take ended
  normally becomes an ordinary MP4 that any editor reads; should the app itself crash, it
  finishes the file that way first. A take cut off any other way plays as it is, but not every
  player can skip around in it, nor every editor open it: the next time you start the app, it
  offers to finish it into an ordinary MP4, its WAV likewise, keeping everything of it that
  reached the storage.
- **Long takes:** one file, however long. On an SD card that can't hold a file of 4 GB (FAT32: the
  app reads which the card is as the take starts, or else tries as the take nears 4 GB, and
  remembers each card's answer; exFAT cards, most over 32 GB, keep it one file), a
  longer take goes on in `<name>_part2.mp4`, `_part3`, ..., each starting on a keyframe, so nothing
  is lost and the parts join cleanly in an editor. Settings › *SD card* says what the app knows of
  the save folder's card and how, and can forget what a take found.
- **Storage running out:** the recording is stopped and saved while there is still room to finish
  the file (one cut off by a full disk plays, but would need finishing afterwards), and Record
  says so up front when there is too little space to start.

## In sync

The picture and the sound are put together by time, not by when each started: both are timed on
the phone's system clock (the camera's own frame timestamps, and `AudioRecord`'s capture
timestamps), and the sound is cut or padded to start exactly at the video's first frame. They
stay together through the whole take: sound the input drops on the way (switching inputs, say)
is replaced by the same length of silence, and a USB microphone whose clock runs a little fast or
slow doesn't drift away from the picture over a long take. The MP4's sound is also freed of the
AAC encoder's own start-up delay (some 40 ms), which the app measures on the phone the first time
it is used. A phone that gives no capture
timestamps for the sound gets an estimate instead, good to some tens of milliseconds, and the
message after the video says so.

## Requirements

- Android 8.0 (API 26) or newer, with a camera and H.264 video encoding (every phone has both).
- Built with AGP 8.7.2 / Gradle 8.13 / Kotlin 1.9.25, `compileSdk`/`targetSdk` 35.

## Building and installing

Needs JDK 17 or later and the Android SDK, which `local.properties` points at (`sdk.dir=`, with
forward slashes).

```
gradlew assembleDebug                                      (./gradlew on Linux and macOS)
adb install -r app/build/outputs/apk/debug/app-debug.apk   (USB debugging on)
gradlew testDebugUnitTest                                  (the tests, on the JVM)
```

Or copy the APK to the phone and open it there. `local.properties` may also name a keystore to
sign with (`debugKeystore=`); without one, the build signs with your own debug key, and its APK
can't update a copy installed from a release, which is signed with another.

## Limits

- Recording stops (and saves) when the app leaves the screen, since Android takes the camera from
  an app that isn't in front. Keep the screen on and the app open while recording; the app keeps
  the screen from sleeping meanwhile.
- See `known-issues.md`.

## License

MIT - see [LICENSE](LICENSE).
