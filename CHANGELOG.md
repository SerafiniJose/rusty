# Changelog

All notable changes to Rusty are documented here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and the project uses
[Semantic Versioning](https://semver.org/spec/v2.0.0.html).

The section matching each release tag is published as that release's notes and is
what the app shows under **About & updates → What's new**.

## [Unreleased]

### Added
- Cameras from Frigate: Settings → Cameras → Frigate takes your Frigate
  server's address and sign-in, then lists its cameras with one switch each
  to put them on the wall. Live view plays Frigate's restream and the wall
  shows Frigate's latest frame, so the camera itself only ever talks to
  Frigate. If the restream has a login of its own, you enter it once and
  every Frigate camera uses it.
- Clock styles for the lock screen: Ambient, Midnight, Slate, Ember and a light
  one, Paper. Fade background keeps the time readable, and works on Spotify
  Canvas too. Thanks to Ibi-bit (PR #16).
- Snowfall, a clock style with snow falling over a forest at night while the view
  drifts slowly forward. It holds still while music is loaded.
- Your own clock style from a file. Pick the colours and lettering in a small
  text file, then add it in Settings → Lock screen. The clock styles page in
  Rusty's docs explains every line.
- A Preview button in Settings → Lock screen.
- Cover size, in Settings → Spotify: Small, Medium or Large artwork on the
  Now Playing screen.
- A Lyrics button next to the playback controls. Tapping the cover still opens
  lyrics too. Thanks to Ibi-bit (PR #19).
- Rusty's icon wears a Santa hat from 24 to 31 December.

### Changed
- Now Playing has a new layout, with a smaller cover and centred text and
  controls. Choose Large under Cover size for the previous cover. Thanks to
  Ibi-bit (PR #19).
- The Screensaver settings are now called Lock screen, with Start after at the
  top.
- OLED is now one of the clock styles instead of a separate choice. If you
  already use it, nothing changes.

### Fixed
- The background behind Now Playing is a smooth blur of the cover instead of
  coloured blocks. Thanks to Ibi-bit (PR #17).
- Stopping the Spotify receiver and starting it again quickly no longer risks
  a crash. Thanks to Ibi-bit (PR #27).
- The control page opens from an IPv6 address. Thanks to Ibi-bit (PR #23).
- Oversized replies from Immich or the network, and saved passwords that can't
  be read, no longer risk crashing Rusty. Thanks to Ibi-bit (PR #24).
- Live view works on cameras that send extra data before they answer, such as
  the Reolink E1 Pro.
- The first choice in a row of settings no longer has its circle cut off.

## [2.8.2] - 2026-10-21

### Fixed
- Picking a song from a list in the Spotify app plays that song again,
  instead of the first song in the list. This was a recent bug in librespot,
  the Spotify library Rusty uses: the Spotify app changed what it sends when
  you pick a song.

### Changed
- Crossfade now only blends a song into the next one when it plays on by
  itself. A song you pick, skip to or go back to starts right away, and the
  screen changes with it.

## [2.8.1] - 2026-10-14

### Fixed
- Fixed a bug where Rusty could crash when its shared camera turned off:
  after the last viewer left, after a snapshot, or when sharing was switched
  off.

## [2.8.0] - 2026-09-29

### Added
- Crossfade between tracks, on at 4 s by default: set it from 0 to 12 s in
  Settings → Spotify, or Off for gapless playback. The now-playing screen and
  Canvas video dissolve across it.
- Seek within a track on Rusty's own screen: drag the progress bar, or focus
  it and press left or right on a TV remote to step 10 s (30 s held).
- Announcements from the control page show their text on screen while they're
  spoken. Switch it off in Settings → Voice.
- Settings → Voice, a tab of its own for announcements, with system voices
  under their own chip.
- Pick the Home Assistant dashboard on screen from the control page: the
  dashboards on Rusty's chip bar show under Home. /api/home_assistant/dashboard
  does the same for automations.
- A green dot on the info button when an update is available. About & updates
  has Check now, and /api/update/check does the same.

### Changed
- The control page shows the lock screen theme only when Lock is the selected
  source.
- Rusty checks for updates once a day and remembers the answer across
  restarts.
- About & updates moved to a chip at the top of Services & status that shows
  the version, and turns green with Update when there is one.
- What's new, in About & updates and on the control page, lists each change on
  one line under its section, with Show details for the rest.

### Optimizations
- Spotify audio plays through Android's AudioTrack: steadier on a busy device,
  instant pause, exact resume. Thanks to pculebras (PR #13).
- Smaller install: the old native audio libraries are gone.
- androidx.media3 1.11: a stalled camera stream recovers instead of freezing.

### Fixed
- Restarting the Spotify receiver no longer leaves the old player behind or
  hangs the service.
- Tapping outside a camera form while typing only hides the keyboard.
- A settings tab at the strip's edge shows its whole TV focus ring.
- Adding a camera shows "Signing in…" after you enter its credentials, instead
  of the address lookup screen again.

## [2.7.0] - 2026-09-20

### Added
- Share this camera. A Rusty with a camera can stream it to other Rusty
  devices, Home Assistant or VLC over plain RTSP, switched on either in
  Settings → Cameras or from a card on the control page. Needs Remote
  control on; off by default, and open to anyone on your network unless
  you've set a Remote control password.
- Open the control page by scanning a QR code. Settings → Remote Control →
  Control page shows the server's live address and a Show QR button, so a
  phone doesn't have to be told an IP address by hand. The code carries the
  address only, never the password.
- Pinch to zoom the live camera picture, up to 4x, and drag to move around
  it. Touch only.
- Seek within a track from Spotify. Dragging the progress bar in a Spotify
  client now moves playback on Rusty, and the position it shows stays
  right after a correction. Thanks to HazZelnutz (PR #11).

### Changed
- Spoken announcements no longer need the DLNA player running.
- The README is now a short landing page; requirements, build steps, how
  it works, cameras and remote control have their own pages under docs/.

### Fixed
- Rusty is properly navigable with a TV remote again: the settings tab strip is
  visible and reachable with the D-pad, the focus highlight keeps clear of the
  text it surrounds everywhere it appears, and Back on the Home Assistant page
  returns to Rusty's own buttons instead of closing the app. Touch is unchanged.
- Lighter on the device, which matters on the MediaTek Echo Shows where
  video and audio compete for memory bandwidth. Canvas videos no longer run
  two decoders at once when the screensaver covers the now-playing screen,
  a Canvas loop buffers a few seconds ahead instead of nearly a minute, and
  launching Rusty while it is already running returns to the running copy
  instead of stacking a second one, each with its own Home Assistant page.
  Should also help with audio micro-cuts on weaker devices.
- Restarting Remote control or the DLNA player no longer finds its port
  still taken by the copy that just stopped.
- The Home Assistant dashboard fills the whole page instead of leaving a
  band for a status bar that isn't there.
- The Slideshow server section starts collapsed like the others.
- Camera grid tiles no longer show a dark bar along their bottom edge.

## [2.6.0] - 2026-09-05

### Added
- Cameras. A wall of snapshot tiles from your RTSP cameras, refreshed on a
  timer, and a full-screen live view with sound, a sub/main stream switch and
  a snapshot button that saves to Pictures/Rusty. Add a camera by scanning
  the network (ONVIF), by address, or by hand; drag to reorder; show every
  camera at once or pages of 4, 6 or 8 that can turn on their own. Off by
  default; turn it on in Settings → General.
- Cameras on the control page. Pick a camera to show on the device, or go
  back to the wall, from any browser. New /api/camera endpoints.
- Startup volume. New Spotify Connect sessions start at the level you choose
  in Settings → Spotify, not at half volume.

### Changed
- The app download is about 23 MB smaller.
- The corner clock and the floating buttons line up with each page's own
  controls.

### Fixed
- Popup cards no longer bring the system bars back while immersive mode is
  on.

## [2.5.0] - 2026-08-30

### Added
- Spoken announcements. Type a message on the control page and Rusty says it
  out loud; music ducks and resumes around it.
- Downloadable voices. Piper neural voices speak entirely on the device.
  Manage voices and quality in Settings → Remote Control.
- Optional password protecting the control page and API.
- Report an issue link in About & updates.

### Changed
- The control page is redesigned as a status deck: live status up top, a
  sliding source switch, and drag-anywhere faders.
- Spotify settings are regrouped into collapsible sections.

### Fixed
- Desktop Spotify clients can connect to Rusty again.
- Home Assistant pages with a floating section title no longer overlap their
  content.

## [2.4.0] - 2026-08-15

### Added
- Remote control from any browser on your network. An optional control page and
  HTTP API Rusty serves itself on port 8765: switch what's on screen, bring Rusty
  forward, turn the screen on or off, set brightness and volume, and re-aim the
  Slideshow's filters. Off by default; read the security note in the README before
  enabling it.
- Services & status. One page showing every service and feature at a glance, each
  with its state, name and address. Open it from the info button on any screen.
- Update Rusty from Rusty. About & updates — and the control page — can check for a
  new release and install it. Android always asks for confirmation on the device
  screen.
- Playback takeover. Rusty can react when someone starts playing on this receiver:
  switch to the Spotify page, and wake the screen and come to the front. Two toggles
  in Settings → Spotify, both off by default, and only a genuine new play triggers
  them. Waking and coming forward needs the "Display over other apps" permission;
  until it's granted the switch shows amber.
- Screen control. Turn the display off or set its brightness remotely. Off is a
  black overlay that keeps the panel awake, so turning it back on is instant.
- Home Assistant chrome in Rusty's style: a section bar with its own back control,
  dashboard chips that stay in step as you navigate, and a floating title instead of
  a repainted header.

### Changed
- The Spotify-only session sheet is now the app-wide Services & status page.

### Fixed
- Home Assistant's sub pages — security, lights, climate, history — opened blank.
- The Home Assistant dark theme did not stick: it painted for a moment and then
  reverted to light on every load.
- Turning the DLNA Player feature off left its renderer service running.

## [2.3.0] - 2026-07-23

### Added
- Immich Slideshow screensaver. A new screensaver face that shows photos from your
  own Immich server. Enter the server address and an API key, then pick what it
  shows — your whole library, or a selection of albums, people or tags chosen from a
  searchable picker with thumbnails. Photos change on a timer (10 seconds to 5
  minutes) with a slow Ken Burns drift and a blurred fill behind them, plus an
  optional clock, optional photo info (date, place, people), and an optional split
  view that pairs two portrait photos side by side. Tap the photo for pause, next
  and previous; a remote's media keys work too. The API key needs read-only access;
  the exact Immich permissions to enable are listed in the project README.
- Sign in to Home Assistant from settings. Enter your Home Assistant address,
  username and password — and a two-factor code if you use one — right in Rusty's
  settings, instead of only through the dashboard's web page. Rusty stays signed in
  across restarts.
- Home Assistant theme. Choose which of your Home Assistant dashboard themes Rusty
  uses; it tints its own top and bottom bars to match so the screen looks like one
  piece.

### Changed
- The screensaver faces are now named Clock, OLED, Spotify Canvas and Immich
  Slideshow.
- Password and API-key fields have a show/hide button.

### Security
- API keys and your Home Assistant sign-in are kept in encrypted storage, and
  nothing Rusty stores leaves the device: cloud backup and device-to-device transfer
  are both switched off. Settings warns when a server address is plain http, since
  the credential then crosses your network unencrypted.

### Fixed
- Popup cards (settings, filter pickers) re-size when the device rotates instead of
  overflowing off the screen.
- Home Assistant player: the mix-mode and fade options no longer overflow a narrow
  settings card.

## [2.2.0] - 2026-07-17

### Added
- Home Assistant media renderer. Rusty now shows up as a media player in Home
  Assistant and other DLNA/UPnP apps, so you can send text-to-speech announcements and
  audio to it over the network. Announcements duck or pause Spotify and then hand
  playback back automatically, with an optional volume fade (off, 250, 500, or
  1000 ms). Radio streams play too.
- DLNA player screen. An optional full-screen now-playing view for media sent to
  Rusty — album art, title, artist, and a progress bar with play, pause, stop, and
  seek. Turn it on under the app's settings.

### Changed
- The default Spotify Connect device name is now Rusty Speaker.

## [2.1.0] - 2026-07-09

### Fixed
- Updates now install over an existing version. Releases are signed with a stable
  key; the jump from v2.0.0 needs one final uninstall, then future updates apply
  normally.
- Android TV: a remote key now dismisses the idle screensaver, restoring D-pad
  control on devices like the NVIDIA Shield.
- Album art now loads at full resolution.

## [2.0.0] - 2026-06-29

Rusty grows from a single-purpose Spotify Connect receiver into an ambient,
multi-feature appliance. The Spotify receiver works exactly as before — everything
new is additive, and the whole-screen features are off by default.

### Added
- **Screensaver.** After an idle timeout — or a tap on the clock — Rusty shows a
  full-screen idle face and gently wakes back to now-playing. Choose a clean Clock
  face, an OLED-burn-in-safe drifting face, or a Canvas face that plays the track's
  looping Spotify Canvas video.
- **Home Assistant as a second screen.** Sign in once and Rusty shows your Home
  Assistant dashboards full-screen in a kiosk-style view, with switcher chips to jump
  between them.
- **Spotify Canvas in now-playing.** Optionally fill the now-playing screen with the
  track's looping Canvas video instead of static album art.
- **Start on boot.** Optionally launch Rusty automatically when the device powers on,
  so it comes back as an always-on display.
- **Keep screen on.** An optional switch holds the display awake while Rusty is in
  front, honored on both now-playing and lyrics.

### Changed
- Settings are now organized into tabs, one page per feature.

## [1.3.1] - 2026-06-24

### Fixed
- Fixed playback failing with every track skipping and no sound, caused by Spotify
  handing out an unreachable audio server. The receiver now falls back to the other
  servers Spotify provides instead of giving up on the track.

## [1.3.0] - 2026-06-24

### Added
- Full Android TV support.

## [1.2.0] - 2026-06-11

### Added
- In-app version display with an update check.

## [1.1.0] - 2026-06-10

### Added
- Start/stop control for the receiver from Settings and the notification, so you can
  take it off the network without force-quitting the app.

## [1.0.0] - 2026-06-08

### Added
- Spotify Connect receiver with zero-config discovery and direct, high-bitrate
  playback through the native AAudio backend.
- Ambient now-playing screen with album-art color wash, synced lyrics, and an idle
  clock face.
- Transport controls, live receiver rename, selectable bitrate (96 / 160 / 320 kbps),
  a fullscreen mode, and a 12/24-hour clock.

[Unreleased]: https://github.com/SerafiniJose/rusty/compare/v2.5.0...HEAD
[2.5.0]: https://github.com/SerafiniJose/rusty/compare/v2.4.0...v2.5.0
[2.4.0]: https://github.com/SerafiniJose/rusty/compare/v2.3.0...v2.4.0
[2.3.0]: https://github.com/SerafiniJose/rusty/compare/v2.2.0...v2.3.0
[2.2.0]: https://github.com/SerafiniJose/rusty/compare/v2.1.0...v2.2.0
[2.1.0]: https://github.com/SerafiniJose/rusty/compare/v2.0.0...v2.1.0
[2.0.0]: https://github.com/SerafiniJose/rusty/compare/v1.3.1...v2.0.0
[1.3.1]: https://github.com/SerafiniJose/rusty/compare/v1.3.0...v1.3.1
[1.3.0]: https://github.com/SerafiniJose/rusty/compare/v1.2.0...v1.3.0
[1.2.0]: https://github.com/SerafiniJose/rusty/compare/v1.1.0...v1.2.0
[1.1.0]: https://github.com/SerafiniJose/rusty/compare/v1.0.0...v1.1.0
[1.0.0]: https://github.com/SerafiniJose/rusty/releases/tag/v1.0.0
