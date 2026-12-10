# Pinned TS3J owner-controlled build

The diagnostic build of TS3J starts from upstream revision
`db57d60c989e399626aa16d921390f5033e6cdeb`. The checked-in patch adds only
numeric UDP transport diagnostics; it does not modify audio encoding, packet
processing, retry or protocol behavior. CI checks out that exact revision and
applies this patch before installing the artifact into the workflow-local Maven
repository.

TS3J retains its upstream `LICENSE` and file-level license notices. The patch
must remain small enough to audit and must never include packet payloads,
addresses, identities or other personal data.
