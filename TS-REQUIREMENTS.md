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
