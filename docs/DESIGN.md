# Baraabar: design

*Baraabar* (Hindi for "even" or "square") is a serverless, offline expense-sharing app for Android. Phones in a group sync directly over Bluetooth Low Energy. There is no backend, no account and no INTERNET permission.

---

## 0. How this relates to `guideline.md`

`guideline.md` describes a React + Vite + Capacitor app built by GitHub Actions. That stack can't meet three hard constraints of this project:

| Constraint | Why the guideline's stack fails it |
|---|---|
| Kotlin, Jetpack Compose, Room | Capacitor apps are a web UI running in a WebView |
| Direct BLE with each phone acting as **central and peripheral** | Capacitor's BLE plugins are central-only. None of them runs a GATT server. |
| No INTERNET permission | Capacitor's template and bridge expect it. It can be stripped, but then we would be fighting the framework. |

**Proposal:** build a native Kotlin/Compose app, and keep the guideline's **build workflow**:

- GitHub Actions (ubuntu, Temurin JDK 17) runs `./gradlew test assembleDebug` and uploads `app-debug.apk` as an artifact.
- A `.gitattributes` that forces LF line endings on `gradlew`, `gradlew` committed as executable, the wrapper jar committed, and the same pre-push checks (guideline sections 3.2, 4 and 7).
- A stable debug keystore stored as a repo secret (guideline section 8). This matters here because 2–3 phones get updated repeatedly, and without it every update needs an uninstall that wipes the test data.
- An extra CI step that fails the build if the merged manifest contains `android.permission.INTERNET`.

Your laptop already has JDK 20 and the Android SDK, so I can also run the JVM unit tests locally after each phase. CI remains the build of record.

---

## 1. Architecture

```
┌──────────────────────────────────────────────────────────────┐
│ :app   Compose UI · ViewModels · ForegroundService · AppContainer (manual DI)
└───────┬──────────────────────┬───────────────────────┬───────┘
        │                      │                       │
┌───────▼────────┐   ┌─────────▼──────────┐   ┌────────▼────────┐
│ :data (Android)│   │ :sync (pure JVM)   │   │ :ble (Android)  │
│ Room EventStore│◄──┤ SyncEngine, session│◄──┤ BleTransport:   │
│ Keystore signer│   │ protocol, framing, │   │ advertiser,     │
│ secret wrapping│   │ chunking, backoff, │   │ scanner, GATT   │
│ backup files   │   │ Transport iface +  │   │ server + client │
└───────┬────────┘   │ InMemoryTransport  │   └─────────────────┘
        │            └─────────┬──────────┘
┌───────▼──────────────────────▼───────┐   ┌─────────────────────┐
│ :domain (pure JVM)                    │   │ :crypto (pure JVM)  │
│ Money, splits, balances, debt         │   │ handshake, AEAD,    │
│ simplification, event types, HLC,     │   │ HKDF, Argon2 backup,│
│ deterministic projection (fold)       │   │ Signer interface    │
└───────────────────────────────────────┘   └─────────────────────┘
```

- **:domain, :sync and :crypto are plain Kotlin/JVM modules.** Splits, merge rules, the sync protocol and multi-phone simulations run as fast JVM tests, with no emulator.
- **`Transport` interface** (in :sync): `nearby: Flow<Set<PeerHandle>>` (each with its current advert), `incoming: Flow<Link>`, `connect(peer): Link` and `advertise(advert)`. A `Link` carries whole messages; `FramedLink` (also in :sync) turns a BLE frame channel into one. `InMemoryNetwork` can inject latency and dropped links. `BleTransport` in :ble is the real implementation.
- **`SyncCoordinator`** (in :sync) is the background engine: it advertises, decides whom to connect to and when, runs sessions, and backs off. It sees only `Transport`, so it's tested over the in-memory network in virtual time.
- **Event store interface** (in :sync), with a Room implementation in :data and an in-memory one in tests. One shared contract test suite runs against both (Room through Robolectric).
- **State is a pure function of the event set.** `project(events) → GroupState` sorts by a total order and folds. Balances are never stored as the source of truth. At 5,000 events the full recompute takes milliseconds, so we always recompute instead of maintaining incremental state, which is a whole class of bugs we never have to write.

---

## 2. Identity and keys

