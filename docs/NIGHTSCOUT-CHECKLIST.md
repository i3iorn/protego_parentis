# Nightscout device test checklist (#308)

The parser, URL checks, store and HTTP/fetch mapping have unit tests
(`NightscoutParserTest`, `NightscoutUrlTest`, `NightscoutStoreTest`,
`NightscoutClientTest`, `GlucoseSourceTest`, `GlucoseTickAndContextTest`).
Those tests prove the decision logic; they do not prove a real Nightscout
site works end-to-end from a phone with device-owner rules.

Run this checklist **once on a real, provisioned child phone** against a real
Nightscout site before relying on glucose rules with a child. Fill in the
result column and record the outcome in issue #308.

## What you need

- One real Android phone running Protego Parentis (debug or signed release
  build), enrolled as a **managed (child) device** with Device Owner.
- One Nightscout site you can administer, with:
  - a token that has the `readable` role (`nsauth` admin page → tokens);
  - access to `status.json` and `entries/sgv.json`.
- Rule categories set up on the child phone so you can see "low" / "high"
  rules block (or release) an app that is not on the safety allowlist (e.g.
  a game or browser).

## Steps

### 1. A reading appears and low/high rules switch within ~60 s

1. Open **Settings → Glucose / Nightscout** (the Nightscout setup screen).
2. Enter the site URL (`https://<your-site>.example.com`, no trailing path)
   and the `readable` token, then tap **Test**.
3. Confirm a reading (mg/dL or mmol/L converted display) appears and no
   error is shown.
4. Create two rules on the child phone:
   - `Glucose below 80` → Block a non-exempt app.
   - `Glucose above 200` → Block a non-exempt app.
   (Pick thresholds you can trigger by editing test values in Nightscout or
   by temporarily choosing numbers around a current real reading, e.g.
   below `<current - 10>` and above `<current + 10>`.)
5. In Nightscout, make the current SGV cross one threshold, or change the
   rule threshold so the current reading satisfies it. Note the clock time.
6. **Expect:** within ~60 seconds (one or two enforcement ticks plus fetch)
   the target app is suspended. Reset the threshold, **expect** it is
   released again on the next cycle.

Result: [ ] Pass  [ ] Fail — Notes / measured latency: ____________

### 2. "No reading for N minutes" (GlucoseStale) fires when offline

1. Add a rule `Glucose stale for 15 minutes` → Block the same non-exempt app.
   For a quicker test choose the smallest staleness interval the UI offers
   and note it: ____ minutes.
2. Put the child phone in **Airplane mode** (or switch off Wi-Fi *and* mobile
   data) so Nightscout cannot be reached, and note the time.
3. **Expect:** while the last reading is still fresh, the block rule does not
   apply for staleness. Once the reading is older than N minutes, the
   stale-rule block applies and the setup screen / dashboard shows the
   unreachable problem rather than wiping the last reading.
4. Turn connectivity back on. **Expect:** a fresh reading arrives within a
   few ticks and the stale rule stops applying.

Result: [ ] Pass  [ ] Fail — Notes: ____________

### 3. mmol/L site

1. Configure a Nightscout test site (or instance) reporting `units = mmol`
   (e.g. entries `sgv` in mmol/L or standard conversion — verify what your
   site publishes in `/api/v1/status.json` and `/api/v1/entries/sgv.json`).
2. Save the URL + `readable` token on the child phone and tap **Test**.
3. **Expect:** the units are read from `status.json` and shown/stored
   correctly; glucose thresholds in the rules are evaluated on the correct
   scale (a low-glucose rule for a known low reading fires, and a normal
   reading does not fire it).

Result: [ ] Pass  [ ] Fail — Notes: ____________

### 4. Revoking the token shows `NOT_ALLOWED` on the setup screen

1. In Nightscout admin, revoke (or disable) the token used by the child
   phone — or replace it with a token without the `readable` role.
2. On the child phone, tap **Test** on the Nightscout setup screen (or wait
   for the next background refresh and reopen the screen).
3. **Expect:** `NOT_ALLOWED` is shown (401/403 from Nightscout), not
   `NO_READINGS` and not an infinite spinner, and the previous reading is
   not overwritten with a fake value. Glucose rules with no fresh reading
   follow their documented fail-closed behaviour (stale rule may apply;
   below/above rules do not invent a number).

Result: [ ] Pass  [ ] Fail — Notes: ____________

## Recording the outcome

When all four pass on a real phone, comment on #308 with the date, device
model, Nightscout version and any discrepancies found. Only then close #308.
