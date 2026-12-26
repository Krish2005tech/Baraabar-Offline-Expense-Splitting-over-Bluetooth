# What is left

Status as of Phase 4. Phases follow the plan in
[docs/DESIGN.md](docs/DESIGN.md) §11.

| Phase | Status |
|---|---|
| 1. Expenses, splits, balances, local event log | Done |
| 2. Merge rules, sync protocol, multi-phone simulation | Done |
| 3. BLE transport, sync engine, debug screen | Built; **phone check pending** |
| 4. Security: keys, signatures, handshake, QR invites | Built; **phone check pending** |
| 5. Real screens, background sync, backup and restore | Not started |
| 6. Real-phone measurements and final docs | Not started |

## Right now: phone check (Phases 3–4)

- [ ] Run [docs/MANUAL_TESTS.md](docs/MANUAL_TESTS.md) on 2 phones (3 for the relay
      and removal tests), ideally different makes, including section 8.
- [ ] Record the 100-event sync time, MTU and KB/s (target: under 10 s). Encryption
      and signatures add work per event, so this is the number that matters now.
- [ ] Check the Keystore on real hardware: key made on first use, signing works,
      wrapped secrets read back after an app restart. None of this runs under Robolectric.
- [ ] Check QR scanning in poor light and at an angle, and on a phone without a camera (paste).
- [ ] Fix whatever these turn up.

## Phase 4: done (on the JVM)

Built and tested on the JVM, not yet on phones: Keystore identity (A17), signed
events, the SIGMA-I handshake and AES-GCM sessions (A26), group tokens, advert keys
from the group secret (A28), QR invites with single use and expiry (A35), leave and
remove with a balance warning and cutoffs (A32), secret rotation, and equivocation
proofs that are relayed and left out of every projection (A24). Threat model:
DESIGN.md §9a.

Measured on the build machine's JVM (not a phone) in `SimulationTest`: signing
5,000 events took about 4 s; storing them, with signature checks, about 11–12 s;
syncing them to a second simulated phone about 15 s. That is about 2 ms per checked
event, mostly ECDSA verification in the desktop JDK. Phones use a different
provider (Conscrypt), so the phone figure has to be measured in Phase 6. A typical
signed expense event is 299 bytes.

Carried over to Phase 5:
- [ ] Show sync status per member rather than per device (A25).
- [ ] Revoking a single device (`DeviceRevoked`) has rules and tests in the projector,
      but no button yet.

## Phase 5: the real app

- [ ] Screens: groups list, group detail, add/edit expense (equal, exact,
      percentage and shares splits), expense history and conflicts, balances
      and simplified "who pays whom", settle up, members, invites, Sync now,
      settings.
- [ ] Delete and restore expenses from the UI, including concurrent deletes (A22).
- [ ] "Balances may be outdated" warnings, from sync status.
- [ ] Accessibility: TalkBack labels, touch targets, font scaling, contrast.
- [ ] Permission explanations in the main flow (currently only on the debug screen).
- [ ] Foreground service, so sync works with the app in the background (A30).
- [ ] Encrypted backup file (Argon2id + AES-GCM through the Storage Access
      Framework) and restore, with a new device ID after restore.
- [ ] Recovery from a nearby member as a guided flow. The mechanism exists: an
      invite for an existing member links the new phone (`DeviceLinked`); the
      restored phone gets a new device ID.
- [ ] String resources and ViewModel/Compose UI tests.

## Phase 6: prove it

- [ ] Full 3-phone manual checklist.
- [ ] Real measurements against the targets: 20 members, 5,000 events,
      100 events in 10 s. Report them as measured, with explanations for any target missed.
- [ ] Tune the engine timing (A27, A29) from those measurements.
- [ ] Final README: diagram, protocol, threat model, limitations.

## Known gaps and stand-ins until then

- Security is built but unaudited and untested on phones. **Don't use with real data yet.**
- The app is still the developer screen; the real screens are Phase 5.
- A Phase 3 build can't sync with a Phase 4 build (protocol version 2), and
  upgrading drops Phase 1–3 test data (A16).
- Sync runs only while the app is open; the debug screen keeps the display on (A30).
- The toolchain is pinned to older versions on purpose (A14); upgrading is a separate task.
