# OktoDrive TS – test prototype

- Preserve current OktoDrive layout, logo and onboarding. Add a small red TS mark in the lower-right corner of the launch logo (approximately one quarter of the logo height; verify visually with owner). Distinguish launcher icon as well.
- Separate Android application ID `no.oktodrive.ts`; keep Mumble main branch and releases unchanged. Do not publish TS builds to the Mumble release channel.
- Replace Mumble transport with a validated TeamSpeak 3 voice client; no production rollout before protocol, license and radio tests.
- Physical and on-screen PTT: press to transmit, release to stop; stop on disconnect, focus loss or mic mute. Never transmit while muted.
- Separate speaker mute and microphone mute controls. Send actual microphone mute state to TeamSpeak server (not only local audio suppression); verify state from another client. Keep local mute enforced even if signaling fails.
- Physical up/down keys: cycle authorized channels only, with spoken channel names. Server enforces permissions.
- Future QR onboarding through Octopus Control / OktoAccess 2.0; centrally assigned name, UID association and channel profile.
- Test on Inrico and Anysecu radios, including physical keys, audio routing, reconnect and simultaneous installation with Mumble.

Current branch baseline explicitly lacks implemented audio/PTT. No TS engine or working TS APK is claimed yet. Audit CI/release workflows before building or publishing.

## Shared requirements for TS and Mumble

- On fresh installation default Start on boot and Keep screen awake to ON. Persist settings across updates and restarts; expose switches for intentional override.
- First launch guides operator through any required Android/vendor autostart and battery optimization settings; do not silently change protected OS settings. Boot receiver and permitted foreground service must restore radio operation after reboot, subject to Android version and device restrictions. Test boot after first launch and after unlock; automatic foreground Activity launch is not guaranteed on stock Android.
- Keep display awake while radio UI is visible (FLAG_KEEP_SCREEN_ON); test dedicated-radio/kiosk or OEM settings where continuous display is required. Do not defeat explicit user power-off or lock. Allow brightness adjustment.
- Verify on clean Inrico/Anysecu installation, reboot, power cycling and battery operation. Start with TS implementation; port to Mumble separately without destabilizing the existing release.

## Opus/PTT pilot comparison

The current pilot is the `ts-0.3.38` release at `0c7d5432c49d717cc387459f9d4c2d4912326662`.
OktoDrive uses TS3J for TeamSpeak transport and Concentus for a 48 kHz mono, VOIP,
20 ms software Opus path. The current `SoftwareOpusEncoder` sets bitrate and
complexity=3; it logs the effective VBR/CVBR/DTX/FEC/packet-loss/bandwidth getters
without changing their library defaults. TX now keeps one pre-initialized Opus
encoder per connected session and reuses it between bursts, with reset-state
attempts logged at burst start and fallback recreation if reset reports failure.
Capture is a dedicated audio-priority thread feeding a bounded queue of eight
encoded packets, dropping the oldest packet when full.

Reference sources were checked without copying implementation code:

- `acomminos/Jumble` at `34c374af8823c790676508310f6f8c783c7c97a1`:
  `AudioHandler.java:55-58,201-235` uses 48 kHz, mono and 480-sample capture
  frames; `OpusEncoder.java:46-62` creates a VOIP encoder, sets bitrate and VBR=0.
- `quite/humla` at `f62478fd8ca2d3740ed9e89851ccedf17b567936`:
  `AudioHandler.java:58-60,227-239` uses 48 kHz mono/10 ms input;
  `audio/encoder/OpusEncoder.java:47-98` accumulates frames and explicitly uses
  VBR=0; `HumlaUDP.java:53-75,225-253` has a separate consumer and an unbounded
  outgoing queue. DTX, FEC, expected packet loss, CVBR and complexity are not
  configured; decode FEC is zero. Mumla at
  `b352860188f2e0a7c0f2cc6d331c95aa782282cb` defaults to 40 kbit/s and two
  10 ms frames per packet (`Settings.java:75-80,132-145`).
- `Womsxd/mumdroid` `ee01f28dcc903ae6903a71f0aaa6dfa4a51ffa04` is a
  complementary BSD-style, independently written reference. It defaults to
  48 kHz mono/20 ms, explicitly resets the encoder at talk-spurt start and
  bounds its capture queue to eight entries (`OpusCodec.kt:18-38,130-196,
  234-242`; `AudioInput.kt:106-124,171-194`).

Jumble, Humla and Mumla are Mumble implementations and GPL-licensed; their code
must not be copied into this proprietary project without a compatible license.
Their Mumble framing and encryption are also not TeamSpeak protocol evidence.
The canonical GitLab mirrors, F-Droid metadata and a TeamSpeak full-client SDK
licensing/source page were not accessible in this environment. No authoritative
public Rumble Android implementation was found.

For this pilot, preserve user defaults and expose one change at a time. The
24 kbit/s/MIC/Speex-off/0 dB comparison remains a field-test preset, not a
replacement default. Effective TX/RX settings are journaled without credentials.
Normal PTT is rejected by recent remote speech, with a local double tone and a
release/repress latch. Once local PTT has started, remote voice packets do not
preempt it; the first accepted local transmission keeps the floor until release.
BREAK remains the explicit override. TS3 clients may still begin speaking
concurrently before a voice packet reaches this device, so the network-latency
race cannot be removed client-side without server arbitration; final permission
remains server-controlled.

Telemetry is automatic during ordinary use and does not require drivers to run
fixed-interval stopwatch tests. Journal entries include idle-before-PTT timing,
encoder init/reset/reuse with encoder age and burst counters, capture-start,
first PCM/encode/handoff, queue overflows and watchdog recovery events.

Pilot verification must separately record cold/warm press-to-first-PCM,
first-encoded and first-handoff timings, TX queue drops/age, capture timeout and
recovery, release after touch cancel/focus loss, simultaneous PTT, reconnect, and
comparison against the original TS client. Run on Android 7 and 11, retain RX
regression measurements, and roll back by reinstalling the preceding 0.3.38
build. No automatic production publication is part of this work.
