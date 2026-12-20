#!/usr/bin/env python3
"""Monitor a protego_parentis family's sync topic from a computer.

The family topic carries end-to-end-encrypted envelopes (AES-256-GCM under a
key stretched from the family passphrase). This tool reads that traffic the
same way a phone does — poll the ntfy topic, reassemble fragments, open
envelopes — so a sync problem can be split from a computer:

  * no envelopes at all        -> nothing is publishing (check the phones)
  * envelopes that won't open  -> passphrase/topic mismatch on this tool
  * envelopes that open        -> phones and relay are healthy; the bug is
                                  downstream (admission/roster/rendering)

Without --passphrase it stays in metadata mode: one line per envelope with
time and size, and nothing decrypted. With a passphrase it shows message
type and sender name; field *values* stay hidden unless --show-fields is
given, and coordinates (lat/lon) stay hidden unless --show-coordinates is
given too. Secrets come from --*-file, the environment, or an interactive
password prompt; command-line secret flags are intentionally not accepted so
they cannot leak through shell history or process listings.

Signatures are NOT verified here — the split at the NUL separator is only
used to reach the readable body. Phones verify ECDSA signatures against the
roster; this tool is a monitor, not a family member.

Examples:
    python tools/sync_monitor.py --topic dementor-... --user protego \
        --password-file ~/.secrets/protego-ntfy.token --once
    python tools/sync_monitor.py ... --passphrase-file ~/family.pass \
        --follow
"""

import argparse
import base64
import hashlib
import json
import os
import socket
import sys
import time
import urllib.error
import urllib.request

DEFAULT_HOST = "ntfy.schrammel.dev"
PBKDF2_ITERATIONS = 1_200_000  # must match MessageCrypto.PBKDF2_ITERATIONS
ENVELOPE_VERSION = 1
NONCE_BYTES = 12
FRAGMENT_PREFIX = "F1:"
MAX_FRAGMENTS_PER_GROUP = 200
MAX_PENDING_GROUPS = 50
MAX_FRAGMENT_AGE_SECONDS = 300
MAX_GROUP_ID_CHARS = 128
COORDINATE_FIELDS = {"lat", "lon"}
MAX_REACH_ATTEMPTS = 3  # transient getaddrinfo failures retry before failing
RETRY_DELAY_SECONDS = 5


def authorization(user, password):
    """The Authorization header, or None for anonymous access.

    Same mapping: tk_ tokens are bearer, else Basic. With
    no credentials at all (the public ntfy.sh default) no header is sent.
    """
    if not password:
        return None
    if password.startswith("tk_"):
        return f"Bearer {password}"
    if not user:
        raise ValueError("--user is required with a non-token password")
    raw = f"{user}:{password}".encode("utf-8")
    return "Basic " + base64.b64encode(raw).decode("utf-8")


def fetch(host: str, topic: str, auth, since: str):
    """Open the request and return an iterator over parsed JSON lines.

    Opens the connection eagerly so DNS errors surface at call time,
    not when the iterator is first advanced.
    """
    url = f"https://{host}/{topic}/json?poll=1&since={since}"
    headers = {"Authorization": auth} if auth else {}
    request = urllib.request.Request(url, headers=headers)
    response = urllib.request.urlopen(request, timeout=30)

    def lines():
        try:
            for line in response:
                line = line.strip()
                if line:
                    yield json.loads(line)
        finally:
            response.close()

    return lines()


def fetch_with_retry(host: str, topic: str, auth, since: str):
    """fetch() with retries on transient DNS (getaddrinfo) failures.

    The host machine uses DNS-over-HTTPS; getaddrinfo can fail
    transiently. Retry MAX_REACH_ATTEMPTS times with
    RETRY_DELAY_SECONDS between attempts before giving up.
    """
    for attempt in range(1, MAX_REACH_ATTEMPTS + 1):
        try:
            return fetch(host, topic, auth, since)
        except urllib.error.URLError as error:
            if not isinstance(error.reason, socket.gaierror) \
                    or attempt >= MAX_REACH_ATTEMPTS:
                raise
            print(f"cannot reach {host}: {error.reason} "
                  f"(attempt {attempt}/{MAX_REACH_ATTEMPTS}, "
                  f"retrying in {RETRY_DELAY_SECONDS}s)",
                  file=sys.stderr)
            time.sleep(RETRY_DELAY_SECONDS)


def parse_fragment(wire: str):
    """One MessageFragments wire string -> (group, index, total, chunk) or None."""
    if not wire.startswith(FRAGMENT_PREFIX):
        return None
    parts = wire[len(FRAGMENT_PREFIX):].split(":", 3)
    if len(parts) != 4 or not parts[0]:
        return None
    try:
        index, total = int(parts[1]), int(parts[2])
    except ValueError:
        return None
    if len(parts[0]) > MAX_GROUP_ID_CHARS:
        return None
    if total <= 0 or total > MAX_FRAGMENTS_PER_GROUP \
            or not 0 <= index < total or not parts[3]:
        return None
    return parts[0], index, total, parts[3]


