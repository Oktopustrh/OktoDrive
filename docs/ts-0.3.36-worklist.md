# OktoDrive TS 0.3.36 — worklist (2026-12-14)

Base: 0.3.35 audio recovery (a8b26270d49c5bcb0ef1abb4827851226ebae5fa). Preserve signing, package, user settings and Android 7 compatibility. Pilot only until verified.

## Diagnostic fixes (priority)
- [ ] Investigate PTT crash on first 2–3 transmissions after update; correlate native crash on TM7 Plus with capture/encoder startup, lifecycle and concurrent teardown. Reproduce cold update and repeated PTT. Do not infer root cause from symptom alone.
- [ ] RX buffer overflow: prior sample reports 39 discarded packets in one burst. Compare queue depth, playback timing and packet arrival; fix bounded queue/recovery without creating excessive latency.
- [ ] TX first syllable loss: prior sample 244 ms to first captured data and 513 ms to first encoded packet. Trace PTT, capture and encoder readiness; test after long idle and reconnect. Investigate RX onset clipping as well.
- [ ] Verify RX AGC runtime behavior (enabled by default in code); avoid pumping and noise amplification, compare per-sender levels.
- [ ] Validate jitter maximum calculation, time units and reset semantics. Correlate flags with network statistics and multiple radios; do not attribute all bad audio to app.
- [ ] Verify manual error marker reaches raw logs and event index; preserve diagnostic events/crashes during queue pressure and offline upload. Review 2 MB rotation and 96 KB upload queue; avoid indiscriminate extra logging. Analyze 0.3.35 data first; retain older crash/flag reference data. No deletion as part of app work.

## Agreed features
- [ ] Local collision warning: two short beeps once per overlap episode during PTT (including another already speaking when PTT starts). Keep normal RX speech muted while TX; resume immediately on release. No self-monitoring, no digital injection into TX; test acoustic leakage on speaker radios. Default collision warning, no full-duplex change required in this build.
- [ ] Replace stepped TX high-frequency EQ with slider 0 to -24 dB (proposed 1 dB steps), default 0 for new installs, preserve/migrate existing settings. Existing 2 kHz shelf; apply next PTT. No pitch shifting. Test intelligibility at strong attenuation.
- [ ] Move update button one menu level forward, bottom of menu; preserve update behavior. Broader menu cleanup deferred. Verify existing exit button remains available.

## Acceptance
- Test TM7 Android 7, TM7 Plus, B8000 and modern Android: upgrade without resetting identity/settings; repeated first PTT after upgrade, idle, reconnect, RX/TX overlap, collision beep, RX AGC, EQ persistence, no regressions in AFK or hardware buttons. Run unit tests and signed pilot build; verify before distribution. Keep bitrate and noise reduction defaults unchanged unless evidence requires a targeted fix. Findings above are reported samples, not a completed archive analysis.