| Item | Choice |
|---|---|
| Device signing key | **ECDSA P-256 in Android Keystore** (alias `baraabar.device.v1`, SHA-256 only): hardware-backed where available, non-extractable, supported from API 23. Ed25519 in Keystore needs API 33+, so it can't be used on API 26. Made on first use. |
| Device ID | `SHA-256("baraabar/device-id/v1" ‖ X.509 public key)[0..16]`. It is self-certifying: a new key means a new ID, so a restored phone can never reuse sequence numbers. Every event that introduces a device carries its key, and ingest checks the ID against it. |
| Fingerprint | The inviter's device ID. It travels in the invite (`f=`), and the joiner checks it against the identity the handshake proves. |
| Member | A person (`memberId`, random 16 bytes) with **zero or more** devices (A31). Balances are per member. |
| Group ID | `SHA-256("baraabar/group-id/v1" ‖ creator key ‖ 16-byte nonce)[0..16]`. Ingest checks the genesis against it, so nobody can make a second genesis for an existing group's ID. |
| Group secret | 32 random bytes per **epoch**, starting at 0. Room stores it wrapped with a Keystore AES-256-GCM key (`baraabar.secrets.v1`). The log holds only its commitment, `SHA-256("baraabar/secret-commitment/v1" ‖ secret)`. |

---

## 3. Event format

Every change is an immutable signed event. **We sign bytes and store bytes**: verification always runs over the exact bytes we received, so we never depend on re-encoding being canonical.

```
SignedEvent { body: bytes, sig: bytes }      sig = ECDSA-P256-SHA256("baraabar/event/v1" ‖ body), DER
eventId = SHA-256(body)                       (computed from the body, not the signature, because ECDSA signatures are malleable)

EventBody (protobuf) {
  v        = 1
  groupId  : 16 bytes
  author   : deviceId (16 bytes)
  seq      : uint64, starts at 1, +1 per event per device
  prev     : 32 bytes, the eventId of the author's seq-1 event (zeros for seq 1)  → per-device hash chain
  hlc      : { wallMs: int64, counter: uint32 }
  type     : enum
  payload  : bytes (type-specific protobuf)
}
```

Event types:

| Type | Payload |
|---|---|
| `GroupCreated` | name, currency (default INR), creator member and display name, creator device key, group nonce, epoch 0 secret commitment. The author is the creator's device. |
| `MemberAdded` | memberId, display name, and optionally a deviceId with its public key. Without a device, the member exists for expenses but can't write yet (A31). Re-adding a removed member makes them active again, with their balance. |
| `DeviceLinked` | memberId, deviceId, public key: another phone for an existing member, or a restored one |
| `MemberRemoved` | memberId, plus a **cutoff** for each of the member's devices: the last seq the remover held from it. Leaving is removing yourself. |
| `DeviceRevoked` | deviceId and its cutoff |
| `SecretRotated` | new epoch number and `SHA-256(secret)` commitment. **The secret itself is never in the log.** |
| `ExpenseCreated`, `ExpenseEdited` | a full snapshot: description, amount, payers, split, category, date, note. Edits also carry `base` (the eventId of the version they edited). |
| `ExpenseDeleted`, `ExpenseRestored` | expenseId, `base` |
| `SettlementRecorded`, `SettlementDeleted` | from, to, amount, date, note |
| `GroupRenamed` | name |

**Serialisation:** kotlinx.serialization's protobuf format. It produces standard protobuf on the wire and is about half the size of JSON, which matters over BLE.

---

## 4. Money and splits

All amounts are a `Long` in minor units (paise), and amounts are capped at 10¹² minor units so no multiplication can overflow. Input strings are parsed digit by digit, never through `Double`. The number of minor digits comes from `java.util.Currency` (INR has 2, JPY has 0).

| Split | Rule |
|---|---|
| Equal | `q = amount / n`, `r = amount % n`. Participants are sorted by memberId, and **r** of them get +1, starting at offset `expenseId[0] mod n`. That is deterministic and doesn't always charge the same person the extra paisa. |
| Exact | The amounts must sum to the total exactly, otherwise validation fails |
| Percentage | Basis points (an `Int`, summing to 10,000). Each person gets the floor of their share, and the remainder goes out by **largest remainder**, with ties broken by memberId. |
| Shares | Integer weights, using the same largest-remainder rule |
| Payers | One payer, or several with exact amounts that sum to the total |

- **Balance** = paid − owed, adjusted by settlements. It always sums to 0, and a property test checks that.
- **Simplified debts:** repeatedly pair the largest debtor with the largest creditor and pay the smaller of the two amounts, with ties broken by memberId. Each step zeroes at least one person, so it needs at most n−1 payments. **It is not guaranteed to be minimal**: the true minimum is NP-hard (it reduces to subset-sum partitioning), and the UI says so.

---

## 5. Merge and conflict rules (inside `project()`)

The total order is `(hlc.wallMs, hlc.counter, author, seq)`. Duplicates are removed by eventId before folding, so the result depends only on the **set** of events. That makes it idempotent and independent of arrival order by construction.

