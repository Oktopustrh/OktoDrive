# Pilot 0.3.28 (1058)

Automatic startup connection previously shared the resume_session preference with manual logout and successful login. Logging out disabled the startup preference; logging in enabled it even if the user had disabled it. 0.3.28 introduces a separate persistent auto_connect_enabled preference, enabled by default as previously requested. The old resume flag describes the current session only. A fresh app launch with saved credentials may connect even after a prior manual logout; recreating an Activity after logout does not silently connect. Disabling the new preference remains effective across login/logout.

Automatic startup attempts keep retrying transient network failures when auto_reconnect is enabled; server command rejection, certificate errors and invalid setup require user attention. Existing capped retry intervals and manual cancellation are retained. Android device boot still has the existing platform/vendor restrictions; this change fixes app startup connection and does not claim universal unattended Android boot support.

The updater displays a short description and changes from skipped versions before the user chooses Update. Versioned release notes are packaged in the app and included in the update manifest and GitHub release. Publishing rejects a build without matching notes. Earlier app versions cannot render this new field; after installing 0.3.28, the latest notes are shown once on launch and remain available in settings. The next updates can show notes before download. Update checks/installations remain manual in Pilot.

The app no longer appends (Test) to the configured nickname. Existing names are normalized without changing TeamSpeak identity. There are no TX/RX processing changes.

Validation covers startup policy after logout/recreation, explicit disable, network-vs-terminal failure classification, version-filtered notes, user-controlled download, and Android 7 settings persistence. Existing Android 7 crash/queue recovery, audio, HTTPS, signing, unit and lint checks remain required. Actual unattended startup on TM7/B8000/phone must still be checked on hardware.
