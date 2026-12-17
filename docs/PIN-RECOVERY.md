# PIN recovery — design

Two mechanisms for recovering a phone whose parent PIN was lost:

- **A. Parent-approved recovery** — the lost-PIN phone asks the family over sync;
  every parent device is notified and one (or, in a two-parent family, both)
  approves with their own PIN.
- **B. Break-glass recovery code** — a second secret generated at PIN setup,
  shown to the parent once, stored only as a salted PBKDF2 hash on the phone.

Both are additive: neither weakens the existing PIN, the lockout counters, or
the "only a parent may send a parent message" roster rule.

## Problem

The PIN is a purely local PBKDF2 hash (`PinLock`, prefs file `security`). Lose
it and every `ParentGatedActivity` is unreachable on that phone; sync settings,
rules editing and device administration are all behind it. The app cannot be
reinstalled (device owner), and reinstalling would not help — the data, and the
PIN with it, survives an update.

Before this design, the only escape was a side-loaded build with a wipe trigger
(branch `recovery/pin-reset-v181`, local only, never for release). That was a
developer tool, not a product answer; both mechanisms below replace it.

## Invariants (what no recovery path may break)

1. **Nothing on the relay can read, hold or reset the PIN.** The relay is
   untrusted. Recovery requests and approvals carry *no* PIN material and are
   signed like every other sync message.
2. **A child device cannot approve its own recovery.** Approval messages are
   parent-only, enforced by `RosterRules.expectedSender` the same way
   `REQUEST_DECIDED` and `DEVICE_VOUCHED` are — a child that obtained the
   passphrase can sign anything, and is refused.
3. **A compromised parent phone is not enough in a two-parent family.**
   Approval needs a quorum (see below), so one stolen parent handset cannot
   silently rewrite the managed phone's gate.
4. **Recovery is never silent.** It is audit-recorded (shared log), recorded in
   the diagnostics log (event name only), and shown on the managed phone.
5. **Approval is bound, single-use and expiring.** A captured approval cannot
   be replayed for a different request or a second reset; `ReplayGuard`
   already covers replay of the message itself, binding covers misuse of a
   legitimately captured one.
6. **The break-glass code is a hash, shown once.** It is never stored
   reversible, never leaves the phone where it was generated, and its
   verification has its own, harsher backoff.

---

## A. Parent-approved recovery

### Message types (core-sync, `SyncMessageType`)

Two new entries, parent-approved-recovery-shaped like the existing request
negotiation (`REQUEST_RAISED` / `REQUEST_DECIDED`):

- `PIN_RECOVERY_REQUESTED` — child → parents. Fields:
  - `nonce` — 128-bit random, hex. The single-use handle the whole exchange
    hangs on.
  - `requestedAt` — epoch millis, informational.
  Nothing else. No reason text, no free-form fields: a recovery request
  carries a decision handle, not prose (same discipline as
  `DiagnosticLogFormat` — content-free logs stay content-free).

- `PIN_RECOVERY_APPROVED` — parent → everyone. Fields:
  - `nonce` — must match a still-open request from the claimed child device.
  - `targetDevice` — device id of the phone being recovered.

  The approving device needs no field of its own: the message's `sender` —
  the fingerprint of the key it signed with, already roster-checked — is the
  approver, and the quorum collector groups by exactly that.

No `PIN_RECOVERY_DENIED` and no `PIN_RECOVERY_CANCELLED`: an unanswered
request expires on its own, and "no parent acted" needs no message type. A
request that was a mistake is simply allowed to lapse — the phone that raised
it may withdraw locally, which needs no broadcast either.

### Roster rules (core-sync, `RosterRules`)

- `PIN_RECOVERY_REQUESTED -> SyncRole.CHILD` — the same authority as
  `REQUEST_RAISED`.
- `PIN_RECOVERY_APPROVED -> SyncRole.PARENT` — the same authority as
  `REQUEST_DECIDED`. This is invariant 2; it lives in the one place every
  other role check lives, so it cannot be forgotten at a call site.

### Handler (app-child, new `PinRecoveryHandler`)

Child side (`applyRequested` never — child *raises*):

- `rememberApproval(message)`: sender must be a rostered parent; `nonce` must
  match an open request this device raised; `approverDevice` must equal
  `sender`. On match, record the approval and run the quorum check.

Parent side (`rememberRequest`):

- Validate sender is a rostered child; store the request in a small
  `PinRecoveryStore` (below) keyed by child device id, one open request per
  child — a second request for the same child replaces the first (its nonce
  supersedes; a captured old approval then fails the nonce check, which is
  the intended behaviour).
- Surface it in the **parent inbox** (the existing
  `InboxActivity`/request-card machinery, not a new screen): a
  high-visibility card — "Managed phone lost its PIN — approve with your PIN
  to let its parent set a new one" — with an explicit Approve action that
  opens `PinActivity` in verify mode. Approval is only recorded after the
  entering parent's own PIN verifies. **The notification is not silently
  tappable into approval**; the PIN re-entry is the human factor, invariant
  to social engineering of the child ("mum, just tap approve").

Quorum:

