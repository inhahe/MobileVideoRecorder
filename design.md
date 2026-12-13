# Video Recorder — design notes

## Why it exists

Recording video with a USB microphone gave silent videos in Samsung's camera app (Pro Video mode,
with the mic shown as the input) and in Open Camera, while the voice recorder beside this project
recorded the same mic fine. A test video had a sound track of digital silence that ended 0.7 s in:
the camera apps' recording path (`MediaRecorder` and the like, asking 48 kHz stereo) got nothing
usable from the mic, where the voice recorder's `AudioRecord` at its own settings did. So this app
takes the picture through Camera2 and a hardware H.264 encoder, and the sound through the voice
recorder's own capture code, and puts the two into one MP4 itself.

## Architecture

| File | Role |
|---|---|
| `MainActivity.kt` | The camera screen: preview, the sound's controls (input, sample rate, gain, clip lights, meter), the next name (the lines that open a choice marked ▾ while they do: Sound and the name not while recording), Record/Stop and Pause (round icons; they and the top bar's lock, flip and settings icons turn to stay upright however the phone is held, `turnButtons` by `AvTiming.buttonTurn`, the screen itself staying portrait), and setting up (`advanceSetup`: the welcome, camera and microphone, All files access, the folder; each step's dialog or result comes back to it, so a step left is taken up again when the screen next comes into view, and permissions are asked for once each time). Owns the `CameraController` and the `VideoRecording` in progress. Each time it comes up, until answered, looks for takes the app died during or whose stop failed (`checkUnfinished`, see *Lifecycle*). |
| `SettingsActivity.kt` | The defaults, as rows built in code; offers only what this phone's camera and encoders can do (`CameraCatalog`, `SampleRateSupport`). Its *Microphone input* row offers the inputs as the camera screen's Input row does (`InputPicker`). Its *SD card* row says what the app knows of the save folder's card and how (`CardLabels`, shared with the voice recorder: its mount, a take's finding, or not yet known), and offers to forget a take's finding: not a refusal its mount says otherwise of, since forgotten, the next take would believe the mount, not try the card, and stop at 4 GB. |
| `Settings.kt` | SharedPreferences: picture (lens, size, fps, bitrate, stabilization, the front camera's preview mirrored or not), sound (rate, channels, AAC bitrate, gain, input, processing, WAV, the level meter before recording), files (folder, name pattern, next name, recent names), the files of takes under way (`unfinishedFiles`: each noted as it is made, forgotten when its take ends), and what takes found of each card (`cardBigFiles`, by its serial and size). `audioSpec()` snaps the rate to what the AAC encoder really does. |
| `CameraCatalog.kt` | Each camera's characteristics: sizes the camera streams *and* the H.264 encoder takes, fixed fps ranges and the stream's top rate per size, preview sizes, stabilization, continuous video focus. `PictureFormat.resolve` snaps the settings to it. |
| `CameraController.kt` | Camera2 on its own thread: a session with the preview alone while idle, with the preview and the encoder's input surface while recording (a new session each time); requests use `TEMPLATE_RECORD` with the fps fixed (`AE_TARGET_FPS_RANGE` fps..fps), continuous video focus, stabilization as set, and AE/AWB lock plus an AF trigger for **Lock AE/AF** (re-sent when the session is recreated). Creating a session closes the one before, whose callbacks may still be queued: every session has a generation, and callbacks from any but the latest are ignored. **Lock AE/AF** pressed while a session is being made is applied by that session when it starts. Record pressed while the camera is still opening starts once it has opened. Sessions are made from an `OutputConfiguration` for each surface (`output`), the preview's carrying its mirror mode on Android 13 and later: a front camera's mirrored or not as Settings says, the encoder's never. The preview is a `SurfaceView`'s surface: a session's stream takes the size its surface has when the session is made, and a SurfaceView's keeps the size asked for (`setFixedSize`, `MainActivity.openCamera`), which nothing else changes, not a `TextureView`'s, which its view sets to its own size whenever it is resized or its layer remade, from the UI thread; the camera opens once `surfaceChanged` says the surface has the size, the camera open before (another lens's) closed meanwhile. The surface goes when the screen does: `surfaceDestroyed` closes the camera and waits for it, as Android asks. A close, whichever way (`closeNow`, or the camera `lost`), lets go of whatever waits for the session being made (a stop's), and closes not waited for (`closeSoon`) are in order with the openings after them. Errors say whether the camera is closed (taken, disconnected, failed, or unable to stream the preview), which ends a recording, or only refused a request. |
| `VideoRecording.kt` | One take: starts the sound first, then the encoder and the camera's drawing into it; on stop, stops the camera's drawing (waiting for the session switch), ends the encoder, the sound, the muxer. Keeps what was recorded after an error; deletes a file with no picture. |
| `VideoEncoder.kt` | `MediaCodec` H.264 with an input surface (keyframe every second, no B-frames asked for); a drain thread moves frames into the muxer. The encoder is the one `AvcEncoder.pick` names for the size and frame rate (`findEncoderForFormat`), which is also what `CameraCatalog` asks when deciding what to offer, so an offered choice is one the encoder used takes. Each encoded frame's `presentationTimeUs` is the camera's timestamp for it. |
| `InputReader.kt` | One input read as a take reads it: an `AudioRecord` (a second of buffer) from the chosen input at the chosen rate and channels, the gain, the clip record, the meter, the routing, on a thread of its own. `AudioCapture` records what it reads. Before a take, `MainActivity.refreshMonitor` runs one keeping nothing, for the meter and the clip lights, while the screen is up and no take records (setting: *Level meter before recording*), afresh whenever the rate, channels, processing or input change, again after its input fails or won't open (audio restarted, say: after a second, then twice as long each time it fails again, up to 16 s), and stopped before the take's own capture starts, since some inputs take one reader at a time. It is opened and let go of on a thread of its own (`monitorWork`), in order, and Record waits for it to have let go. What the take and the meter read with (format, source, input) is worked out in one place (`captureSetup`). "Listening to:" says which input it really hears. |
| `AudioCapture.kt` | The voice recorder's capture (`AudioRecord`, `CaptureLoop`, `Gain`, `ClipRecord`, the meter) plus the alignment (`Aligner`) and the AAC encoder into the muxer (`AacTrack`), and the optional WAV (`WavPcmEncoder`). |
| `AvMuxer.kt` | The MP4, shared by two threads: synchronized; sets time 0 at the first video frame and finds that frame's clock; turns the encoders' formats into `Mp4Track`s; `Mp4Writer` behind `Mp4Part`. |
| `Mp4Writer.kt` | Pure: the app's own MP4 writer, a "hybrid" MP4 (see *Files*): fragmented while recording, an ordinary MP4 once finished. Also `AnnexB` (the encoder's start codes to MP4's lengths, one copy per sample) and the box builder. Tested with real streams through ffprobe and ffmpeg where they are installed. |
| `Mp4Finish.kt` | Pure: the finished take's index (`finalMoov`: the fragmented header's boxes, `mvex` out, the durations and the edit list in, each sample table filled), which `Mp4Writer.stop` writes; and, for a take cut off, the same from the file alone (`inspect`, `finish`): the index read back out of the fragments' `moof`s, every sample that reached the disk whole kept (a fragment cut off within its samples keeps those, its `mdat` shortened to them), then the index appended and the rest turned `free`, in `stop`'s order, so a finishing cut off can be run again. A take stopped and one cut off then finished are the same file, byte for byte (tested). Only this app's layout is read: a whole box out of place leaves the file alone (`UNKNOWN`); a file cut off before its header was whole is `EMPTY`. |
| `TakeRepair.kt` | Pure: a cut-off take's files, MP4 (`Mp4Finish`) or WAV (`WavPcmEncoder.inspectCutOff`/`finishCutOff`: the sizes of what it holds, in whole frames): what each was left as (`FileState`: finished, cut off, empty, not this app's, out of reach, gone), and finishing it; one with nothing in it is removed. A file not there is gone only if its storage is there; else, like one that can't be read, out of reach, and looked at again later. |
| `CardFiles.kt` | Pure but for reading the mount table; shared with the voice recorder: whether a card holds files of 4 GiB (see *Files*). `knownOf` says what is known of a card before a take and how (`CardKnown`), for the take (`answerFor`) and the settings screen alike (`SaveFolders.cardKnown` finds the folder's card). `volumeId` (the card's folder under `/storage`), `typeFromMountInfo` and `holdsBigFiles` (what `/proc/self/mountinfo` says of it), `canGrowPast` (the try: grown past the limit, read back, put back), and `CardAnswer`, what one take's files know of their card, which `answerFor` makes from the mount and `Settings`' memory of the card (`MainActivity.cardAnswerFor`). |
| `WriteQueue.kt` | Pure: a file's writes run in order on a thread of their own, so the threads that hand `Mp4Writer` samples (under `AvMuxer`'s lock, the capture thread's among them) and `WavTrack` its sound never wait for a stalled disk; a caller waits only once a queue is full (64 MB for an MP4), or with `offer` doesn't wait but is turned down (15 s of sound for a WAV, which goes on with silence). The first failure ends the writing and is thrown to the next caller; waiting for the writing to end outlasts an interrupt, since the waiter then finishes the file. |
| `MuxCore.kt` | Pure: what goes into the file when. The file starts once the picture's format and first frame and the sound's first *sample* are in (or the sound has ended without one): a file takes no track once its header is written, and a sound track with no samples has no place in it. Sound is written behind the picture (a sample waits until the picture reaches its time), so at the end the sound past the last frame is left out. Picture held more than 10 s for a sound that never comes goes on without it. A file nearing its size limit ends at the next keyframe, and the take goes on in a new file from there (see *Files*). |
| `Pauses.kt` | Pure: the take's pauses, in time and in the sound's frames, for both tracks to leave out alike (see *Pause*). |
| `AvTiming.kt` | Pure: `frameClockOffset` (which clock a camera frame is on), `orientationHint`, and `buttonTurn`/`nearestRotation` (how far the controls turn, with 30° of capture so they don't flutter near 45°). |
| `SoundClock.kt` | Pure: the sound's capture times through the take, fitted from `getTimestamp` readings; finds sound lost on the way, and places the picture on the sound's timeline (see *Sync*). |
| `VideoFormats.kt` | Pure: `VideoSize`, the sizes/fps/bitrates offered, the default bitrate, the preview's size. |
| `InputPicker.kt` | The list of inputs to record from, Automatic first (the one ticked: `InputDevices.listIndex`), which the camera screen's Input line and the settings screen's *Microphone input* row both offer; the settings screen follows inputs plugged in and out. |
| `Choices.kt` | `chooseOne`: the dialog that asks for one of a list, for every choice the two screens offer. |
| Copied from the voice recorder | `Gain`, `Clipping`, `CaptureSource`, `InputDevices`, `SampleRateSupport`, `AudioFormatSpec`, `CaptureLoop`, `SpectrumAnalyzer`, `SpectrumView`, `BarMotion`, `Fft`, `WavPcmEncoder` (the WAV writer alone, as a `WavPart`, with `write` from an offset and `truncate`), `StorageUtil` (without the sound-only free-time helpers), `DirectoryPickerDialog`, `Insets`, `Views`, `PermissionUtil` (adapted: camera + mic). |

## Sync: the picture and the sound on one clock

Everything is timed on `CLOCK_MONOTONIC` (`System.nanoTime`). Each video frame carries a camera
timestamp, which the encoder keeps as its `presentationTimeUs`; `AudioRecord.getTimestamp` gives a
captured sound frame's time in `TIMEBASE_MONOTONIC`.

- The frames' clock is read off the first frame (`AvTiming.frameClockOffset`), not taken from
  `SENSOR_INFO_TIMESTAMP_SOURCE`: a camera whose source is `REALTIME` (`CLOCK_BOOTTIME`) still
  hands a video encoder frames on the monotonic clock (Android does that for encoder surfaces;
  `OutputConfiguration.TIMESTAMP_BASE_DEFAULT` documents it from API 33), but not every device
  need. The first frame was captured a moment ago, so its timestamp is near its own clock's
  present; the two clocks differ by all the time the phone has slept since it started. A frame
  near neither is placed at when it came out of the encoder, and the report says the timing was
  estimated.
- Should the sound still come out more than the hold (10 s) from the picture, the clocks don't
  match: capture fails with that message, rather than padding the track with that much silence.

- The sound starts first (`AudioRecord` running before the camera draws into the encoder), and is
  held, at most 10 s of it, until the first video frame reaches the muxer, which sets
  `videoStartNanos`.
- A `getTimestamp` reading is taken after every buffer read and given to the `SoundClock`, which
  fits a line through them, capture time against frame position (single readings jitter by a
  fraction of a millisecond, which per buffer would be clicks). A device that gives none within a
  second of capture is timed by an estimate (the buffer just read ended about now), and the report
  says the timing was estimated, unless real readings come later and correct it.
- At the first video frame, the clock says which frame was captured then: the held frames before
  it are dropped, or silence goes first if the sound started after it, so file time 0 is the same
  moment in both; the AAC track's times count frames from there, and the WAV starts at the same
  frame.
- The AAC encoder's priming: an encoder's first output holds frames of its own from before the
  first input's sound (about 2000 at 48 kHz for Android's own, which says nothing of it), yet is
  stamped with the first input's time, and players don't trim it unless the file says to (and
  not every one heeds it then). The MP4's sound would play that much late (40 ms at 48 kHz), the WAV not.
  So `AacPriming` measures it on the phone: a click through the encoder and back through a
  decoder. `AacPrimingStore` (process-wide) measures each format in the background once in each
  run of the app, never during a take (an encoder can be updated without Android, and a bad value
  is put right next run), and remembers the result by encoder name. Record cancels a measurement
  still under way, so its codecs are gone before the take's start, and the take reads what is
  remembered for the encoder it really uses. The AAC track then leaves that many frames of its start out of the
  encoder's input and stamps the rest from 0, so what comes out plays at the track's times. A
  measurement that fails counts as none.