- **Edits:** last writer wins over the whole snapshot, by `(hlc, deviceId)`. An edit whose `base` is no longer the current head was concurrent with another edit, so it's flagged as a conflict. The losing version stays in the history with a "conflict" badge.
- **Delete beats edit:** an expense is deleted if any `ExpenseDeleted` exists that no `ExpenseRestored` names as its `base`. A concurrent edit can't undo a delete. Restoring is an explicit event. The restored content is the edit-LWW winner, including edits made concurrently with the delete.
- **Membership cutoffs:** events from a removed, left or revoked device with `seq > cutoff` are ignored. The rule uses sequence numbers rather than clocks, so it's deterministic even if a removed member backdates their clock.
- **Who may write:** pass 1 applies membership events in the total order. Each must come from a device that is active at that point, or a removed device within its cutoff. Pass 2 accepts other events from known devices within their cutoffs. Anything else is kept as rejected (A19), with a reason such as `UNKNOWN_AUTHOR` or `AUTHOR_REMOVED`.
- **Equivocation**, meaning the same `(author, seq)` with a different eventId: the pair is kept as **proof** in the `equivocation_proofs` table and relayed in every session. A phone with a proof leaves out that device's events from the lowest forked seq onwards. The genesis event is the only exception, because without it there is no group. Phones may hold different branches, but they agree once they hold the proof. Honest devices never equivocate, because restored phones get new IDs.
- **Concurrent rotations:** the first `SecretRotated` for an epoch in the total order wins; others are rejected as `STALE_EPOCH`.

**Hybrid logical clock (HLC) and wrong clocks.** `send: wall = max(now, last.wall)`, and the counter is bumped when `wall` doesn't advance. `receive: wall = max(now, last.wall, remote.wall)`.

- Acceptance **never** depends on the local clock. If it did, phones with different clocks would accept different events and diverge.
- A phone whose clock is behind still orders its new events after everything it has seen.
- A phone whose clock is far ahead wins concurrent-edit ties until the others' clocks catch up. This is a documented limitation, and the UI warns when it sees an HLC more than 5 minutes ahead of the local clock.
- The date shown for an expense is the date the user entered, not the HLC.

---

## 6. Sync protocol

### Discovery

- The phone broadcasts one legacy advert with nothing in it but flags and **service data** under the 128-bit service UUID: `flags(1) ‖ nonce(4) ‖ tag(4)`, where `tag = HMAC-SHA256(advKey(groupSecret, epoch), nonce)[0..4]`. That's 30 of the 31 bytes, so there's no scan response and no separate UUID list, and discovery doesn't rely on the phone merging a scan response. Scanners filter on the service-data UUID. The low 4 bits of `flags` are the advert version; the high 4 are reserved. `advKey = HKDF(secret, salt = groupId, info = "baraabar/advert/v1" ‖ epoch)`. A phone advertises with its newest epoch, matches on every epoch it holds, and a phone that is joining advertises the invite's group.
- The nonce is random and rotates every 5 minutes. **This needs no clock**, and the advert contains no name, group or device ID.
- A scanner checks the tag against every group and epoch it knows. A false match costs only a failed handshake.
- A phone in several groups cycles which group it advertises, every 15 seconds.

### Who connects

When both phones see each other, the one whose own advert bytes are smaller acts as central. If the expected central hasn't connected within 3 s plus up to 1 s of jitter, the other phone connects anyway; this covers one-way discovery and phones that can't advertise. A phone that receives a link knows which nearby peer it came from (the BLE address), so it doesn't connect back. If two links still form between the same pair, both sessions are harmless, because sync is idempotent and the store serialises their writes. After a successful sync, the engine leaves that peer alone for 60 s; **Sync now** skips the wait for one immediate sync with every relevant peer (A29).

### GATT

- One service with two characteristics: `RX` (write with response, central → peripheral) and `TX` (notify, peripheral → central).
- The central requests MTU 517 and requests high connection priority.
- Each side keeps exactly one GATT operation in flight, waiting for `onCharacteristicWrite` or `onNotificationSent` before sending the next.

### Framing

- Each frame is `kind(1) ‖ msgNo(2) ‖ idx(2) ‖ data`, sized to MTU − 3. The first frame of a message also carries `length(4) ‖ crc32(4)`.
- The reassembler checks consecutive indexes and message numbers, the declared length (at most 64 KB, checked before buffering) and the CRC. Any violation closes the link; the session fails cleanly and the next one resumes. CRC-32 catches accidental corruption; deliberate tampering is the AEAD's job.
- After the handshake, every message is AES-256-GCM. A failed tag aborts the session.

### Handshake

A signed ephemeral Diffie-Hellman exchange (SIGMA-I style), in `crypto/Handshake.kt`. The connecting phone is the initiator. Identities travel only inside encrypted messages.

