"""The signed list of servers. The keys here are for tests only, and check-push-remote refuses them."""

import contextlib
import hashlib
import io
import json
import re
import stat
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import catalog
from common import canonical, encode, new_keys
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey

HERE = Path(__file__).parent
TOOL = HERE.parent / "tools/check-push-remote"
APP = HERE.parent / "app/src/main/res/raw/push_remote.json"
# PushCatalogTest.kt opens the same files.
SAMPLES = HERE.parent / "app/src/test/resources/push-catalog"
PASSWORD = "correct horse battery"
EMPTY = dict(watchers=[], gateways=[])


def test_key(name):
    """Everybody can calculate these keys. PushCatalogTest.kt does the same."""
    seed = hashlib.sha256(f"echo test catalog key, never ship: {name}".encode()).digest()
    return Ed25519PrivateKey.from_private_bytes(seed)


test_key.__test__ = False
PRIMARY, BACKUP, NEXT = (test_key(name) for name in ("primary", "backup", "next"))


def public(key):
    return encode(catalog.raw(key.public_key()))


def samples():
    servers = json.loads((SAMPLES / "servers.json").read_bytes())
    return {
        "primary-max.signed": catalog.sign(PRIMARY, 999999999999, servers),
        "backup-1.signed": catalog.sign(BACKUP, 1, servers),
        "backup-2-empty.signed": catalog.sign(BACKUP, 2, EMPTY, empty=True),
    }


class CatalogTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.servers = dict(
            watchers=[new_keys("watcher", name)["public"] for name in ("Alpha", 'A "b" \\ c/d')],
            gateways=[new_keys("gateway", name)["public"] for name in ("Бета 👋", "Gamma")],
        )

    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.folder = Path(folder.name)

    def run_tool(self, *args, passwords=()):
        output = io.StringIO()
        with (
            contextlib.redirect_stdout(output),
            contextlib.redirect_stderr(output),
            patch("getpass.getpass", side_effect=list(passwords)),
        ):
            try:
                catalog.main([str(arg) for arg in args])
            except SystemExit as e:
                return output.getvalue(), str(e.code)
        return output.getvalue(), None

    def make_key(self, name="primary"):
        path = self.folder / f"{name}.catalog-key"
        output, failure = self.run_tool("key", path, passwords=[PASSWORD, PASSWORD])
        self.assertIsNone(failure)
        return path, output

    def test_key_is_encrypted_and_never_replaced(self):
        path, output = self.make_key()
        opened = Path(f"{path}.public")
        self.assertEqual(stat.S_IMODE(path.stat().st_mode), 0o600)
        data = path.read_bytes()
        private = catalog.unlock_key(data, PASSWORD)
        self.assertEqual(opened.read_text().strip(), public(private))
        self.assertIn(public(private), output)
        secret = private.private_bytes_raw()
        for text in (data, opened.read_bytes(), output.encode()):
            for form in (secret, encode(secret).encode(), secret.hex().encode()):
                self.assertNotIn(form, text)
            self.assertNotIn(PASSWORD.encode(), text)
        with self.assertRaisesRegex(catalog.Refused, "Wrong password"):
            catalog.unlock_key(data, PASSWORD + " ")
        with self.assertRaisesRegex(catalog.Refused, "Wrong password or damaged"):
            other = json.loads(data) | {"public": public(PRIMARY)}
            catalog.unlock_key(canonical(other), PASSWORD)

        for kept, removed in ((path, opened), (opened, path)):
            before = kept.read_bytes()
            copy = removed.read_bytes()
            removed.unlink()
            output, failure = self.run_tool("key", path, passwords=[PASSWORD, PASSWORD])
            self.assertIn("already exists", failure)
            self.assertEqual(kept.read_bytes(), before)
            self.assertFalse(removed.exists())
            removed.write_bytes(copy)

    def test_key_needs_a_name_for_gitignore_and_a_good_password(self):
        self.assertIn(f"*{catalog.SUFFIX}", (HERE.parent / ".gitignore").read_text().split())
        good = self.folder / "a.catalog-key"
        for path, passwords, problem in (
            (self.folder / "a.key", [], "must end with"),
            (good, ["short", "short"], "at least 12"),
            (good, [PASSWORD, PASSWORD + "x"], "different"),
        ):
            output, failure = self.run_tool("key", path, passwords=passwords)
            self.assertIn(problem, failure)
        self.assertEqual(list(self.folder.iterdir()), [])

    def test_password_is_never_read_from_a_pipe(self):
        path = self.folder / "a.catalog-key"
        result = subprocess.run(
            [sys.executable, HERE / "catalog.py", "key", path],
            input=f"{PASSWORD}\n{PASSWORD}\n",
            capture_output=True,
            text=True,
            start_new_session=True,  # no terminal
        )
        self.assertEqual(result.returncode, 1)
        self.assertIn("only be typed in a terminal", result.stderr)
        self.assertFalse(path.exists())

    def test_sign_and_verify(self):
        path, _ = self.make_key()
        backup, _ = self.make_key("backup")
        source, out = self.folder / "list.json", self.folder / "list.signed"
        source.write_text(json.dumps(self.servers, indent=2))
        output, failure = self.run_tool(
            "sign", path, source, out, "--version", 7, passwords=[PASSWORD]
        )
        self.assertIsNone(failure)
        self.assertIn("Version 7\nWatchers: Alpha, ", output)
        keys = ["--key", f"{path}.public", "--key", f"{backup}.public"]
        output, failure = self.run_tool("verify", out, *keys)
        self.assertIsNone(failure)
        self.assertIn("Signed with the primary key\nVersion 7", output)
        app = self.folder / "push_remote.json"
        pair = [Path(f"{name}.public").read_text().strip() for name in (backup, path)]
        app.write_text(json.dumps(dict(addresses=[], keys=pair)))
        output, failure = self.run_tool("verify", out, "--app", app)
        self.assertIn("Signed with the backup key\nVersion 7", output)
        output, failure = self.run_tool("verify", out, *keys[2:])
        self.assertIn("not among the given ones", failure)

        before = out.read_bytes()
        output, failure = self.run_tool("sign", path, source, out, "--version", 8)
        self.assertIn("already exists", failure)
        self.assertEqual(out.read_bytes(), before)
        output, failure = self.run_tool(
            "sign", path, source, self.folder / "new", "--version", 8, passwords=["wrong"]
        )
        self.assertIn("Wrong password", failure)
        self.assertFalse((self.folder / "new").exists())

    def test_only_a_correct_list_is_signed(self):
        source, out = self.folder / "list.json", self.folder / "list.signed"
        path, _ = self.make_key()
        watcher, gateway = self.servers["watchers"][0], self.servers["gateways"][0]

        def failure(text, *options, version=1):
            source.write_text(text if isinstance(text, str) else json.dumps(text))
            _, problem = self.run_tool("sign", path, source, out, "--version", version, *options)
            self.assertFalse(out.exists())
            return problem

        def servers(w=None, g=None, **more):
            return dict(watchers=[watcher | (w or {})], gateways=[gateway | (g or {})]) | more

        # An empty list needs a flag, and the flag needs an empty list.
        self.assertIn("needs both", failure(EMPTY))
        self.assertIn("not empty", failure(servers(), "--empty"))
        self.assertIn("needs both", failure(servers(gateways=[])))
        for text in ("", "[]", "{}", servers(extra=[]), servers(watchers={})):
            self.assertIsNotNone(failure(text))
        same = json.dumps(servers()).replace('"watchers"', '"gateways": [], "watchers"')
        self.assertIn("same field twice", failure(same))
        self.assertIn("different operators", failure(servers(dict(operator="бета 👋"))))
        self.assertIn("Rejected operator name", failure(servers(dict(operator="Alpha "))))
        self.assertIn("unexpected fields", failure(servers(dict(vapid=gateway["vapid"]))))
        self.assertIn("same id twice", failure(servers(watchers=[watcher, watcher])))
        self.assertIn("more than 64", failure(servers(watchers=[watcher] * 65)))
        vapid = encode(b"\4" + bytes(64))
        for wrong in (dict(id="0" * 32), dict(key=gateway["key"]), dict(key=5)):
            self.assertIn("wrong key or id", failure(servers(wrong)))
        self.assertIn("wrong key or id", failure(servers(g=dict(vapid=vapid))))
        for version in ("0", "-1", "07", "1.0", "1000000000000", "٣"):
            source.write_text(json.dumps(servers()))
            with patch("getpass.getpass", return_value=PASSWORD):
                with self.assertRaisesRegex(catalog.Refused, "version must be"):
                    catalog.sign(PRIMARY, version, servers())

    def test_every_change_breaks_the_signature(self):
        data = catalog.sign(PRIMARY, 12, self.servers)
        keys = [public(PRIMARY), public(BACKUP)]
        self.assertEqual(catalog.verify(data, keys), (0, 12, self.servers))
        head = data.index(b"\n\n") + 2
        changed = [data[:i] + bytes([data[i] ^ 1]) + data[i + 1 :] for i in range(len(data))]
        changed += [data + b"\n", data[:-1], b"\n" + data, data.replace(b"\n", b"\r\n")]
        changed += [data.replace(b"version 12\n", line) for line in (b"", b"version 13\n")]
        changed += [data.replace(b"version 12\n", b"version 12\nversion 12\n")]
        changed += [data.replace(b"\n\n", b"\nextra 1\n\n", 1)]
        changed += [data.replace(keys[0].encode(), keys[1].encode())]
        # The end of the version can't move into the list.
        changed += [data[:head].replace(b"version 12", b"version 1") + b"2|" + data[head:]]
        for text in changed:
            with self.assertRaises((catalog.Refused, ValueError)):
                catalog.verify(text, keys)

    def test_signed_list_has_one_spelling(self):
        for payload in (
            json.dumps(self.servers).encode(),
            canonical(self.servers) + b" ",
            canonical(self.servers | {"more": []}),
            canonical(dict(reversed(self.servers.items()))),
        ):
            key = public(PRIMARY)
            signature = encode(PRIMARY.sign(catalog.signed_bytes(1, payload)))
            head = f"echo-push-catalog 1\nversion 1\nkey {key}\nsignature {signature}\n\n"
            with self.assertRaises((catalog.Refused, ValueError)):
                catalog.verify(head.encode() + payload, [key])

    def test_samples_for_the_app_are_up_to_date(self):
        for name, data in samples().items():
            with self.subTest(name=name):
                self.assertEqual((SAMPLES / name).read_bytes(), data)

    def check_remote(self, content, *options):
        text = content if isinstance(content, str) else json.dumps(content)
        result = subprocess.run([TOOL, *options], input=text, capture_output=True, text=True)
        return result.returncode, result.stdout + result.stderr

    def test_release_needs_two_keys_and_two_addresses(self):
        keys = [public(Ed25519PrivateKey.generate()) for _ in range(2)]
        urls = ["https://raw.githubusercontent.com/a/b/main/list", "https://echo.aiomi.cloud/list"]
        code, output = self.check_remote(dict(addresses=urls, keys=keys))
        self.assertEqual(code, 0, output)
        for value in [*urls, *keys]:
            self.assertIn(value, output)
        # Off the curve, not in the main group, not reduced.
        weak = [encode(number.to_bytes(32, "little")) for number in (0, 1, 2, 2**255 - 20)]
        weak.append(encode((2**255 - 18).to_bytes(32, "little")))
        wrong_keys = [[], keys[:1], [keys[0]] * 2, [*keys, public(Ed25519PrivateKey.generate())]]
        wrong_keys += [[keys[0], key] for key in [*weak, "", keys[1][:-1], keys[1] + "=", 5]]
        for value in wrong_keys:
            code, output = self.check_remote(dict(addresses=urls, keys=value))
            self.assertEqual(code, 1, value)
        wrong_urls = [[], urls[:1], [urls[0]] * 2, [urls[0], urls[0] + "2"], [*urls, urls[0]]]
        wrong_urls += [
            [urls[0], url]
            for url in (
                "http://echo.aiomi.cloud/list",
                "HTTPS://echo.aiomi.cloud/list",
                "https://echo.aiomi.cloud",
                "https://echo.aiomi.cloud/",
                "https://echo.aiomi.cloud:8443/list",
                "https://user@echo.aiomi.cloud/list",
                "https://echo.aiomi.cloud/list?x=1",
                "https://echo.aiomi.cloud/list#x",
                "https://echo.aiomi.cloud/a list",
                "https://127.0.0.1/list",
                "https://localhost/list",
                "https://example.org/list",
                "https://lists.example.org/list",
                "https://server.invalid/list",
                f"https://{'a' * 56}.onion/list",
                "",
                5,
            )
        ]
        for value in wrong_urls:
            code, output = self.check_remote(dict(addresses=value, keys=keys))
            self.assertEqual(code, 1, value)

    def test_release_without_the_list_needs_an_option(self):
        text = APP.read_text()
        empty = '{"addresses":[],"keys":[]}'
        self.assertEqual(self.check_remote(empty, "--without-remote-catalog")[0], 0)
        self.assertEqual(self.check_remote(empty)[0], 1)
        for bad in ("", "[]", "{}", '{"addresses":[],"keys":[],"keys":[]}', text[:-3] + ',"a":1}'):
            for options in ([], ["--without-remote-catalog"]):
                self.assertEqual(self.check_remote(bad, *options)[0], 1, bad)
        keys = [public(Ed25519PrivateKey.generate()) for _ in range(2)]
        full = dict(addresses=["https://a.aiomi.cloud/1", "https://b.aiomi.cloud/1"], keys=keys)
        self.assertEqual(self.check_remote(full)[0], 0)
        self.assertEqual(self.check_remote(full, "--without-remote-catalog")[0], 1)

    def test_release_refuses_the_keys_of_the_tests(self):
        real = public(Ed25519PrivateKey.generate())
        known = set(re.findall(r'^    "([\w-]{43})",$', TOOL.read_text(), re.M))
        self.assertEqual(known, {public(key) for key in (PRIMARY, BACKUP, NEXT)})
        urls = ["https://a.aiomi.cloud/1", "https://b.aiomi.cloud/1"]
        for key in known:
            for keys in ([key, real], [real, key]):
                code, output = self.check_remote(dict(addresses=urls, keys=keys))
                self.assertEqual(code, 1)
                self.assertIn("is a test key", output)


if __name__ == "__main__":
    unittest.main()