- The end: the camera stops drawing first, and the sound runs on until the encoder has finished,
  a second or more. `MuxCore` leaves out the AAC samples past the picture's last frame (plus one
  frame's length), and the WAV is cut at the same time, so both files end with the picture.
- Lost sound: when a stretch never arrives (the input re-routed, the buffer overran), the frames
  after it were captured later than the line says. Readings are judged half a second at a time by
  their median; one window 10 ms or more off the line, and the next agreeing with it to 4 ms,
  make a gap, and the track gets that much silence (or, the other way, loses that many frames),
  so the sound after it is in step again. The silence goes at the first reading off the line
  (found as the best split between on the line and off it, so a stray reading doesn't move it):
  a buffer's read after the loss when readings are dense, and right at the end of a stall, which
  leaves no readings to place it by otherwise; not where capture is when the gap is confirmed, a second or so
  later: the sound goes into the track two seconds behind capture (`SoundDelay`), so the place is
  still to come. Only the first quarter second goes in at once, the hold building up after it:
  the MP4 starts with the sound's first encoded sample and holds the picture in memory until then. A gap longer than the hold fails capture: the timing
  has gone wrong. The `AudioRecord` buffer holds a second, so the capture thread (which also
  feeds the AAC encoder and hands the WAV its sound, written on a thread of its own) can stall
  that long without losing anything.
- Drift: the line's slope is the sound's real rate against the system clock, and a USB
  microphone's own clock may run tens of parts per million off: tens of milliseconds over half an
  hour. The sound isn't resampled for it; instead each video frame goes where the sound captured
  at the same moment is (`SoundClock.fileUsAt`), so the picture's times stretch by those parts per
  million, which no one can see, and the two stay together for the whole take.

## Picture

- Sizes: 4K, 1080p, 720p (16:9) where the camera's `MediaCodec` output sizes and an H.264 encoder's
  capabilities both have them; frame rates where the camera lists a fixed range and the stream's
  minimum frame duration allows it at that size.
- Bitrate default: 0.28 bits a pixel a frame (about 17 Mbit/s for 1080p30, near what phones'
  camera apps use), rounded to the offered list.
- Orientation: the screen is portrait-only; the MP4's orientation hint is the sensor's orientation
  plus the quarter turn the controls stand at when Record is pressed (`AvTiming.buttonTurn`, from
  `OrientationEventListener`, which keeps its last turn while the phone lies flat), the other way
  for the front camera: the video comes out the way the user sees the controls. The front
  camera's video is never mirrored (an encoder's surface takes no mirror mode); its preview is
  shown as the video records it, unless Settings › *Mirror front camera preview* asks for a
  mirror's (`OutputConfiguration.setMirrorMode` on the preview's output, Android 13 and later:
  before, Android always mirrors it). The preview is sized to the video's shape, below the status bar, at the
  top; the controls' panel covers its lower part, so tapping the preview hides and shows it.
