# Data safety form — answers

Every question on Play's Data safety form, with the answer and the code it comes
from. Fill the form from this file rather than from memory: the form is a legal
declaration, Play cross-checks it against what the app actually does, and a
mismatch is one of the commonest reasons a release is pulled after it has shipped.

Re-check this file whenever a new `SyncMessageType` is added. A new message type
that carries something about a person is a change to this form.

---

## The one thing that shapes every answer

**We operate no server and receive nothing.** There is no account, no back end of
ours, and no analytics. Data goes from one phone in a family to another, encrypted
on the sending device before it leaves.

Play's form still counts phone-to-phone traffic as **"data shared"**, because it
leaves the device and passes through a relay we do not control
(`https://ntfy.sh` by default — `SyncConfigStore.DEFAULT_SERVER`, changeable by
the user to any server including their own). Answer honestly: it is transferred.
Then use the free-text and the encryption-in-transit answers to say that the relay
receives ciphertext only.

Do not be tempted to answer "no data shared" on the grounds that it is encrypted.
It is transferred, and the encryption is a mitigation, not an exemption.

---

## Data collection and sharing

| Question | Answer |
|---|---|
| Does your app collect or share any of the required user data types? | **Yes** |
| Is all of the user data collected by your app encrypted in transit? | **Yes** — AES-256-GCM, key derived by PBKDF2 (1 200 000 iterations) from a family passphrase; see `MessageCrypto`. Messages are also signed with a per-device ECDSA P-256 key generated in the hardware keystore (`MessageSignatures`, `DeviceIdentity`). |
| Do you provide a way for users to request that their data be deleted? | **Yes** — in-app. Leaving a family (`FamilyData.forget`) erases everything received from other phones; clearing the conversation removes messages; uninstalling removes everything local. There is no account, so there is nothing server-side to request. |

---

## Data types — declare exactly these

### Location → Approximate location, Precise location
- **Collected:** Yes. **Shared:** Yes.
- **Purpose:** App functionality.
- **Required or optional:** **Optional.** The whole location feature can be turned
  off (`Feature.LOCATION`), and with it off the device does not answer a request
  at all — see `SyncCoordinator.applyLocateRequest`.
- **Processed ephemerally:** No (a parent's phone keeps the single most recent
  position until it is replaced or the family is left).
- **Notes for the free text:** sent only in response to an explicit request from a
  parent phone, or when the young person raises an emergency. The young person is
  notified every time, and each request is written to the shared history both
  sides can read. No trail: one position is held, with no history behind it
  (`FamilyEventStore.recordLocation`). Place arrivals send a place *name* and no
  coordinates (`PLACE_TRANSITION`).

### Personal info → Other personal info
- **Collected:** Yes. **Shared:** Yes. **Purpose:** App functionality. **Optional.**
- Covers the device name the user chooses, and free-text reasons typed when asking
  for more time.

### Messages → Other in-app messages
- **Collected:** Yes. **Shared:** Yes. **Purpose:** App functionality. **Optional**
  (`Feature.CHAT`).
- Text and emoji only. The app has no mechanism to send a picture, file or
  attachment — see `ChatText`. Kept on each phone, most recent 200
  (`ChatStore.MAX_MESSAGES`), clearable by either side.

