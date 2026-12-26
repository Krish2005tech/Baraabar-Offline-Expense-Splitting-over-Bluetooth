# What is left

Status as of Phase 3 (commit `1692775`). Phases follow the plan in
[docs/DESIGN.md](docs/DESIGN.md) §11.

| Phase | Status |
|---|---|
| 1. Expenses, splits, balances, local event log | Done |
| 2. Merge rules, sync protocol, multi-phone simulation | Done |
| 3. BLE transport, sync engine, debug screen | Built; **phone check pending** |
| 4. Security: keys, signatures, handshake, QR invites | Not started |
| 5. Real screens, background sync, backup and restore | Not started |
| 6. Real-phone measurements and final docs | Not started |

## Right now: Phase 3 phone check

- [ ] Run [docs/MANUAL_TESTS.md](docs/MANUAL_TESTS.md) on 2 phones (3 for the relay test), ideally different makes.
- [ ] Record the 100-event sync time, MTU and KB/s (target: under 10 s).
- [ ] Fix any Bluetooth problems found, before Phase 4 adds encryption on top.

## Phase 4: security and real membership

- [ ] Device identity from an Android Keystore key, replacing the random ID (A17).
- [ ] Sign every event; reject bad signatures, unknown authors and non-members.
- [ ] Authenticated, encrypted session handshake (SIGMA-style ECDH P-256 → AES-256-GCM),
      replacing the plaintext sessions (A26).
- [ ] Group membership tokens in `Hello` instead of plaintext group IDs (A26).
- [ ] Advert keys derived from the group secret (A28).
- [ ] QR invites (group ID, group secret, inviter fingerprint) using CameraX and ZXing,
      replacing add-member-by-name (A21) and the test-only "Offer all my groups" switch (A28).
- [ ] Leave and remove a member, with a warning if their balance isn't zero.
- [ ] Rotate the group secret after a removal.
- [ ] Keep and relay proof of forked histories (equivocation), and exclude the
      offending author's later events (A24).
- [ ] Link sync status to members rather than devices (A25).
- [ ] Threat model section completed and tests: tampering, replay, unauthorised
      events, equivocation, a man-in-the-middle on the handshake.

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
- [ ] Recovery from a nearby member, and linking a second device.
- [ ] String resources and ViewModel/Compose UI tests.

## Phase 6: prove it

- [ ] Full 3-phone manual checklist.
- [ ] Real measurements against the targets: 20 members, 5,000 events,
      100 events in 10 s. Report them as measured, with explanations for any target missed.
- [ ] Tune the engine timing (A27, A29) from those measurements.
- [ ] Final README: diagram, protocol, threat model, limitations.

## Known gaps and stand-ins until then

- Sync is unencrypted and unauthenticated (A26). **Don't use with real data yet.**
- Joining a group is via the test-only "Offer all my groups" switch (A28).
- Sync runs only while the app is open; the debug screen keeps the display on (A30).
- The toolchain is pinned to older versions on purpose (A14); upgrading is a separate task.