class FragmentAssembler:
    """Buffers F1 fragments until a group completes; mirrors the app's rules
    (a conflicting chunk poisons its group rather than winning), including the
    per-group fragment cap, pending-group cap and stale-group eviction."""

    def __init__(self, max_pending_groups=MAX_PENDING_GROUPS,
                 max_age_seconds=MAX_FRAGMENT_AGE_SECONDS, now=None):
        self._pending = {}  # group -> {"chunks": [...], "poisoned": bool, "started": float}
        self._max_pending_groups = max_pending_groups
        self._max_age_seconds = max_age_seconds
        self._now = now or time.monotonic

    def _evict_stale(self):
        cutoff = self._now() - self._max_age_seconds
        stale = [group for group, entry in self._pending.items()
                 if entry["started"] < cutoff]
        for group in stale:
            del self._pending[group]

    def accept(self, wire: str):
        fragment = parse_fragment(wire)
        if fragment is None:
            return wire
        self._evict_stale()
        group, index, total, chunk = fragment
        entry = self._pending.get(group)
        if entry is None:
            if len(self._pending) >= self._max_pending_groups:
                return None
            entry = {"chunks": [None] * total, "poisoned": False,
                     "started": self._now()}
            self._pending[group] = entry
        if len(entry["chunks"]) != total:
            del self._pending[group]
            return None
        if entry["poisoned"]:
            return None
        existing = entry["chunks"][index]
        if existing is not None and existing != chunk:
            entry["poisoned"] = True
            return None
        entry["chunks"][index] = chunk
        if any(part is None for part in entry["chunks"]):
            return None
        del self._pending[group]
        return "".join(entry["chunks"])

    def pending_groups(self) -> int:
        return len(self._pending)


def derive_key(passphrase: str, topic: str) -> bytes:
    """PBKDF2-HMAC-SHA256 exactly as MessageCrypto.deriveKey (salt = topic)."""
    if len(passphrase) < 12:
        raise ValueError("passphrase must be at least 12 characters")
    return hashlib.pbkdf2_hmac(
        "sha256", passphrase.encode("utf-8"), topic.encode("utf-8"),
        PBKDF2_ITERATIONS, dklen=32)


def open_envelope(key: bytes, envelope: str):
    """AES-256-GCM open of one sealed envelope; None on any failure
    (wrong key and tampering are indistinguishable, by design)."""
    try:
        from cryptography.hazmat.primitives.ciphers.aead import AESGCM
    except ImportError:
        raise RuntimeError(
            "decrypting needs the 'cryptography' package "
            "(pip install cryptography)") from None
    try:
        raw = base64.b64decode(envelope, validate=True)
    except Exception:
        return None
    if len(raw) <= 1 + NONCE_BYTES or raw[0] != ENVELOPE_VERSION:
        return None
    nonce, body = raw[1:1 + NONCE_BYTES], raw[1 + NONCE_BYTES:]
    try:
        return AESGCM(key).decrypt(nonce, body, None).decode("utf-8")
    except Exception:
        return None


def _unescape(value: str) -> str:
    out, index = [], 0
    while index < len(value):
        char = value[index]
        if char != "\\" or index == len(value) - 1:
            out.append(char)
            index += 1
            continue
        nxt = value[index + 1]
        out.append({"n": "\n", "t": "\t", "\\": "\\"}.get(nxt, nxt))
        index += 2
    return "".join(out)


def parse_message(plaintext: str):
    """The readable body after the signature separator, SyncCodec-style."""
    at = plaintext.find("\x00")
    if at <= 0:
        return None
    entries = {}
    for line in plaintext[at + 1:].split("\n"):
        if not line.strip() or "\t" not in line:
            continue
        name, value = line.split("\t", 1)
        entries[name] = _unescape(value)
    if not entries.get("id") or not entries.get("sender"):
        return None
    fields = {name[2:]: value for name, value in entries.items()
              if name.startswith("f.")}
    return {
        "id": entries["id"],
        "type": entries.get("type", "?"),
        "sender": entries["sender"],
        "senderName": entries.get("senderName", ""),
        "senderRole": entries.get("senderRole", ""),
        "sentAt": entries.get("sentAt", ""),
        "fields": fields,
    }


def visible_fields(message: dict, show_fields: bool, show_coordinates: bool):
    names = sorted(message["fields"])
    if not show_fields:
        return {name: "…" for name in names}
    return {
        name: (value if name not in COORDINATE_FIELDS or show_coordinates
               else "…")
        for name, value in sorted(message["fields"].items())
    }


