# OktoDrive TS 0.3.10 (1040)

Based on 0.3.9, commit 2d465eb4726dc38abe553e618460027c81c924ae.

- Last-speaker labels refresh when asynchronous name lookups complete, even
  after the last audio packet. Names survive partial updates and a confirmed
  rejoin by the same UID. Another UID or session cannot inherit the old label.
- Android network security configuration supplements the system CA store only
  for the five GitHub update/download hosts listed in the XML. Normal chain,
  validity and hostname verification remain enabled. No user CA or proxy CA is
  included. Other application connections retain system-only trust.
- Update requests log stage, host, HTTP status, installed/available builds and
  exception causes. Metadata requests disable caching. The version dialog
  displays both installed and available versions.
- CI builds a non-debuggable release with the permanent signing certificate,
  runs JVM tests and Android 7 instrumentation, and checks the live API,
  manifest and APK checksum. The TLS test repeats these requests using only
  the bundled public roots to cover an incomplete OEM system trust store.
- The versioned public APK is downloaded and hashed before the `ts-latest`
  manifest changes. The published channel is read back for verification.

## Public root bundle

`app/src/main/res/raw/github_update_roots.pem` contains public, self-signed
roots copied unchanged from the operating system's Mozilla-based CA bundle.
Only GitHub hosts use these additional anchors. Issuer documentation:

- https://www.sectigo.com/knowledge-base/detail/Sectigo-Public-Root-CAs-Migration
- https://knowledge.digicert.com/general-information/digicert-trusted-root-authority-certificates
- https://learn.microsoft.com/en-us/security/trusted-root/participants-list
- https://letsencrypt.org/certificates/
- https://developer.android.com/privacy-and-security/security-config

| Root | SHA-256 |
|---|---|
| Sectigo Public Server Authentication Root E46 | c90f26f0fb1b4018b22227519b5ca2b53e2ca5b3be5cf18efe1bef47380c5383 |
| Sectigo Public Server Authentication Root R46 | 7bb647a62aeeac88bf257aa522d01ffea395e0ab45c73f93f65654ec38f25a06 |
| USERTrust ECC Certification Authority | 4ff460d54b9c86dabfbcfc5712e0400d2bed3fbc4d4fbdaa86e06adcd2a9ad7a |
| USERTrust RSA Certification Authority | e793c9b02fd8aa13e21c31228accb08119643b749c898964b1746d46c3d4cbd2 |
| DigiCert Global Root G2 | cb3ccbb76031e5e0138f8dd39a23f9de47ffc35e43c1144cea27d46a5ab1cb5f |
| DigiCert Global Root G3 | 31ad6648f8104138c738f39ea4320133393e3a18cc02296ef97c2ac9ef6731d0 |
| Microsoft RSA Root Certificate Authority 2017 | c741f70f4b2a8d88bf2e71c14122ef53ef10eba0cfa5e64cfa20f418853073e0 |
| Microsoft ECC Root Certificate Authority 2017 | 358df39d764af9e1b766e9c972df352ee15cfac227af6ad1d70e8e4a6edcba02 |
| DigiCert TLS RSA4096 Root G5 | 371a00dc0533b3721a7eeb40e8419e70799d2b0a0f2c1d80693165f7cec4ad75 |
| DigiCert TLS ECC P384 Root G5 | 018e13f0772532cf809bd1b17281867283fc48c6e13be9c69812854a490c1b05 |
| ISRG Root X1 | 96bcec06264976f37460779acf28c5a7cfe8a3c0aae11a8ffcee05c0bddf08c6 |
| ISRG Root X2 | 69729b8e15a86efc177a57afb7171dfc64add28c2fca8cf1507e34453ccb1470 |

The live TLS probe on 2026-12-07 observed Sectigo E36/E46 for the API and
website, and Let's Encrypt YR1 → Root YR → ISRG Root X1 for release assets.
The Android 7 emulator reproduced the missing trust anchor at the manifest
download before ISRG roots were added.

## Installation

Install over the existing application; do not uninstall or clear app data.
Existing builds whose HTTPS check works can use the update button after
publication. A TM7 build already failing certificate validation cannot fetch
its own trust-store fix and may require this update to be installed manually
once. Wrong system time or network interception still requires diagnosis.

Physical TM7/B8000 sound, microphone, pedal and other hardware behavior must
still be tested on the radios. An Android 7 emulator does not verify OEM
hardware or a specific radio's clock, network or certificate store.
