# Known issues

Open bugs, limits and debt, each with where it lives and what fixing it would take.

- **Not yet tested on a phone.** Built and unit-tested on the PC only (2026-11-29): the camera
  sessions, the encoders, the muxing and above all the sync need recordings on the phone (see
  `design.md`, *Checking a build on the phone*, for the list). Until then treat it as unproven.
  Splitting at 4 GB can only be seen on Android 10 or a removable card, and the gap filling only
  when the input really loses sound.

- **A take killed outright loses its MP4.** An MP4's index is written when the take ends: a
  crash finishes the take first (`VideoRecording.guardAgainstCrashes`), but a process killed
  outright (the battery dying, a task killer) leaves an MP4 with none, which nothing plays (the WAV
  survives). Ending a file every N minutes as well as at the size limit (`MuxCore` already splits)
  would bound the loss to the last part, at the cost of joining parts for every long take: a
  choice for the user, so not done unasked.

- **No pause.** The voice recorder pauses; a video here can only be stopped. Pausing would mean
  holding the camera's drawing into the encoder and shifting every later timestamp back by the
  paused span, in both tracks.

- **Recording ends when the app leaves the screen.** Android takes the camera from an app that isn't
  in front, so a call or a press of Home stops the video (it is saved). A foreground service of
  type `camera|microphone` would keep the camera only on some devices and versions.

- **The screen's controls don't turn with the phone.** The screen is portrait-only; a video made
  holding the phone sideways comes out landscape (the orientation hint), but the buttons stay
  where they were. Turning the controls (not the layout) with `OrientationEventListener` would fix
  it.

- **Session switch at Record.** Starting a recording builds a new camera session with the encoder's
  surface, so the preview pauses for a moment; the video starts after it. A persistent input
  surface (`MediaCodec.createPersistentInputSurface`) in the session from the start would avoid it,
  but the camera can't configure a surface that no encoder has sized yet.
