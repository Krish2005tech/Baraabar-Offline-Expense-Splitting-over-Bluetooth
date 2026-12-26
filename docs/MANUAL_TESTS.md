# Manual tests on real phones

Emulators can't test Bluetooth, so these checks need real phones. Record the
results as written, including failures. Phase 6 turns the numbers into the
performance report.

## Phases 3–4: Bluetooth sync and joining with the debug screen

Phase 4 changed how a phone joins: by QR invite, not the old "Offer all my
groups" switch, which is gone. Sessions are now encrypted, so a Phase 3 build and
a Phase 4 build won't sync with each other; install the same build on every phone.
Installing Phase 4 over Phase 3 drops the old test data (A16).

### What you need

- 2 Android phones (a third for the relay test), Android 8.0 or newer, with Bluetooth LE.
  Different makes are best: BLE bugs are often vendor-specific.
- The debug APK: `./gradlew :app:assembleDebug` → `app/build/outputs/apk/debug/app-debug.apk`,
  or the `baraabar-debug-apk` artifact from the latest CI run.
- Install it with `adb install -r app-debug.apk`, or copy the file to the phone and open it.
- Wi-Fi and mobile data can stay on or off; the app never uses them. Turning both off
  (aeroplane mode, then Bluetooth back on) is the strictest check.

Keep the app open and in front during these tests (A30): background sync comes in Phase 5.

### 1. Permissions and readiness (each phone)

1. Open Baraabar. The **Bluetooth** card explains the permission it needs.
   - Android 12+: it asks for **Nearby devices** only, never location.
   - Android 8–11: it asks for **Location**, and says why.
2. Tap **Allow** and grant it. The card should change to **Ready**.
3. Turn Bluetooth off in quick settings and come back: the card should say
   Bluetooth is off and offer **Turn on Bluetooth**. Use that button.
4. Android 8–11 only: turn location services off; the card should say so.
   Turn them back on.
5. Deny the permission once (uninstall and reinstall to reset it): the card
   should stay on the explanation, and **App settings** should open the app's
   settings page.

Record the phone model, Android version, and anything that didn't match.

### 2. Two phones: first sync

1. **Phone A:** under **New group**, create a group (for example "Goa trip", your
   name "Asha"). Add a member "Ravi". Tap **Add 1 test expense**.
2. **Both phones:** switch on **Sync with nearby phones**. The engine status
   should show advertising **on**, scanning **on**, GATT server **open**.
   - If advertising shows an error such as "can't advertise", note it: that
     phone can only connect out (it should still work as long as the other phone
     can advertise).
3. **Phone A:** in the group's card, next to Ravi, tap **Invite their phone**.
   A QR code appears.
4. **Phone B:** under **Join a group**, tap **Scan invite QR**. The first time,
   it asks for the camera, and says why; allow it. Point it at A's code. The
   snackbar says the invite was accepted, and a "Joining group …" line appears.
   Close the QR on A with **Done**.
5. Within about 10 seconds:
   - **Nearby phones** on each phone lists the other one.
   - **Sync log** on both phones shows a session marked OK. One side says
     `→ out · central, MTU …` and the other `← in · peripheral, MTU …`.
   - **Phone B** now shows "Goa trip" with the same event and expense count as
     A, Ravi is marked "(you, 1 phone(s))", and the "Joining" line is gone.

Record: the MTU shown in the log line, and the time from scanning to the group
appearing on B.

### 3. Changes in both directions

1. **Phone B:** **Add 1 test expense**. **Phone A:** **Add 1 test expense**.
2. On either phone tap **Sync now**.
3. Both phones should show the same event count, the same expense count, and
   balances that add up: A's balance plus B's balance is 0.
4. The "Not yet shared" line should drop to 0 on both phones after the sync.

### 4. Speed: 100 events

1. **Phone A:** tap **Add 100**. Wait for "Added 100 test expenses in … ms".
2. Tap **Sync now**.
3. On **Phone B**, the newest log entry reads `got 100 events … NNNN ms … KB/s`.

Record: the duration, KB/s and MTU from that line, and the distance between the
phones. The target is 100 events in under 10 seconds. Repeat at about 1 m and about
5 m, and say which phone was central (`→ out`).

### 5. Interrupted transfer and resume

1. **Phone A:** **Add 100** again.
2. Tap **Sync now**, and **within a second** turn Bluetooth off on Phone B.
3. Phone A's log should show a FAILED session (disconnected or timeout). The
   app must not crash or freeze.
4. Turn Bluetooth back on on Phone B, and check that its engine switch is still on.
5. Tap **Sync now** on either phone. Both phones end with the same event count,
   and the second session's "got N events" is less than 100 if part arrived the
   first time.

### 6. Out of range and backoff

1. Carry Phone B out of range (another floor, or about 30 m away) while it has unsynced changes.
2. **Nearby phones** on A should drop B within about 10 seconds.
3. Come back. Without pressing anything, the phones should sync again within
   about a minute of being back in range (the 60 s cooldown, A29).

### 7. Three phones: relay (optional, needs 3 phones)

1. Join Phone C to the group: on A, tap **Invite new member**; on C, enter a
   name under **Join a group** and scan the code. C appears as a new member on both A and B after their next sync.
2. Turn off **Sync with nearby phones** on A.
3. Add an expense on C. Sync B with C (both engines on, **Sync now** on C).
4. Turn off C's engine. Turn A's back on, and **Sync now** on B.
5. A should now have C's expense, which arrived through B while A and C were never connected.

### 8. Security and membership (Phase 4)

Keep both engines on. After each change, tap **Sync now** and wait for the log.

1. **Invite used once.** On A, tap **Invite new member** and scan it with C
   (as in step 7), and let C join. Then, on a fourth phone, or on C after
   **Leave** and clearing the app's data, scan a photo of **the same** code. It must not
   join: the "Joining" line stays, and A's log shows the session without a new member.
   Tap **Cancel** on that line.
2. **Invite expires.** On A, show an invite and wait 16 minutes before scanning
   it with a new phone. It must not join.
3. **Paste instead of scan.** On A, show an invite and tap **Copy text**. Send the
   text to the joining phone any way you like (it's an offline test, so a
   USB cable or writing it down also works), paste it under **Or paste invite
   text**, and tap **Use pasted invite**. It should join like a scanned one.
   Also deny the camera permission once and check that the screen still explains it.
4. **Remove with balance warning.** On A, tap **Remove** next to C while C has
   a non-zero balance (add a test expense on C first). A dialog states C's balance
   and that it stays in the group; tap **Remove**. The group card on A shows
   "secret epoch 1" and C as "left".
5. **The new secret spreads, but not to C.** Sync A with B: B shows "secret
   epoch 1". Bring C near A and B with sync on: C's log shows no shared group (or
   no session at all), and C never shows epoch 1. Expenses added on C after the
   removal never appear on A or B.
6. **Leave.** On B, tap **Leave** (with a zero balance, there is no dialog).
   B's card says you're not a member any more, its test-expense buttons refuse,
   and A shows B as "left" after a sync.
7. **New identity after reinstall.** Note the "This phone" ID on a phone, then
   uninstall and reinstall the app (or clear its data). The ID is different, and
   the old groups are gone from that phone. That phone rejoins as the same person through
   **Invite their phone** for that member.

### What to send back

For each phone: model and Android version. For each step: pass/fail, plus the
exact log line for any failure. If a step fails, it helps to also have
`adb logcat -d > logcat.txt` from both phones, taken right after the failure.
Baraabar itself writes nothing to that log, but it contains Android's own system
messages, which can include device names, so look through it before sharing it.
