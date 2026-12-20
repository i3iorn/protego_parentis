"""Tests for tools/sync_monitor.py — fragments, wire decode, decrypt vector.

The decrypt vector is pinned: generated once from the MessageCrypto wire
definition (PBKDF2-HMAC-SHA256, 1_200_000 rounds, salt = topic; AES-256-GCM;
layout version|nonce12|ciphertext+tag, base64). If the app's crypto changes,
this vector must be regenerated from the new definition — a self-consistent
round-trip in the test would not catch salt/iteration drift.
"""

import os
import sys
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import sync_monitor

TOPIC = "dementor-0123456789abcdef0123456789abcdef"
PASSPHRASE = "correct horse battery staple family test"
# Plaintext body sealed below: type CHAT_MESSAGE, senderName "Mum's phone",
# f.text "Hello family" (signature segment is dummy bytes 01 02 03 04).
ENVELOPE = (
    "AQABAgMEBQYHCAkKC4dIh2z8So7OvhFNxt8iO6hIfdZreBRO97WdNUKvhcT+/Cshm"
    "My39F6jjrNIopofbg7GDj/UM6YbQSigOYMZBChyDpKxQQDcc2Ax/pyZC/fPLvfHh3jv"
    "8Op8oB3Am0ecV9T5/vs8M3Cg/QmH0mYf3DotLfDUhLYkwnfnP7FSkI9HBzvZToSS"
)


class AuthorizationTests(unittest.TestCase):
    def test_no_credentials_is_anonymous(self):
        self.assertIsNone(sync_monitor.authorization(None, None))
        self.assertIsNone(sync_monitor.authorization("protego", ""))

    def test_token_is_bearer_with_or_without_user(self):
        self.assertEqual(sync_monitor.authorization(None, "tk_abc"),
                         "Bearer tk_abc")
        self.assertEqual(sync_monitor.authorization("protego", "tk_abc"),
                         "Bearer tk_abc")

    def test_password_without_user_is_rejected(self):
        with self.assertRaises(ValueError):
            sync_monitor.authorization(None, "plain-password")


class FragmentTests(unittest.TestCase):
    def test_plain_envelope_passes_through(self):
        self.assertEqual(sync_monitor.FragmentAssembler().accept("abc123"), "abc123")
        self.assertIsNone(sync_monitor.parse_fragment("abc123"))

    def test_group_reassembles_out_of_order(self):
        assembler = sync_monitor.FragmentAssembler()
        self.assertIsNone(assembler.accept("F1:g1:1:2:cd"))
        self.assertEqual(assembler.accept("F1:g1:0:2:ab"), "abcd")
        self.assertEqual(assembler.pending_groups(), 0)

    def test_conflicting_chunk_poisons_group(self):
        assembler = sync_monitor.FragmentAssembler()
        self.assertIsNone(assembler.accept("F1:g1:0:2:ab"))
        self.assertIsNone(assembler.accept("F1:g1:0:2:XY"))
        self.assertIsNone(assembler.accept("F1:g1:1:2:cd"))

    def test_malformed_fragments_are_not_fragments(self):
        for wire in ("F1:", "F1:g:x:2:ab", "F1:g:0:0:ab", "F1:g:5:2:ab",
                     "F1:g:0:2:", "F1:g:0:1000000000:ab",
                     "F1:" + "g" * 129 + ":0:2:ab"):
            self.assertIsNone(sync_monitor.parse_fragment(wire), wire)

    def test_huge_total_allocates_nothing(self):
        assembler = sync_monitor.FragmentAssembler()
        # Malformed fragments pass through as plain wires (same as the app), but
        # must not create a pending group or allocate total slots.
        assembler.accept("F1:g:0:1000000000:x")
        self.assertEqual(assembler.pending_groups(), 0)

    def test_pending_groups_are_capped(self):
        assembler = sync_monitor.FragmentAssembler()
        for i in range(sync_monitor.MAX_PENDING_GROUPS + 10):
            assembler.accept(f"F1:g{i}:0:2:a")
        self.assertEqual(assembler.pending_groups(),
                         sync_monitor.MAX_PENDING_GROUPS)

    def test_stale_groups_are_evicted(self):
        now = [0.0]
        assembler = sync_monitor.FragmentAssembler(now=lambda: now[0])
        self.assertIsNone(assembler.accept("F1:old:0:2:a"))
        now[0] = sync_monitor.MAX_FRAGMENT_AGE_SECONDS + 1
        self.assertIsNone(assembler.accept("F1:fresh:0:2:b"))
        self.assertEqual(assembler.pending_groups(), 1)