- Quorum size = number of rostered parents, capped: **1 parent family → 1,
  2+ parent families → 2**. Cap, not "all": a three-parent family should not
  need everyone awake to un-brick a phone. Constant in `core-model`'s
  `Defaults` (`PIN_RECOVERY_QUORUM_MAX = 2`) — no bare numbers in code.
- On the child side, approvals are grouped by `approverDevice`; two
  approvals from the same device count once.

Expiry:

- An open request expires after `PIN_RECOVERY_REQUEST_TTL` (Defaults,
  24 h). After expiry the phone may raise a fresh one (new nonce). TTL is a
  constant, not a preference: a persisted preference would have to be
  classified in `RulesInventoryTest`, and recovery timing is not a rule a
  parent should tune.

On quorum reached (child side):

1. `PinLock.clear()` — the non-verifying wipe added on the recovery branch,
   moved onto `v1.9.0-dev` for this purpose (see §C).
2. `PinAttempts` counters reset (the phone is not "under attack"; leaving a
   lockout running after a legitimate reset would lock the parent out of
   the reset itself).
3. Audit: `PIN_RECOVERY_APPROVED` (new `AuditAction`, `ValueKind.TOKEN`,
   subject = approver device id, actor `PARENT`) on the child's shared log.
4. Diagnostics: `PIN_RECOVERY_RESET` event (name only — the diagnostic log
   records what the app did, and no device id or nonce).
5. `ParentSession.lock()` — if a session was somehow open, close it; the next
   gate entry goes to `PinActivity`, which now sees `!isSet` and starts the
   ordinary CHOOSE_NEW flow. The parent standing at the managed phone sets
   the new PIN; the screen already carries the "this is not yours to
   choose" warning for exactly this moment.

### Edge cases

- **Offline parents:** nothing happens until they come online; the relay
  keeps messages, and the request TTL gives the window. If the TTL lapses
  unnoticed, the child phone re-requests on its next sync poll — bounded,
  one request per TTL, not a loop.
- **Sync is down too** (the situation the v1.8.1 phone was in): mechanism A
  is unavailable by definition; mechanism B is the escape hatch, which is
  why both exist.
- **Request while a recovery is in flight on the parent side:** approvals
  bind to the nonce; an approval arriving for a superseded nonce is dropped
  and never counts.
- **Single-parent family:** quorum 1. The security property delivered is
  "a second physical device holding the family identity and the parent's
  PIN" — weaker than two-parent, honest about it, and still strictly better
  than the side-loaded recovery build (which required a PC and adb).
- **Child re-enrols / device revoked after request:** the handler refuses
  approvals whose `targetDevice` is no longer on the roster.

---

## B. Break-glass recovery code

### Crypto (security module, new `RecoveryCode`)

- Generated once, in `PinActivity`'s CHOOSE_NEW confirm step, when the first
  PIN is set (`!wasSet` before `setNewPin`).
- Format: **16 chars from the Crockford base-32 alphabet (no I/L/O/U),
  grouped 4-4-4-4** for reading aloud. ~80 bits — not brute-forceable at
  PBKDF2 cost, and typing- and transcription-friendly. Grouping and length
  are constants in `Defaults` (`RECOVERY_CODE_LENGTH = 16`,
  `RECOVERY_CODE_GROUP = 4`).
- Storage, in the existing `security` prefs file beside the PIN keys:
  - `recovery_salt`, `recovery_hash` — PBKDF2-HmacSHA256, **500 000
    iterations** (`RecoveryCode.ITERATIONS`): the code is long and typed at
    most a handful of times in the app's life, so the hash can afford to be
    far more expensive than the PIN's 150 000.
  - Written through `PinCredentials` in the same `commit = true` edit as the
    PIN set, so the two secrets are never half-present.
- Shown **once**, on a dedicated full-screen dialog: the code, a copy
  button, and explicit "this cannot be shown again" copy. FLAG_SECURE on
  (already the rule for PIN screens). Recovery-of-the-code is impossible by
  design; losing both PIN and code means mechanism A.

### Verification path

- `PinActivity` gains a third entry mode, reached from the UNLOCK step by a
  **"Recover with code"** affordance (below the input, not competing with
  it). Entering the code in that mode runs
  `RecoveryCode.verify(code)` — own backoff namespace, below.
- On success: same outcome as a verified PIN — `recordSuccess` on the
  recovery backoff, session unlocks, and the UNLOCK flow continues. It does
  **not** auto-open PIN change: unlocking with the break-glass code lands on
  the normal session, where the parent can change the PIN at leisure. One
  secret unlocking the gate is the contract; changing the gate's secret
  still goes through the ordinary verified CHANGE flow (invariant: the code
  must never be able to *become* the PIN).
- Changing the recovery code requires the current PIN. The PIN CHANGE flow's
  `CHOOSE_NEW` step offers an optional second field for a new 16-character
  code; leaving it blank keeps the existing code. A supplied replacement is
  written in the same synchronous edit as the new PIN and shown once.
- **Removing the code is not possible** while a PIN exists. The break-glass
  is a property of the phone, not a setting to be talked out of.
  (`TAMPER_PROTECTION_CHANGED`-style audit entry
  `RECOVERY_CODE_CHANGED` covers rotation; there is no "cleared" action.)