- Edge-to-edge (targetSdk 35): the camera screen pads its top bar and panel by the system bars'
  insets itself; the settings screen uses the voice recorder's `padBelowActionBar`.

## Sound

As in the voice recorder: the input by `InputDevices` (stored as type + name, never a silent
fallback: a missing input stops the start, or, mid-recording, stops the recording and saves it,
since a video can't be paused for a reconnect the way a sound recording can), `CaptureSource` for
processing, `Gain` and the two clip kinds, the meter. The rates offered are
`SampleRateSupport.supported(M4A, channels)`: the MP4's sound must be AAC, and the probe rejects a
rate the AAC encoder claims but doesn't do. The WAV, when kept, has the capture rate.

## Files

- The MP4 is the app's own (`Mp4Writer`), not `MediaMuxer`'s: a "hybrid" MP4, as OBS calls it.
  While recording it is a fragmented MP4: an index-less `moov` (with `mvex`) up front, then a
  fragment about every second, each a `moof` (its own small index) and an `mdat` with its samples,
  starting at a keyframe and written in one go, and pushed to the disk itself every five. A
  fragment ends at the first keyframe once it holds a second of picture, less half a frame (so a
  keyframe a hair early still ends one), or at any frame past 5 s or 32 MB (an encoder that
  stops making keyframes must not pile the take up in memory). The writing is done on a thread
  of its own (`WriteQueue`). A take cut off at any moment (a crash, the battery dying, the app
  killed) is a fragmented MP4 that plays to its last whole fragment: the picture to a second or
  two before the end, the sound to two seconds less (held back for gaps: *Sync*), and a
  power cut may also lose what wasn't yet pushed to the disk, up to five fragments. A part
  ended mid-take (a split, below) is finished in the background; the take's end waits for it.
  When the take ends normally, the whole
  index is written at the end as an ordinary `moov`, with 64-bit offsets, and then the first
  `moov` and every `moof` are turned into `free` boxes, which readers skip: an ordinary MP4 with
  its samples in many `mdat` boxes, which any editor reads. The order keeps it playable
  throughout: until the first `moov` is turned, readers use it and the fragments. MediaMuxer
  can't write fragments, hence the writer of its own. As MediaMuxer's did, it dates the file
  (`mvhd`, `tkhd` and `mdhd` hold when it was made: galleries and editors sort by it) and says
  the picture's colours in a `colr` box when the encoder's format says them (`VideoColor`, as
  Android's `ColorUtils` maps them), so players don't have to guess the range.
- One take is one MP4, however long, unless it is saved on a FAT32 card, whose files stop short
  of 4 GiB. Android's API can't tell FAT32 from exFAT, so a take on a removable card learns it
  (`CardFiles`, shared with the voice recorder), into one `CardAnswer` its MP4 and WAV share:
  from the card's own mount in `/proc/self/mountinfo` (`/mnt/media_rw/<volume id>`, `vfat` or
  `exfat`; Samsung's `sdfat` says which it serves in its `fs=` option) at the take's start;
  failing that, from what an earlier take on the card found (`Settings.cardBigFiles`, kept under
  the card's file-system serial and its size, `CardFiles.memoryKey`: a yes remembered for the
  wrong card would run a FAT32 card's take into 4 GiB, so a volume named without a serial,
  `public:179,65`, isn't remembered); failing that, by trying. The log says which
  (`MainActivity.cardAnswerFor`). Then the first file is asked, 80 MB before the limit, whether it
  can grow past it (`Mp4Part.startFat32Probe`, in order with the writes: the file made a byte
  longer than FAT32 holds for a moment and put back, its length read back to be sure, which
  grows it by those 80 MB or so, with the fragment held in memory and the index's share counted
  for each sample, on exFAT taking the clusters and, on older drivers, writing zeros). Not if
  that would grow it by more than a take cut off with that many samples can leave
  (`Mp4Writer.maxProbeGrowth`, under `Mp4Finish.cutAllowance`, 256 MB and 32 bytes a sample:
  one cut off during the try must still look cut off), nor with too little free space: then no
  answer comes, the log says why, and nothing is learnt of the card. The answer goes straight
  to the take's `CardAnswer`, from the thread that writes the file. What a try finds, whichever
  of the take's files makes it, is kept for the card's later takes. exFAT,
  which most cards over 32 GB are, keeps the take one file; a yes that comes late calls off a
  split pending, or stops the files after the split from splitting. Otherwise (FAT32, or no
  answer) within 64 MB of the limit (room for the index and for the picture until the next
  keyframe, at most a second), the file ends at the next keyframe and the take goes on in
  `<name>_part2.mp4`, `_part3`, ..., each starting at 0 with a keyframe. The sound before the
  keyframe goes to the old file, which stays open until the sound has passed that point.
- The WAV (`WavTrack`) is one file however long the take: past 4 GiB (six hours of 48 kHz
  stereo), where RIFF's 32-bit sizes stop, it is finished as RF64 (EBU Tech 3306: `RF64` for
  `RIFF`, a `ds64` chunk in the place a `JUNK` chunk held, with the 64-bit sizes), which ffmpeg,
  libsndfile, Audacity and most editors read; from 4 GiB on the header is rewritten as RF64 with
  the sizes so far every second of sound, so a take cut off past 4 GiB is RF64 already, all but
  its last second (below that, its "unknown" sizes read to the end of the file). On a removable
  card that is FAT32 (as the take knows it, above, or as the first part finds when it is about
  to be full: `WavPcmEncoder.canGrowPastFat32`, a few bytes' growth), which holds no file of
  4 GiB, it goes on in `<name>_part2.wav`, ... instead. A card believed to hold big files whose
  part is refused past FAT32's size after all (EFBIG) is taken back to parts, the WAV going on,
  and kept so for the card (`CardAnswer.refutedBy`; an MP4 refused so ends the take, and its
  report corrects the card the same way). A yes believed (the mount, a memory, the MP4's try) is
  still tried at the WAV's first part's end, a few bytes' growth, since a storage layer that
  caches writes may refuse them only at their close; a try refused takes it back
  (`CardAnswer.found`), and a no a take found outranks the mount's yes in the take after. The
  WAV is written on a thread of its own (`WriteQueue`, 15 s of sound waiting at most), parts
  finished and made there too: a part's close can write back what the
  storage layer holds, and making one updates the card's directory, which the capture thread,
  with its second of input, must not wait for. It never waits for the WAV even when those 15 s
  are waiting (`WriteQueue.offer`): the sound handed over meanwhile is let go, and once the card
  catches up, as much silence goes in its place (`WavTrack.silencedFrames`), so the WAV stays
  in step with the video, whose own sound is whole; the message after the take says how much.
  Waiting would hold up the capture thread and, past its second of input, cost the video's sound
  or the take. A WAV write that fails
  (a card removed) ends the WAV, keeping what it got, not the take: the WAV is a copy, and the
  video has its own sound.
- The WAV goes beside the video, except where Android won't let the app make a sound file:
  without "All files access" (Android 11 and later), an app may make in a shared folder only the
  kind of file it is for, and Movies (the default folder), DCIM and Pictures take no sound. Then the
  WAV goes to the same volume's Recordings (Music before Android 12), in a folder named as the
  video's, and the message after the take says where (`SaveFolders.wavDirectory`).
- A file whose storage fills before its index is written stays a fragmented MP4 (it plays, but
  isn't an ordinary one). While recording, the free space is checked every second; below 64 MB
  plus five seconds of the take's data, the take is stopped and saved. Record refuses to start
  with less than twice that.

## Pause

A pause is kept by `Pauses`, shared by the picture and the sound, in two measures: when it began
and ended on `CLOCK_MONOTONIC`, and which of the sound's capture frames (`SoundClock`) those moments
were, worked out once, when it begins and ends. The camera stops drawing into the encoder
(`CameraController.setDrawing`: only the repeating request changes, in the same session). The
sound leaves out the frames in a pause as they come out of the hold-back (`PauseCut`): it passes
the sound on in capture order, with each gap's silence where the sound was lost, so counting from
the capture frame of its first frame places every frame, and silence for sound lost in a pause
goes with it. The picture (`PictureGate`) leaves out the frames captured in one, and puts the
rest where the sound's frames say, less the sound left out before them, so the two agree to the
frame and the gap closes in both. Clipping in a pause lights the clip lights, but isn't reported after the
take, which goes by the take's own sound (`TakeClips`): nor is clipping before the picture's
first frame (the tap on Record) or past its end. After a resume the
encoder is asked for a keyframe, and frames are left out until one comes: those before it would
lean on frames that aren't in the file. Frames still on their way from the pause may take the
keyframe asked for, so it is asked for again when a frame is left out for want of one. A pause can start only once the picture and the sound
have both started.

## Lifecycle

Recording happens while `MainActivity` is in front (the screen is kept on meanwhile). Leaving it
stops and saves the recording, and closes the camera: Android takes the camera from an app that
isn't in front, so a foreground service would not keep the picture going. The stop runs off the
main thread (it waits for the camera and the encoders) while the preview's surface goes, which
closes the camera at once, waiting for it (`surfaceDestroyed`): the take's picture ends there, and
the stop finds the camera closed, the encoder's surface free. The result comes back as a snackbar
with **Play** (a `FileProvider` URI to the video player), above the panel so that it covers no
control (`MainActivity.showMessage`, anchored to the panel while it shows); the screen's root is a
`CoordinatorLayout`, which sees only the touches no control takes, so that it can be swiped away;
a tap closes it too, and so does the next take as it starts.

A take cut off anyhow plays to its last whole fragment (*Files*). An uncaught exception on any
thread does better: it finishes the take in progress, into an ordinary MP4, before Android's own
handler ends the process (`VideoRecording.guardAgainstCrashes`). The WAV is written as it goes
and plays to where it stopped.

What a killed app, a dead battery or a failed stop leaves is finished afterwards, if the user
says so. Every file a take makes (its MP4s and WAVs, parts included) is noted as it is made
(`Settings.unfinishedFiles`, `VideoRecording.notedFiles`) and forgotten when the take ends
whole; a stop that went wrong forgets only those found whole or gone, so what it left cut off
(the storage full, say) is offered too. Each time the screen comes up, until answered in this
process, and never while a take is under way (`VideoRecording.underWay`), whose own files are
noted too, `MainActivity.checkUnfinished` looks at what is noted, off the main thread
(`TakeRepair.inspect`); Record waits for it. What becomes of each is `TakeRepair.fate`: files
whole, gone or not this app's are forgotten; those out of reach (a card out, access withdrawn)
are kept, and looked at again each time the screen comes up; if any were left cut off, or with
nothing in them, a dialog names them, in whichever screen is up when the look ends, and it must
be answered (a screen recreated under it asks again). **Finish** makes the cut-off ones whole (`Mp4Finish.finish`: an ordinary
MP4, the same file Stop would have made of what reached the disk; a WAV given its true sizes) and
removes the empty ones, then tells the gallery; **Leave as it is** forgets them. A file that
fails to finish stays noted, and plays as it did.

## Signing

Debug-signed with the voice recorder's key (`local.properties`: `debugKeystore=`), checked by
`gradlew checkReleaseKey` (SHA-256 `66:7F:61:11…`). A different application id, so the two apps
install side by side.

## Checking a build on the phone

What the JVM tests can't reach, in the order worth checking:

1. **A short take:** 10 s with the USB mic as the input, clapping on camera at the start. On the
   PC, `ffprobe` the MP4 (a video and an AAC stream, the right rate and length, the rotation; the
   sound no longer than the picture) and check the clap's sound against the frame where the
   hands meet.
2. **The clock:** the same on a phone that has slept since it last started (as good as every
   phone): the sound must still meet the clap, not be off by the time asleep.
3. **A long take** with the USB mic, 15 minutes or more, with a clap at the start and the end:
   both claps in step means the picture follows the mic's clock.
4. **Switching the input mid-take** (Input row), clapping after: the sound after the switch must
   still be in step (the gap is filled with silence).
5. **Lock AE/AF** pressed right after Record, and Record pressed right after Flip or coming back
   from Settings: the take must go on. And Lock AE/AF on, then Record: the take's first frames
   must look as the preview did when locked (no jump in brightness or colour as it starts).
6. **WAV without All files access:** the WAV lands in Recordings/VideoRecordings and the message
   says so.
7. **A take cut off:** start a take, and 20 s in force-stop the app (Settings › Apps › Video
   Recorder › Force stop): the MP4's picture must play to 18 or 19 s and its sound to 16 or 17 s,
   in step (clap a few seconds before stopping it), and the WAV must end near where the MP4's
   sound does. Then start the app again: it must offer to finish the take, and after **Finish**
   the MP4 must seek in Google Photos and open in the editor you use, and the WAV say its true
   length. And a normal take must open in that editor too (an ordinary MP4, with its samples in
   many `mdat` boxes).
8. **The meter coming back:** with the camera screen up and no take recording, restart Android's
   audio (`adb shell killall audioserver`, or unplug and replug the USB mic): the meter must
   move again within a couple of seconds.
9. **A long take on a card:** on an exFAT card (most over 32 GB), a take past 4 GB stays one MP4
   (and one WAV); on a FAT32 card (32 GB or less, as a rule) it goes on in `_part2`, cleanly at a
   keyframe. First, whether the app can read the card's file system: Settings › *SD card* says
   it without adb ("exFAT, as Android mounts it", say); or start a take on the card and read
   `adb logcat -s VideoRecorder`, whose line "Take on card ..." says how the take knows the card: "its mount says exfat" (or `vfat`; the app's own mount table, which `adb shell
   run-as` doesn't show, being adbd's), "remembered", or "to be tried". If it is to be tried, the
   app makes the file a little longer than 4 GiB for a moment as the take nears it, reading the
   length back: on FAT32 the refusal should come through Android's storage layer as EFBIG
   (`CardFiles.refusedForSize`; a line "a try found ..." says what it found). Any other error
   gives no answer, which splits all the same, but leaves the card to be tried again by every take.
10. **The preview's shape:** with the front camera, on Android 13 and later, the preview not mirrored (writing reads as it does in the video) unless Settings › *Mirror front camera preview* is on (before 13, always mirrored, and no such row); the preview, upright and unstretched, keeps the video's shape when
   the app opens, after Record's pause, coming back from Settings and from Home, and after Flip
   (to a lens with another preview size too); leaving the screen mid-take saves the take. A line
   "Preview: its surface is ..." in `adb logcat -s VideoRecorder` says the camera waited for its
   surface's size: once at most each time the preview comes up.
