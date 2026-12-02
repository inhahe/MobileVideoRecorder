# Known issues

Open bugs, limits and debt, each with where it lives and what fixing it would take.

- **The MP4 believes a card's yes without trying it.** When the card's mount says exFAT, or an
  earlier take's try found it holds big files, the MP4 doesn't try the card as it nears 4 GiB
  (`MuxCore.nearLimit` asks only a card not known). The WAV does try a believed yes, at its first
  part's end, but that comes hours later. So on a card whose storage layer refuses a file of
  4 GiB all the same, the first long take ends when its MP4 reaches 4 GB; the refusal is then
  remembered (`CardKnown.Source.REFUSED`), so the card's later takes split. Whether any phone
  really does this is unknown: phone check 9 is the first chance to see. The fix would be for the
  MP4 to try a believed yes too, once a take, holding a split due until the answer comes, as it
  does for a card not known. The cost: every long take on an exFAT card grows its file by up to
  ~180 MB for a moment (writing zeros, on older drivers), and splits if the answer is late. This
  needs a decision, and is best decided after the phone check. (Both reviews of
  `4fac7e9..efef4e0` raised it; forgetting a refusal, which would have walked into it, is no
  longer offered.)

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