```
I→R  HS1: ver ‖ ephI (P-256) ‖ nonceI
R→I  HS2: ver ‖ ephR ‖ nonceR ‖ AEAD_kR{ pubR, sigR(th1 ‖ pubR) }
I→R  HS3: AEAD_kI{ pubI, sigI(th2 ‖ pubI) }
th1    = SHA-256("baraabar/hs/v1" ‖ HS1 ‖ ephR ‖ nonceR);  th2 = SHA-256(th1 ‖ HS2 ciphertext);  th3 = SHA-256(th2 ‖ HS3)
kR, kI = HKDF-SHA256(ECDH, salt = nonceI ‖ nonceR, info = "baraabar/hs-keys/v1" ‖ th1)
keys   = HKDF-SHA256(ECDH, salt = nonceI ‖ nonceR, info = "baraabar/session/v1" ‖ th3) → I→R and R→I keys
```

Signatures carry role labels, so one side's signature can't be reflected back. After the handshake every message is AES-256-GCM with a per-direction key and a counter nonce starting at 1, so a replayed, reordered or dropped message fails the tag and ends the session. Forward secrecy comes from the ephemeral keys: a stolen device key doesn't decrypt past sessions. A phone that sees its own key on the other side ends the session.

### After the handshake

1. **HELLO** `{version, tokens, join?}`. A token is `HMAC(secret_epoch, "baraabar/group-token/v1" ‖ epoch ‖ role ‖ transcriptHash)[0..16]`, one per group and epoch held. It names no group, can't be replayed in another session, and the role stops a phone from echoing the peer's tokens back. A version mismatch ends the session.
2. **ACCEPT** `{groups}`. Each side accepts a group if a token matched **and** the peer's device is active in its own projection of the group, or if the peer is joining with a valid invite (below). The shared groups are the intersection of the two lists.
3. **SUMMARY** per group: `{author → (highest contiguous seq, that event's ID)}`. An invariant makes this exact: **each author's log is stored as a gapless prefix**. Event seq n is accepted only if seq n−1 is already held and `prev` matches it. When the IDs differ at one seq, the history is forked; that author is no longer exchanged in this session.
4. **EVIDENCE:** both sides send every equivocation proof they hold, plus their version of any forked head, so each ends up with a verifiable pair. The receiver checks both signatures before storing a proof.
5. **EVENTS:** each side sends everything the peer lacks for *every* author, which is how C's events reach A through B. Events are sent per author in ascending seq, across authors in HLC order. An event that introduces a device always has a lower HLC than that device's own events, so keys arrive before the events that need them. Batches are about 6 KB, with one unacknowledged batch per direction, and both directions run at once.
6. The receiver checks each event: decoding, group, signature against the author's key (from stored events or earlier in the same batch), genesis rules, device ID against key, chain (`prev`) and contiguous seq. It stores the valid prefix in **one transaction**, then replies **ACK** with its new heads. If an author is unknown, that author's chain stops for this session.
7. **SECRET:** if the peer's matched token was for an older epoch and the peer is still an active device, the newest secret is sent. The receiver checks it against the commitment in its own projection before storing it.
8. **DONE** per group, then **BYE**. Each side records `lastSynced[peerDevice]` and `peerSummary[peerDevice]`.

### Resuming and retries

- **Resume comes for free.** Every acknowledged batch is already durable, so after a drop the next session's SUMMARY carries the new high-water marks and transfer continues from there. The most a drop can cost is one batch.
- **Timeouts:** 10 s to connect, 5 s for service discovery, 5 s for the handshake, 10 s with no message received.
- **Retries** use per-peer exponential backoff: 1 s, then 2, 4 and so on up to 60 s, with ±20% jitter. GATT error 133 closes and recreates the client.

### Join, by QR code

1. A member's phone makes an invite: `baraabar:j?v=1&g=<groupId>&s=<secret>&e=<epoch>&f=<inviter deviceId>&i=<inviteId>[&m=<memberId>]`. It is **single-use and valid for 15 minutes** (A35), and the inviter's phone stores it. With `m`, the joining phone becomes a device of that existing member (someone added by name, a second phone, or a restored one); without it, the joiner becomes a new member.
2. The joiner stores the scanned invite as a pending join, advertises the group, and recognises the inviter's advert by the secret. Only a peer whose handshake identity equals `f` gets a join request, which defeats a man in the middle.
3. The joiner's HELLO carries `JOIN{inviteId, HMAC(secret, "baraabar/join/v1" ‖ role ‖ transcriptHash ‖ inviteId), name}`.
4. The inviter checks the MAC, marks the invite used (atomically), and writes `MemberAdded{new member, name, device, key}` or `DeviceLinked{m, device, key}`. Then the session syncs the whole history.
5. The joiner completes the join only when its own projection shows its device as active and the invite's secret matches the commitment for that epoch. Then it stores the secret and drops the pending join.

Showing the QR code in person is the confirmation step. There is no separate approval tap, because the code is single-use, short-lived, and only works with the inviter's own phone (A35).

### Rotating the secret after a removal

