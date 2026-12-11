# Private TS pilot collector

The 0.2.8 app adds an opt-in Automatic test log menu, encrypted local token, persistent bounded queue, five-minute attempts, and additional attempts on checkpoints, connection failure and logout while the app process runs. No GitHub or Google account credential belongs in an APK or public commit.

## One-time deployment
1. Create a standalone Google Apps Script project under the intended private account; copy Code.gs.
2. Set LOG_TOKEN in Script Properties to a cryptographically random test-only secret of at least 32 characters. Never commit it. Rotate if exposed.
3. Run setupCollector and authorize the Drive/Sheets scopes. It creates a private folder and index sheet.
4. Deploy as a web app, execute as owner, accessible to external clients (if account policy permits). The endpoint is public-facing but requires the separate test token on every upload. Do not share the output sheet or folder publicly. For broader deployment use per-device revocable credentials and rate limiting.
5. In the app, open Automatic test log, enter the Google /exec URL and test token, activate. Verify an acknowledged batch in the sheet and its associated Drive file. Test offline retry and duplicate ACK.
6. Remove test logs according to the agreed retention policy; use test participants who consent to diagnostics. Review scrubbed payloads before expanding the pilot. Technical identifiers may still be personal data.

## Scope / open acceptance tests
- Build via GitHub Actions. No automatic public TS release from this test branch.
- Existing 0.2.7 behavior retained: dark UI, test-name suffix, PTT, mute/AFK, channel browsing and reconnect, local journal.
- Confirm signing compatibility, actual RX/TX, locked/unauthorized channels, AFK return, volume, current/last speaker and connection loss on real devices.
- Verify server-side OktoAccess mapping by verified UID/user ID and permitted channels; never grant access from name alone.
- QR enrollment, boot startup, process-death/background scheduling and automatic secure provisioning still require implementation/verification. Do not claim they are delivered.
- The collector is not deployed by this commit; no upload occurs until it is configured. Queue is bounded, so long offline periods may drop events; the local rolling journal is retained separately. No continuous ChatGPT monitoring is enabled.
