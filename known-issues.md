# Known issues

Open bugs, limits and debt, each with where it lives and what fixing it would take.

- **A review still owed (2026-11-30).** The card redesign (`d62b654..4fac7e9`) was reviewed by
  Opus at max and Fable at xhigh, but the fixes that followed grew into changes of their own:
  the try's answer by callback, Mp4Finish's cut allowance growing with the take, the WAV on a
  thread of its own, a refuted yes, a believed yes tried at the WAV's part end
  (`4fac7e9..a48e6b1`), and the Settings › SD card row after them (`efef4e0`). Those had only
  their tests and mutation runs: the account's weekly limit stood at 99%. Once it resets
  (Dec 2), run `/code-review max commits 4fac7e9..efef4e0` with Opus, then Fable at xhigh, and
  fix what they find.

- **Not yet tested on a phone.** Built and unit-tested on the PC only (2026-11-29): the camera
  sessions, the encoders, the muxing and above all the sync need recordings on the phone (see
  `design.md`, *Checking a build on the phone*, for the list). Until then treat it as unproven.
  Splitting at 4 GB can only be seen on a FAT32 card (check 9), and the gap filling only when the
  input really loses sound. Whether the app's own mount table lists the card (`CardFiles`,
  `/mnt/media_rw/<id>`) is what check 9 finds first: if it doesn't, every card is learnt by the
  try, once per card where the try can tell and the card has a serial to be remembered by, and
  else by every long take on it.

- **Recording ends when the app leaves the screen.** Android takes the camera from an app that isn't
  in front, so a call or a press of Home stops the video (it is saved). A foreground service of
  type `camera|microphone` would keep the camera only on some devices and versions.

- **Session switch at Record, and Lock AE/AF across it.** Starting a recording builds a new camera
  session with the encoder's surface, so the preview pauses for a moment and the video starts
  after it. With Lock AE/AF on, the new session's very first request asks for the lock: on a
  camera that keeps its exposure and white balance across sessions (as Open Camera's long use of
  the same approach suggests most do), the take keeps the locked look; on one that restarts them,
  it would lock at start-up values, too dark, too bright or tinted (Fable's review of 1b87d13,
  finding 4). The fix for both is one session from the camera's opening to its closing, holding
  the encoder's surface throughout: a persistent input surface
  (`MediaCodec.createPersistentInputSurface`), sized by configuring the next take's encoder
  before the session is made, and drawn into only while recording (the repeating request
  targets it), which CameraX does too. It waits for check 5 in `design.md` (*Checking a build on
  the phone*): whether the lock holds through the switch on this phone decides whether it is
  worth the device-dependent risks a persistent surface brings.
