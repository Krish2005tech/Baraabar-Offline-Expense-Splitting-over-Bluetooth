# Baraabar – Offline Expense Splitting over Bluetooth

Baraabar ("equal" in Hindi) is an Android app for splitting group expenses,
in the style of Splitwise, that needs **no server and no internet**. Phones
in a group exchange changes directly over Bluetooth Low Energy whenever
they're near each other, and every phone works out the same balances on its own.

> **Status:** work in progress. Phases 1–3 of 6 are done. The sync engine and the
> Bluetooth transport are built and tested on the JVM, but **Bluetooth hasn't yet
> been checked on real phones**. The app currently opens on a developer sync
> screen. See [WHAT_IS_LEFT.md](WHAT_IS_LEFT.md).

## Why it's built this way

- **Offline by design.** The app has no `INTERNET` permission, and the build
  fails if any library tries to add one.
- **Event-sourced.** Every change (an added expense, an edit, a settlement) is an
  immutable event. Balances are never stored; each phone derives them from
  the set of events, so the same events always give the same balances.
- **Conflict-free sync.** Events are idempotent and order-independent. Concurrent
  edits are resolved by timestamp then device ID, and the losing version is kept
  in the history. A delete beats a concurrent edit. Wrong phone clocks don't
  break anything (hybrid logical clocks).
- **Relay.** Phones pass on everyone's events, not just their own, so A's
  changes reach C through B even if A and C never meet.
- **Exact money.** Amounts are whole minor units (paise) and split with a
  deterministic rounding rule, so the shares always add up to the total.

## Architecture

```
:app     Compose UI, ViewModels, manual DI          (Android)
:ble     BleTransport: advertiser, scanner, GATT    (Android, android.bluetooth only)
:data    Room event store, repository              (Android)
:sync    sync protocol, framing, engine, Transport  (pure Kotlin/JVM)
:domain  money, splits, balances, events, HLC       (pure Kotlin/JVM)
```

Everything important (splits, merge rules, the sync protocol, framing, the
background engine) is plain Kotlin and runs in fast JVM tests, including
multi-phone simulations over an in-memory network with dropped links and wrong
clocks. Bluetooth sits behind a `Transport` interface, with an in-memory fake for tests.

The full design is in [docs/DESIGN.md](docs/DESIGN.md): data model, sync protocol,
merge rules, cryptography plan, permissions, trade-offs, and the **assumptions
table (§10)**, which lists every choice that can be changed later.

## Stack

Kotlin 2.1, Jetpack Compose (Material 3), Coroutines and Flow, Room,
kotlinx.serialization (protobuf). minSdk 26 (Android 8.0), target SDK 35.
No third-party runtime libraries beyond JetBrains and AndroidX. Each dependency
is justified in DESIGN.md §7.

## Build and test

Requires JDK 17+ and the Android SDK (API 35).

```bash
./gradlew test                 # all unit, property and simulation tests
./gradlew :app:assembleDebug   # debug APK → app/build/outputs/apk/debug/app-debug.apk
```

CI (GitHub Actions) runs the tests, builds the debug APK, checks that no merged
manifest requests INTERNET, and uploads the APK as an artifact.

Current suite: 270 tests (297 runs, since the Android modules run in debug and release).

## Trying it on phones

Bluetooth can't be tested on emulators. Install the debug APK on two or three
phones and follow [docs/MANUAL_TESTS.md](docs/MANUAL_TESTS.md). Until QR invites
arrive (Phase 4), a new phone joins a group through a test-only "Offer all my
groups" switch.

## Security (planned)

Phase 2–3 sync is **plaintext with self-declared device IDs** and is for testing
only. Phase 4 adds:
- Android Keystore device keys and signed events
- a mutually authenticated, encrypted handshake (ECDH P-256, AES-256-GCM)
- QR-code invites, member removal with group-secret rotation
- rejection of bad signatures, non-members, replays and equivocation

The threat model is in DESIGN.md.