### Backoff

`RecoveryCode` verification failures feed a dedicated counter in the
existing `pin_attempts` file namespace — new keys
`recovery_consecutive_failures`, `recovery_last_failure_elapsed`, and
`recovery_boot_marker`, sharing the boot-marker logic. Backoff schedule
steeper than the PIN's: `RECOVERY_BACKOFF_FREE_ATTEMPTS` (3) free failures,
then 15-minute lockouts doubling to a 24 h ceiling
(`RECOVERY_BACKOFF_BASE_MINUTES = 15`, `RECOVERY_BACKOFF_MAX_MINUTES = 1440`
in `Defaults`). Separate from the PIN backoff so a curious child brute-forcing
the recovery field does not lock the parent out of the PIN they still
remember, and vice versa.

A success clears only the recovery counter; the PIN counter is untouched,
and the code is **not consumed** by a successful verify (it is a standing
capability, not a one-time token — losing a second phone should not require
generating a third secret).

### Audit / diagnostics

- `AuditAction.RECOVERY_CODE_USED` (`ValueKind.NONE`, actor `PARENT`) — recorded
  on successful break-glass unlock, visible in the shared log.
- `AuditAction.RECOVERY_CODE_CHANGED` (rotation, as above).
- `DiagnosticEvent.RECOVERY_UNLOCKED`, `DiagnosticEvent.RECOVERY_ATTEMPT_FAILED`,
  and `DiagnosticEvent.PIN_RECOVERY_RESET` — event names and counts only, per
  the diagnostic log's shape contract.

### UX summary (both mechanisms)

- Parent phone: recovery request arrives as an inbox card → Approve → PIN
  re-entry → approval published. Existing request-inbox patterns, no new
  screen.
- Managed phone: the request-raising is automatic the first time a gate
  detects repeated failures with sync configured (or a "Lost the PIN?"
  affordance on the PIN screen that raises the request and shows "parents
  have been notified"). The child is told plainly what happened — recovery
  is visible by design (invariant 4).
- Parent's own phone that lost *its* PIN: mechanisms work identically — the
  phone raises the request; other parents approve. A one-parent family
  locked out of the parent handset needs mechanism B.

---

## C. Implementation status

Both mechanisms are implemented on the dev line:

1. `PinLock.clear()` (non-verifying wipe) + `PinAttempts` reset are the shared
   primitives; the recovery branches' `resetPin` intent extra stays out of
   release builds.
2. Mechanism B: `RecoveryCode` (PBKDF2, own backoff via `RecoveryAttempts`),
   `PinActivity` recovery mode, `PinCredentials` atomic PIN+code write,
   audit/diagnostics entries, strings. The default PIN change keeps the
   existing code; an optional replacement field rotates it.
3. Mechanism A: `SyncMessageType` entries, `RosterRules`, `PinRecoveryHandler`,
   `PinRecoveryStore` (one open request per child device), parent inbox cards,
   quorum, TTL, `ParentSession.lock()` on quorum reset.
4. Each change carries the version bump on the dev line; release tag discipline
   is unchanged.

## Data the build will make us classify

- The `security` prefs file is **not** a rule store — `RulesInventoryTest`
  inventories `LocalPolicyStore`, `ScheduleStore`, `ContextRuleStore`,
  `WebFilterStore`, `AutoApprovalStore`, `GoalStore`, `NightscoutStore`,
  etc. The new recovery keys (`recovery_salt`, `recovery_hash`,
  recovery backoff keys) and `PinRecoveryStore` therefore do not trip the
  inventory build check; if the recovery *request* store is modelled as a
  rule-shaped store it must be added to `RulesInventoryTest` and rendered
  in `docs/RULES-INVENTORY.md` — the design deliberately models it as a
  security-state store, not a rule store, so it stays out.

## Testing plan

- `RecoveryCodeTest` (JVM): generate/verify round-trip, wrong code, backoff
  schedule, code-not-consumed-on-success, alphabet has no ambiguous glyphs.
- `PinRecoveryHandlerTest` (JVM, `FakeDevicePolicyPort`-style fakes):
  nonce binding, single-use, quorum grouping by approver, superseded nonce
  refused, expired request refused, child-sender approval refused,
  non-roster target refused, clear+audit ordering.
- `RosterRulesTest`: `expectedSender` for the two new types.
- Robolectric `PinActivityTest`: break-glass entry mode, code success
  unlocks, failure backoff toast, recovery code shown-once dialog.
- `MessageRouterTest`: new types routed to the handler in both role
  switch arms; unhandled list unchanged.
- The existing invariant tests (diagnostic log shape, audit format) must
  pass unchanged with the new event/action entries.

## Open questions for implementation

- Where exactly the "Lost the PIN?" affordance lives on `PinActivity`
  (below the input vs. a small caption link) — visual, decide at build.
- Whether the parent inbox card should badge/persist after approval for a
  grace period, or vanish once quorum is reached (lean: vanish; the audit
  log already tells the story).
- Swedish translation strings for every new user-visible string (build
  fails on a missing translation — plan them in the same PR).