class SecretTests(unittest.TestCase):
    def test_password_and_passphrase_flags_are_not_accepted(self):
        parser = sync_monitor.build_parser()
        for flag in ("--password", "--passphrase"):
            with self.assertRaises(SystemExit) as caught:
                parser.parse_args(["--topic", TOPIC, flag, "secret"])
            self.assertNotEqual(caught.exception.code, 0)

    def test_secret_prefers_env_over_file(self):
        with open("/tmp/sync-monitor-test-secret", "w", encoding="utf-8") as handle:
            handle.write("from-file")
        try:
            os.environ["NTFY_PASSWORD"] = "from-env"
            self.assertEqual(
                sync_monitor._secret("/tmp/sync-monitor-test-secret", "NTFY_PASSWORD", None),
                "from-env")
        finally:
            os.environ.pop("NTFY_PASSWORD", None)
            os.unlink("/tmp/sync-monitor-test-secret")


class DecryptTests(unittest.TestCase):
    def test_pinned_vector_opens(self):
        key = sync_monitor.derive_key(PASSPHRASE, TOPIC)
        plaintext = sync_monitor.open_envelope(key, ENVELOPE)
        self.assertIsNotNone(plaintext)
        message = sync_monitor.parse_message(plaintext)
        self.assertEqual(message["type"], "CHAT_MESSAGE")
        self.assertEqual(message["senderName"], "Mum's phone")
        self.assertEqual(message["fields"], {"text": "Hello family"})

    def test_wrong_passphrase_does_not_open(self):
        key = sync_monitor.derive_key("a different passphrase here", TOPIC)
        self.assertIsNone(sync_monitor.open_envelope(key, ENVELOPE))

    def test_short_passphrase_rejected(self):
        with self.assertRaises(ValueError):
            sync_monitor.derive_key("short", TOPIC)

    def test_garbage_envelope_does_not_open(self):
        key = sync_monitor.derive_key(PASSPHRASE, TOPIC)
        self.assertIsNone(sync_monitor.open_envelope(key, "not base64!!"))
        self.assertIsNone(sync_monitor.open_envelope(key, "aGVsbG8="))


class ParseAndRedactionTests(unittest.TestCase):
    def _message(self, fields):
        return {"fields": fields}

    def test_values_hidden_by_default(self):
        shown = sync_monitor.visible_fields(
            self._message({"text": "hi"}), False, False)
        self.assertEqual(shown, {"text": "…"})

    def test_coordinates_hidden_until_explicitly_shown(self):
        fields = {"lat": "59.33", "lon": "18.06", "text": "hi"}
        shown = sync_monitor.visible_fields(self._message(fields), True, False)
        self.assertEqual(shown["lat"], "…")
        self.assertEqual(shown["text"], "hi")
        shown = sync_monitor.visible_fields(self._message(fields), True, True)
        self.assertEqual(shown["lat"], "59.33")

    def test_unescaping_in_body(self):
        body = "id\tx\nsender\ty\nf.text\tline1\\nline2\\\\tab\\ttab\n"
        message = sync_monitor.parse_message("c2ln\x00" + body)
        self.assertEqual(message["fields"]["text"], "line1\nline2\\tab\ttab")

    def test_unsigned_plaintext_is_none(self):
        self.assertIsNone(sync_monitor.parse_message("id\tx\nsender\ty\n"))


if __name__ == "__main__":
    unittest.main()
