# Private TS pilot collector

The 0.2.8 app adds an opt-in Automatic test log menu, encrypted local token, persistent bounded queue, five-minute attempts, and additional attempts on checkpoints, connection failure and logout while the app process runs. No GitHub or Google account credential belongs in an APK or public commit.

## One-time deployment
1. Create a standalone Google Apps Script project under the intended private account; copy Code.gs.
2. Run setupCollector: it generates a random test-only LOG_TOKEN in Script Properties on first use. An existing token is retained. Never commit the token. Rotate if exposed.
3. Review and authorize the Drive/Sheets scopes. Google requests broad Drive/Sheets access for this standalone script; approval is required before authorization. setupCollector creates a private folder and index sheet inside it. Run testCollector to verify rejection, acknowledgement, deduplication and saved log content using one clearly labelled synthetic record.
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

## Receiver verification

Run `node tools/log-collector/test-collector.cjs` for the receiver tests with in-memory Google service doubles. These verify payload validation, retry deduplication, stored log contents, lock release and setup idempotency. They do not replace running `testCollector` against Google or uploading from an Android device.

A GET to the deployed web app returns only service health and protocol version. It never returns log data or the upload token. Keep the token in Script Properties and the app's encrypted configuration. No production endpoint or account credential is embedded in the source.