1. The phone that removes a member writes `MemberRemoved{cutoffs}`, then `SecretRotated{epoch+1, commitment}`. Cutoffs are what that phone holds from each of the member's devices.
2. The new secret spreads only through authenticated sessions, and only to devices that are active in the sender's projection.
3. The removed device can still read everything it already received, and still recognises old-epoch adverts. Honest phones don't accept it for the group, because it is no longer an active device, and they never send it the new secret.
4. The removed member's balance stays in the group, and the screen warns before removing someone whose balance isn't zero.

---

## 7. Cryptography and dependencies

| Need | Library | Why |
|---|---|---|
| Signatures, ECDH, AES-GCM, HMAC, SHA-256 | **Platform JCA** (Conscrypt/BoringSSL on Android, the JDK's providers in JVM tests) and **Android Keystore** | Already on the device, heavily reviewed, and gives hardware-backed keys. All of it sits in `:crypto`; nothing else calls a cipher directly. |
| HKDF (now) and **Argon2id** (backup passphrase, Phase 5) | **Bouncy Castle** `bcprov-jdk18on` 1.79, used only through its lightweight API in `:crypto` | Well reviewed. The platform has no HKDF or Argon2, and PBKDF2 is much weaker against GPU attacks on a passphrase. |
| Compose, Material 3, Navigation, Lifecycle, Room, CameraX | AndroidX | Required by the brief, or the standard first-party choice. CameraX feeds frames to the QR decoder. |
| Coroutines and kotlinx.serialization (protobuf) | JetBrains | Required by the brief, and gives a compact wire format |
| QR encode and decode | **ZXing core** 3.5.3 (pure Java, Apache 2.0) | Works offline and adds no permissions. ML Kit was rejected because it pulls in Google telemetry transport, which declares INTERNET. |
| Camera frames for the QR decoder | **CameraX** 1.4.1 (`camera-camera2`, `-lifecycle`, `-view`) | First-party, handles device quirks and lifecycle. Joining also works by pasting the invite text, so a phone without a camera can still join. |
| Tests | JUnit 5, kotest-property, kotlinx-coroutines-test, Robolectric (Room DAO tests), Turbine | Property tests and Flow tests |
| *Not used* | Hilt, Accompanist, SQLCipher, Nearby Connections | Manual dependency injection is easier to explain in an interview. Room data lives in app-private storage under file-based encryption, and group secrets are Keystore-wrapped. Nearby Connections is forbidden by the brief. |

**Backup file**, written and read through the Storage Access Framework, so no storage permission:

- Layout: `magic ‖ ver ‖ argon2 params ‖ salt ‖ nonce ‖ AES-256-GCM(payload)`, with the header used as additional authenticated data.
- Argon2id parameters: m = 32 MiB, t = 3, p = 1.
- The payload holds the raw events, group secrets for every epoch, and the member mapping. It does **not** hold the device key, so a restored phone gets a new device ID and links itself through the flow in §6.

---

## 8. Permissions

| Android version | Permissions |
|---|---|
| 12+ (API 31+) | `BLUETOOTH_SCAN` (`neverForLocation`), `BLUETOOTH_ADVERTISE`, `BLUETOOTH_CONNECT` |
| 8–11 (API 26–30) | `BLUETOOTH`, `BLUETOOTH_ADMIN`, and `ACCESS_FINE_LOCATION`, all with `maxSdkVersion=30`. The location toggle must also be on for scans to return results, and the app detects and explains this. |
| All versions | `CAMERA` (QR), `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_CONNECTED_DEVICE`, `POST_NOTIFICATIONS` (13+) |
| — | `INTERNET` is removed explicitly with `tools:node="remove"`, and CI checks for it |

If `isMultipleAdvertisementSupported` is false, the phone runs as central only and the UI explains that.

---

## 9. Key trade-offs

1. **Full recompute instead of incremental state:** it is simple and obviously deterministic. The cost is O(n log n) per change, which is fine at 5,000 events and would need snapshots at around 100k.
2. **Whole-snapshot LWW instead of per-field merge:** easy to explain, and the losing version stays visible. Two people fixing different fields at the same time means one fix is lost, but it's still shown in history.
3. **Seq-based cutoffs on removal:** deterministic, but an honest event the remover hadn't yet seen from the removed member is dropped.
4. **The group secret is in the QR, as specified:** a photo of the QR leaks the current secret, which lets someone recognise the group's adverts and know it's nearby. It doesn't make them a member: admission needs the inviter's phone to accept the single-use invite ID within 15 minutes, and sessions need an active device. Rotating the secret ends even the advert leak.
5. **Any member can add or remove members and edit any expense,** with no admin role. Everything is signed and shown in history, and the threat model calls out a dishonest member.
6. **Stop-and-wait GATT writes with response:** slower than write-without-response, but nothing is dropped silently. The estimate is about 5–8 KB/s, which puts 100 events of about 300 B each at roughly 4–6 s. That will be measured, not assumed.

---

## 9a. Threat model

**Assets:** the group's expense history and balances, membership, and the group secret. **Trusted:** each phone's own OS and Keystore, and the members themselves for what they sign (every change is signed and shown in history).

| Attacker | Can | Can't, and why | Tests |
|---|---|---|---|
| Passive radio listener | See that Baraabar phones are nearby, and the advert tags | Read anything, or link adverts to a group or a person: tags are keyed by the secret, nonces rotate, and sessions are encrypted | `HandshakeTest` (identity hiding is by construction) |
| Active man in the middle | Relay, drop, change or replay radio frames | Impersonate a phone (signed transcript), read or change messages (AES-GCM), replay a message or a whole session (counter nonces, fresh ephemeral keys), or join as the inviter (the joiner checks `f`) | `SecurityTest` tamper and replay cases, `SyncSessionTest` handshake cases |
| Stranger with the app | Connect and handshake | Learn group names or IDs (tokens only), get events or secrets, or write events (unknown author, not an active device) | `SecurityTest`: stranger, secret without membership |
| Someone who photographed a QR code | Recognise the group's adverts until the secret is rotated | Join after the invite is used or expired, or with any phone but the inviter's | `SecurityTest`: single use, expiry, inviter only, wrong secret |
| Removed member | Keep reading what they already had, and write events nobody will accept | Get new events or the new secret: honest phones accept only active devices, and their later events are cut off by seq | `SecurityTest`: removal and rotation, `MembershipTest` |
| Forger or corrupted storage | Insert altered bytes | Have them accepted: bad signatures, wrong IDs and broken chains are rejected at ingest; corrupt rows are skipped and counted | `EventStoreContract`, `GroupRepositoryTest` |
| Cloned or misbehaving device (equivocation) | Show different histories to different phones | Make phones disagree for long: the conflicting pair is kept and relayed, and everyone leaves out that device's events from the fork | `SyncSessionTest` fork cases, `MembershipTest` |
| Dishonest member | Add fake expenses, edit or delete others' expenses, remove members | Do it unseen or deniably: everything is signed, kept in history, and restorable | — (a social problem, not a crypto one; A2, A33) |

**Out of scope:** a compromised phone OS (root, malware) can sign as that device; physical attacks on the Keystore; denial of service by radio jamming or flooding (sessions fail and back off); traffic analysis of when people meet. Signatures are checked when events are stored, not on every read (A34), so someone who can write the app's private database directly is out of scope too.

---

## 10. Assumptions (changeable)

You approved these on 2026-12-26 as defaults. Each one says **where it lives in code**, so you can change it without hunting. Numeric limits are all in `domain/src/main/kotlin/com/baraabar/domain/policy/Policy.kt`. Change one there and the tests that depend on it fail loudly rather than drifting silently.

| # | Assumption | Effect if changed | Where |
|---|---|---|---|
| A1 | **Native Kotlin/Compose, not the Capacitor stack in `guideline.md`.** The guideline's CI workflow is kept. | Fundamental; see §0 | whole project |
| A2 | **No admin role.** Any member can invite, add or remove members, link or revoke devices, rename the group, and edit, delete or restore any expense or settlement. | Adding roles needs a `role` field on `MemberAdded` and an authorisation check in the projector | `Policy.anyMemberCanEditAnyExpense`; `GroupProjector` (`Membership`) |
| A3 | **The QR code contains the group secret,** as the brief says, plus a single-use invite ID (A35). Showing the code in person is the confirmation. | Leaving out the secret (sending it in the session instead) would stop a QR photo from revealing the group's adverts | `InviteCodec`, `GroupRepository.createInvite` |
| A4 | **Removal cuts off by sequence number:** a removed device's events after the `cutoff` seq are ignored, even if they were honest and late | Using a clock-based cutoff would let a removed member backdate events | `GroupProjector` (`Membership`) |
| A5 | **Whole-expense last-writer-wins** on concurrent edits, decided by `(HLC, deviceId)`. The loser is kept in history and flagged. | Per-field merge would keep more edits, but is harder to explain and test | `GroupProjector` |
| A6 | **A fast clock wins ties** until the others catch up. Acceptance never depends on the local clock. The UI warns at more than 5 min of skew. | Rejecting "future" events would make phones diverge, so don't | `Policy.clockSkewWarningMs` |
| A7 | **Equal-split remainder:** participants are sorted by memberId and the extra paise go out one each, starting at offset `expenseId[0] mod n`. Percentage and shares use the largest remainder, with ties broken in the same rotated order. | Any change must stay deterministic, or phones disagree | `Splitter.tieBreakOrder` |
| A8 | **Amount limits:** at most 10¹² minor units (₹10,00,00,00,000.00) per expense or settlement, share weights at most 1,000,000, and percentages in basis points (0.01%) | A higher limit needs overflow re-checks, because the code uses `Math.multiplyExact` | `Policy.maxAmountMinor`, `Policy.maxShareWeight` |
| A9 | **Amount input** accepts digits, one `.` as the decimal separator, and `,` or spaces as grouping. No signs, and no `,` as a decimal (European style). | Locale-aware parsing would come in the UI phase | `AmountParser` |
| A10 | **Display grouping** is Indian (`1,23,45,678.90`) for INR and groups of three for everything else | — | `AmountFormatter` |
| A11 | **Validation** uses the group's *final* member set. Removed members stay in the set (flagged inactive), so they keep their history and balance and can still appear in old and new expenses. | Validating against the set "at that time" would make validation depend on ordering | `GroupProjector` |
| A12 | **Sequence numbers are per (group, device),** so each group's summary is self-contained | A global per-device counter would leak activity in other groups | `LocalEventWriter` |
| A13 | **Text limits:** description up to 100 characters, note up to 1,000, group name up to 60, display name up to 40 | — | `Policy` |
| A14 | **Toolchain pinned** to a known-good set: AGP 8.7.3, Gradle 8.11.1, Kotlin 2.1.0, KSP 2.1.0-1.0.29, Room 2.6.1, compileSdk/targetSdk 35, JDK 17 bytecode. AGP 9 and Kotlin 2.5 exist (December 2026) but change the build DSL, so moving to them is a separate task. | Upgrading means editing `gradle/libs.versions.toml` and re-running the tests | `gradle/libs.versions.toml` |
| A15 | **App ID** is `com.baraabar.app`, packages are `com.baraabar.*`, and the display name is "Baraabar". Change these before the first install you care about, because Android treats a new app ID as a different app. | — | `app/build.gradle.kts` (Phase 3) |
| A16 | **No migrations before the first release.** Phase 4 moved the database to version 2 and drops version-1 data (unsigned debug data from Phases 1–3) with `fallbackToDestructiveMigrationFrom(1)`. After release, every change gets a real migration. | — | `BaraabarDatabase`, `data/schemas/` |
| A17 | **Device ID** is derived from the Keystore public key (§2). Tests use software keys from a seed through the same `LocalIdentity` interface. The Keystore code itself can't run under Robolectric and is checked on phones. | — | `AndroidKeystore`, `LocalIdentity` |
| A18 | **"Who owes whom" (unsimplified)** is built per expense: each member's position is paid − owed, and people who owe are matched to people who are owed in member-ID order. With one payer this means "each participant owes the payer their share". With several payers it differs from proportional allocation, but it never rounds, and it always agrees exactly with net balances. | Proportional allocation needs a second rounding step, and per-member totals can then be a paisa off | `Balances.pairwise` |
| A19 | **Invalid received events are kept and shown** in history as "rejected", with a reason. They never affect balances. | Hiding them would make tampering or bugs invisible | `GroupProjector`, `Change.Rejected` |
| A20 | **A deleted expense can't be edited from the UI; restore it first.** Projection still accepts an edit that was made concurrently with a delete, and keeps it as a version. | — | `GroupRepository.editExpense` |
| A21 | **Members can still be added by name,** as people without a phone in the group yet (A31). Their phone joins later as that member through an invite. | Requiring a phone for every member would block splitting with someone who isn't present | `GroupRepository.addMember` |
| A22 | **Delete wins over everything concurrent.** Every delete stays active until a restore names it. If two phones delete the same expense concurrently, it needs two restores; the UI's restore undoes the latest active one. An edit made while deleted is kept as a version and is what comes back on restore. | Letting one restore undo all deletes would let a restore silently override a delete it never saw | `GroupProjector.deleteExpense` / `restoreExpense` |
| A23 | **A phone syncs a group only if it holds the group's secret and the peer is an active device in its projection,** or the peer is joining with a valid invite. Tests join with `SimPhone.joinFrom`, which runs the real invite flow. | — | `SyncSession` (Accept) |
| A24 | **Forked histories are proven and left out.** Proofs are stored and relayed, and a proven device's events from the fork on are left out of every projection (§5). Neither phone's stored history is overwritten. | Excluding the device's *whole* history would also drop honest events from before the fork | `GroupProjector.project(forks)`, `projectGroup`, `EventIngestor` |
| A25 | **Sync status is per peer *device*;** showing it per member (through `GroupState.devices`) comes with the Phase 5 screens. "Not yet shared" counts this phone's own events that no peer held at its last completed sync, so it can only overestimate, never underestimate. | — | `GroupRepository.observeSyncStatus` |
| A26 | **Sessions are authenticated and encrypted** (§6, protocol version 2). Version-1 plaintext sessions from Phases 2–3 are no longer supported; a version mismatch ends the session. | — | `SyncSession`, `Handshake`, `SecureLink` |
| A27 | **Batches:** up to 64 events or about 6 KB per message, one unacknowledged batch per direction, and a 10 s receive timeout | Larger batches are faster over BLE but lose more on a drop. They're tuned in Phase 6 with real measurements. | `SyncConfig` |
| A28 | **Removed in Phase 4.** The debug "Offer all my groups" switch and the group-ID advert keys are gone. Joining is by invite only, and advert keys come from the group secret (§6). | — | — |
| A29 | **Engine timing:** 1 s tick, 3 s + 0–1 s fallback before the non-central phone connects, 60 s cooldown after a successful sync, backoff 1 s doubling to 60 s with ±20% jitter, at most 3 sessions at once, 15 s connect-and-setup timeout, and a peer counts as gone after 10 s unheard | Shorter cooldowns sync sooner but cost battery; tuned in Phase 6 with measurements | `CoordinatorConfig`, `BleTransport.PEER_EXPIRY_MS` |
| A30 | **Phase 3 runs only while the app is open,** and the debug screen keeps the screen on. Background sync through a foreground service is Phase 5. | — | `MainActivity` |
| A31 | **A member can exist without a device.** Added by name, they can be in expenses but can't write until a phone joins as them. | — | `EventPayload.MemberAdded`, `GroupRepository.addMember` |
| A32 | **Removal cutoffs come from the remover's phone:** for each of the member's devices, the highest seq it holds. Events the remover hadn't seen yet are dropped everywhere, even honest ones (trade-off 3). | Waiting for the removed member to sync first would let them delay their removal | `GroupRepository.removeMember` / `leaveGroup` |
| A33 | **Any active member device can add, remove, link, revoke and rotate,** and removing someone always rotates the secret. A removed member can be re-added and keeps their balance. | See A2 | `GroupProjector` (`Membership`), `GroupRepository.removeMember` |
| A34 | **Signatures are checked when an event is stored, not on every read.** Stored rows are still re-hashed and checked against their columns on read. | Re-verifying 5,000 signatures on every screen update would cost seconds | `StoredEventDecoder` |
| A35 | **Invites are single-use and expire after 15 minutes,** and only the inviting phone can admit with one. | A longer expiry is friendlier, but a leaked photo stays usable longer | `GroupRepository.INVITE_VALID_MS`, `GroupKeyring.useInvite` |

---

## 11. Phase plan

| Phase | Delivers | Tests |
|---|---|---|
| 1 | **Done.** `:domain`: Money, amount parsing and formatting, splits, balances, pairwise debts, simplification, HLC, event payloads and codec, and a deterministic projector. `:data`: a Room event log (local, append-only, hash-chained per device; signed from Phase 4) and a repository that exposes the projected state as a Flow. | Unit and property tests (balances sum to 0; splits sum to the amount; shuffled or duplicated events give the same state) |
| 2 | **Done.** Conflict rules (concurrent-edit detection; delete wins), the `:sync` module (`EventStore`, ingest validation, wire protocol, `SyncSession`, `Transport`/`Link`), and fakes: `InMemoryEventStore`, `InMemoryNetwork` with fault injection, `SimPhone`. Room implements the same store. | Shared store contract run against both stores; A–B–C relay; 40 random 3–4-phone histories with drops, concurrent edits and clocks a day off converge, with event counts checked; resume after a drop; 5,000 events from 20 authors; forked-history detection |
| 3 | **Built; phone check pending.** `FramedLink` (chunking with CRC), adverts and schedule, connection rule, backoff, `SyncCoordinator`; `:ble` (advertiser, scanner, GATT server and client, permission rules); `:app` with a debug sync screen; a CI check that no manifest requests INTERNET | Framing tests for every MTU and for loss, duplication, reordering and corruption; the coordinator in virtual time (one session per pair, relay, backoff, cooldown, Sync now, crash isolation); the manual phone checklist in `docs/MANUAL_TESTS.md` |
| 4 | **Built; phone check pending.** `:crypto` (primitives, SIGMA-I handshake), signed events, Keystore identity and secret wrapping, encrypted sessions with group tokens, QR invites (show, scan, paste), leave and remove with balance warning and cutoffs, secret rotation, equivocation proofs that are relayed and left out of projections | Handshake tamper and role cases; signature, genesis and device-key checks; stranger, non-member, removed member, replay, tampered message, wrong invite secret, invite reuse and expiry; fork convergence; store contract on Room |
| 5 | All screens, accessibility, the foreground service, backup and restore, and device linking | ViewModel tests, Compose UI tests, backup round trip |
| 6 | The 3-phone checklist, measurements on real phones, and the README (diagram, protocol, threat model, limitations) | — |