### App activity → Other actions
- **Collected:** Yes. **Shared:** Yes. **Purpose:** App functionality. **Required**
  (this is the app's core function).
- Screen time per app and per day, which rules applied, requests and answers.
  What leaves the device is a daily summary: today's total, remaining allowance,
  and the ten most-used apps with durations — no timestamps, no history
  (`DAILY_SUMMARY`).

### App activity → Installed apps
- **Collected:** Yes. **Shared:** Yes. **Purpose:** App functionality. **Required.**
- Package names and display labels of launchable apps on the managed phone.
  Sent to the family's other phones in answer to a parent's
  `APP_INVENTORY_REQUESTED` (`APP_INVENTORY`) and when a new app is noticed
  (`APP_INSTALLED`). No usage, icons or other device data travel with the list;
  it is encrypted in transit.

### Web browsing → Web browsing history
- **Collected:** Yes. **Shared:** Yes. **Purpose:** App functionality. **Optional**
  and **off by default** (`WebFilterStore.countVisits`).
- Domain names looked up today and a count for each. No paths, no times of day, no
  page contents. Resets daily and no history is kept on either side
  (`WEB_SUMMARY`).
- Declare this one even though it is off by default and coarse. It is the answer
  most likely to be checked against the app's behaviour, and under-declaring it is
  the worst mistake available on this form.

### Device or other IDs
- **Collected:** Yes. **Shared:** Yes. **Purpose:** App functionality. **Required.**
- A per-device public key and its fingerprint, generated by the app. Not an
  advertising ID, not the hardware ID, and not linked to anything outside the
  family.

### App info and performance → Diagnostics
- **Collected:** Yes. **Shared:** Yes. **Purpose:** App functionality. **Optional**
  (sent only in answer to a parent's explicit request).
- The app's content-free diagnostic log (`Diagnostics.raw`): event names, counts
  and durations, never what the child did. A parent's `DIAGNOSTICS_REQUESTED`
  makes the managed phone publish it as `DIAGNOSTICS_REPORT`
  (`SyncPublisher.publishDiagnosticsReport`); the parent phone caches the latest
  report per child (`RemoteDiagnosticsStore`). It is encrypted in transit like
  every other sync message.

## Message types behind these answers

Re-check this table whenever a `SyncMessageType` is added; it ties the answers
above to the actual sends.

| SyncMessageType | Data Safety declaration |
|---|---|
| `LOCATION_REPORT`, `SOS_RAISED` | Location → Approximate location, Precise location |
| `PLACE_TRANSITION` | Location → Approximate location (place name only, no coordinates) |
| `CHAT_MESSAGE` | Messages → Other in-app messages |
| `DAILY_SUMMARY` | App activity → Other actions |
| `APP_INVENTORY`, `APP_INSTALLED` | App activity → Installed apps |
| `WEB_SUMMARY` | Web browsing → Web browsing history |
| `DIAGNOSTICS_REPORT` | App info and performance → Diagnostics |

---

## Camera — declare the permission, not a data type

The app requests `CAMERA`, and there is no data type to declare for it.

Its only use is reading a family code off another phone's screen (`ScanQrActivity`).
Frames are decoded in memory and dropped: nothing is captured, written, uploaded or
kept, and there is no photo, no file and no gallery entry at any point. The
permission is requested when that screen opens rather than at install, so a family
who never scans a code is never asked.

Play's form covers *collection*, and nothing is collected — so no data type is
ticked for it. Say what it is for in the permissions section of the listing and in
any free text the form offers, because a camera permission with no visible reason
is exactly the kind of thing a reviewer stops on.

## Local network pairing — no data type either

Adding a phone to a family can happen over the local network (`LanPairing`,
`PairingWire`). Nothing is collected and nothing reaches any server, so no data
type is ticked.

Worth having the facts to hand if a reviewer asks, because "discovers other
devices on your network" reads alarmingly until it is described:

- The mDNS advertisement carries **no family data at all** — no topic, no server,
  no name. Only that a pairing is open, and only while the screen is.
- It stops after `PairingWire.OFFER_SECONDS` (120) or when the screen closes.
- The family token is sent phone-to-phone only after a person compares a code
  shown on both screens and agrees.
- The passphrase is never transmitted, here or anywhere.
- No permission beyond `INTERNET` is needed for this, and none was added for it.

## Glucose from Nightscout — health data read, not collected

Since 1.3.0 a parent can connect the managed phone to the family's own
Nightscout server so rules can react to blood glucose (`NightscoutActivity`,
`GlucoseSource`). The phone fetches the newest reading from that server and keeps
it on the phone; the reading is not sent to the other phones, to us, or anywhere
else. Google's form defines collection as transmitting data *off* the device, so
this is not declared as Health → collected.

Two things to re-check before each submission, since they would change that:
- whether anything that reveals a level leaves the phone (today only a rule's
  *name* can, if a parent names a rule after a level and it shows as active);
- whether Google's definition still treats data downloaded to and kept on the
  device as not collected.

The access token is stored sealed on the phone (`NightscoutStore`, `SecretVault`)
and sent only to the server the parent entered, over HTTPS.

## Do NOT declare

These are worth listing so nobody adds them by mistake — none is collected and
none is accessible to the app:

Name · Email address · Phone number · Address · Financial info · Photos ·
Videos · Audio · Files and docs · Calendar · Contacts · Call logs · SMS ·
Search history · Crash logs (stored only on the phone: redacted and encrypted,
never transmitted) · Advertising ID · Purchase history.

Crash details never leave the phone. An uncaught exception is reduced to
exception class names and app code locations (exception messages, arguments and
suppressed details are dropped), sealed with the Android Keystore and kept in the
app's private preferences only. The app has no crash-reporting endpoint or
diagnostics topic.

The app's own diagnostic log (`Diagnostics`) does leave the phone in one case:
when a parent explicitly requests it, it is sent to that parent phone over the
family sync as `DIAGNOSTICS_REPORT` (declared above as Diagnostics). It is
never sent to us or to an analytics service, and it is encrypted in transit; the
share sheet on the readings screen is a separate, user-initiated export.

---

## Adjacent declarations in the same part of the Console

- **Ads:** none. The app contains no advertising SDK.
- **In-app purchases:** none.
- **Account creation:** none — answer that the app does not allow account creation,
  which also removes the account-deletion URL requirement.
- **Government apps:** no.
- **Financial features:** none.
