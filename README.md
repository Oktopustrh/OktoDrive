# OktoDrive

Copyright © 2026 Odd Skaset / Oktopus Design. All rights reserved.

OktoDrive is proprietary software. Source code may not be copied, modified, distributed, sublicensed, sold, published, or used to create derivative works without prior written permission from the copyright holder, except where such restriction is prohibited by applicable law. See `LICENSE`.

Android Mumble client project for radio-style communication.

## Goals
- Reliable Mumble voice connection first
- Push-to-talk and channel switching
- Configurable P1–P4 hardware buttons
- Dual-watch listening and transmit behavior, after core audio is stable
- Automated builds and tests via GitHub Actions

## Status
Initial project scaffold. No working audio client yet.

## Development
Open in Android Studio with JDK 17 and Android SDK 35, or build in GitHub Actions.

Do not commit server passwords, credentials or signing keys.

## TS 0.2.7 diagnostic pilot

Dark UI, test name suffix, encrypted local password fallback, persistent rolling logs and five-minute local checkpoints. Public CI artifacts contain no server password. Remote log ingestion and OktoAccess server-side name matching are not yet configured.