class Monitor:
    """Counts what the topic did, so an empty or silent run says so."""

    def __init__(self, key, show_fields, show_coordinates, as_json):
        self.key = key
        self.show_fields = show_fields
        self.show_coordinates = show_coordinates
        self.as_json = as_json
        self.assembler = FragmentAssembler()
        self.seen = self.opened = self.fragments = 0

    def handle(self, wire: str, when: str) -> None:
        envelope = self.assembler.accept(wire)
        if envelope is None:
            self.fragments += 1
            return
        self.seen += 1
        self._show(envelope, when)

    def _show(self, envelope: str, when: str) -> None:
        message = None
        if self.key is not None:
            plaintext = open_envelope(self.key, envelope)
            message = parse_message(plaintext) if plaintext else None
        if message is not None:
            self.opened += 1
        record = {
            "time": when,
            "size": len(envelope),
            "opened": message is not None,
        }
        if message is not None:
            record.update({
                "type": message["type"],
                "senderName": message["senderName"],
                "fields": visible_fields(
                    message, self.show_fields, self.show_coordinates),
            })
        if self.as_json:
            print(json.dumps(record))
        elif message is not None:
            print(f"[{when}] {message['type']} from "
                  f"{message['senderName'] or message['sender']} "
                  f"fields={record['fields']}")
        else:
            print(f"[{when}] sealed envelope ({len(envelope)} chars)")

    def summary(self) -> str:
        head = (f"seen={self.seen} opened={self.opened} "
                f"fragments_buffered={self.fragments} "
                f"groups_incomplete={self.assembler.pending_groups()}")
        if self.key is not None and self.seen and not self.opened:
            head += (" — WARNING: nothing opened; passphrase/topic "
                     "mismatch is the likely cause")
        return head


def _secret(file_value, env_name, prompt):
    value = os.environ.get(env_name)
    if not value and file_value:
        with open(file_value, "r", encoding="utf-8") as handle:
            value = handle.read().strip()
    if not value and prompt:
        import getpass
        value = getpass.getpass(prompt)
    return value


def build_parser():
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    parser.add_argument("--topic", required=True, help="family sync topic")
    parser.add_argument("--user",
                        help="ntfy username (omit for anonymous/public topics)")
    parser.add_argument("--password-file",
                        help="file holding the ntfy password/token, or set "
                             "NTFY_PASSWORD (never pass it on the command line)")
    parser.add_argument("--passphrase-file",
                        help="file holding the family passphrase, or set "
                             "PROTEGO_PASSPHRASE (never pass it on the command line)")
    parser.add_argument("--host", default=DEFAULT_HOST)
    parser.add_argument("--since", default="7200", help="poll window, seconds")
    parser.add_argument("--once", action="store_true", help="poll once and exit")
    parser.add_argument("--follow", action="store_true", help="keep polling")
    parser.add_argument("--show-fields", action="store_true",
                        help="show field values (default: names only)")
    parser.add_argument("--show-coordinates", action="store_true",
                        help="also show lat/lon field values")
    parser.add_argument("--json", action="store_true",
                        help="one JSON object per envelope")
    return parser


def main() -> int:
    args = build_parser().parse_args()

    password = _secret(args.password_file,
                       "NTFY_PASSWORD",
                       "ntfy password/token: " if args.user else None)
    passphrase = _secret(args.passphrase_file,
                         "PROTEGO_PASSPHRASE", None)
    key = None
    if passphrase:
        try:
            key = derive_key(passphrase, args.topic)
        except ValueError as error:
            print(f"cannot derive key: {error}", file=sys.stderr)
            return 2
    monitor = Monitor(key, args.show_fields, args.show_coordinates, args.json)
    try:
        auth = authorization(args.user, password)
    except ValueError as error:
        print(str(error), file=sys.stderr)
        return 2
    print(f"topic: {args.topic} (decrypt={'on' if key else 'metadata only'})",
          file=sys.stderr)

    while True:
        try:
            for raw in fetch_with_retry(args.host, args.topic, auth, args.since):
                if raw.get("event") != "message":
                    continue
                when = time.strftime("%Y-%m-%d %H:%M:%S",
                                      time.localtime(raw.get("time", 0)))
                monitor.handle(raw.get("message", ""), when)
                if raw.get("id"):
                    args.since = raw["id"]
        except urllib.error.HTTPError as error:
            body = error.read().decode("utf-8", errors="replace")
            print(f"ntfy returned {error.code} for topic {args.topic}: {body[:200]}",
                  file=sys.stderr)
            if error.code == 401:
                print("401: credentials refused for this topic — check the ntfy user/token and its ACL on the topic name.",
                      file=sys.stderr)
            return 1
        except urllib.error.URLError as error:
            print(f"cannot reach {args.host}: {error.reason}", file=sys.stderr)
            return 1
        if args.once or not args.follow:
            print(monitor.summary(), file=sys.stderr)
            return 0
        time.sleep(30)


if __name__ == "__main__":
    sys.exit(main())
