#!/usr/bin/env python3
"""Sign the list of notification servers for Echo. Keep the keys away from servers, GitHub and CI."""

import argparse
import getpass
import json
import os
import re
import sys
import warnings
from pathlib import Path

from common import canonical, check_catalog, decode, encode
from cryptography.exceptions import InvalidSignature, InvalidTag
from cryptography.hazmat.primitives import serialization as ser
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey, Ed25519PublicKey
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.scrypt import Scrypt

# Keep in sync with PushCatalog.kt.
CONTEXT = "echo/push/catalog/v1|"
LIMIT = 65536
HEADER = re.compile(
    rb"echo-push-catalog 1\n"
    rb"version ([1-9][0-9]{0,11})\n"
    rb"key ([A-Za-z0-9_-]{43})\n"
    rb"signature ([A-Za-z0-9_-]{86})\n\n"
)
SUFFIX = ".catalog-key"  # android/.gitignore has it
KEY_CONTEXT = b"echo/push/catalog-key/v1|"
PASSWORD = 12


class Refused(Exception):
    """A problem that the operator can understand and correct."""


def check(value, problem):
    if not value:
        raise Refused(problem)


def unique(pairs):
    check(len({name for name, _ in pairs}) == len(pairs), "The same field twice in the JSON")
    return dict(pairs)


def parse(data):
    check(len(data) <= LIMIT, f"More than {LIMIT} bytes")
    try:
        return json.loads(data.decode(), object_pairs_hook=unique)
    except ValueError:
        raise Refused("This is not JSON") from None


def raw(public):
    return public.public_bytes(ser.Encoding.Raw, ser.PublicFormat.Raw)


def signed_bytes(version, payload):
    return f"{CONTEXT}{version}|".encode() + payload


def sign(private, version, catalog, empty=False):
    check(re.fullmatch("[1-9][0-9]{0,11}", str(version)), "The version must be 1 to 999999999999")
    payload = canonical(check_catalog(catalog, empty))
    key = encode(raw(private.public_key()))
    signature = encode(private.sign(signed_bytes(version, payload)))
    head = f"echo-push-catalog 1\nversion {version}\nkey {key}\nsignature {signature}\n\n"
    data = head.encode() + payload
    check(len(data) <= LIMIT, f"The signed list is longer than {LIMIT} bytes")
    return data


def verify(data, keys):
    """The checks of the app. Returns the place of the key in the list, the version and the list."""
    check(len(data) <= LIMIT, f"More than {LIMIT} bytes")
    head = HEADER.match(data)
    check(head, "This is not a signed list, or its header was changed")
    version, key, signature = (part.decode() for part in head.groups())
    check(key in keys, f"The key {key} is not among the given ones")
    payload = data[head.end() :]
    try:
        public = Ed25519PublicKey.from_public_bytes(decode(key))
        public.verify(decode(signature), signed_bytes(version, payload))
    except (InvalidSignature, ValueError):
        raise Refused("Wrong signature") from None
    catalog = parse(payload)
    listed = check_catalog(catalog, empty=catalog == dict(watchers=[], gateways=[]))
    check(canonical(listed) == payload, "The app expects another spelling of the list")
    return keys.index(key), int(version), listed


def wrapping(password, salt):
    return AESGCM(Scrypt(salt=salt, length=32, n=2**17, r=8, p=1).derive(password.encode()))


def lock_key(private, password):
    secret = private.private_bytes(ser.Encoding.Raw, ser.PrivateFormat.Raw, ser.NoEncryption())
    public, salt, nonce = encode(raw(private.public_key())), os.urandom(16), os.urandom(12)
    box = wrapping(password, salt).encrypt(nonce, secret, KEY_CONTEXT + public.encode())
    return canonical(dict(v=1, public=public, salt=encode(salt), box=encode(nonce + box)))


def unlock_key(data, password):
    stored = parse(data)
    try:
        check(stored["v"] == 1, "")
        public, salt, box = stored["public"], decode(stored["salt"]), decode(stored["box"])
    except (Refused, ValueError, KeyError, TypeError):
        raise Refused("This is not a key file") from None
    try:
        aad = KEY_CONTEXT + public.encode()
        secret = wrapping(password, salt).decrypt(box[:12], box[12:], aad)
    except InvalidTag:
        raise Refused("Wrong password or damaged key file") from None
    private = Ed25519PrivateKey.from_private_bytes(secret)
    check(encode(raw(private.public_key())) == public, "Damaged key file")
    return private


def ask(prompt):
    # Never fall back to a visible password or to a pipe.
    with warnings.catch_warnings():
        warnings.simplefilter("error", getpass.GetPassWarning)
        try:
            return getpass.getpass(prompt)
        except (getpass.GetPassWarning, EOFError):
            raise Refused("The password can only be typed in a terminal") from None


def create(path, data, mode):
    try:
        file = os.open(path, os.O_CREAT | os.O_WRONLY | os.O_EXCL, mode)
    except FileExistsError:
        raise Refused(f"{path} already exists") from None
    with os.fdopen(file, "wb") as output:
        output.write(data)
        output.flush()
        os.fsync(output.fileno())


def make_key(path):
    check(path.name.endswith(SUFFIX), f"The name must end with {SUFFIX}, so that git ignores it")
    public = Path(f"{path}.public")
    for file in (path, public):
        check(not os.path.lexists(file), f"{file} already exists")
    password = ask("New password: ")
    check(len(password) >= PASSWORD, f"The password must have at least {PASSWORD} characters")
    check(ask("Repeat the password: ") == password, "The passwords are different")
    private = Ed25519PrivateKey.generate()
    data = lock_key(private, password)
    # Do not leave a file that nobody can open.
    unlock_key(data, password)
    create(path, data, 0o600)
    key = encode(raw(private.public_key()))
    create(public, key.encode() + b"\n", 0o644)
    print(f"Private key: {path}\nPublic key:  {public}\n{key}")


def describe(version, catalog):
    print(f"Version {version}")
    for title, nodes in (("Watchers", catalog["watchers"]), ("Gateways", catalog["gateways"])):
        print(f"{title}: {', '.join(node['operator'] for node in nodes) or 'none'}")


def app_keys(path):
    keys = parse(path.read_bytes())["keys"]
    check(isinstance(keys, list) and keys, f"There are no keys in {path}")
    return keys


def run(args):
    if args.mode == "key":
        make_key(args.path)
    elif args.mode == "sign":
        catalog = check_catalog(parse(args.catalog.read_bytes()), args.empty)
        check(not os.path.lexists(args.out), f"{args.out} already exists")
        describe(args.version, catalog)
        private = unlock_key(args.key.read_bytes(), ask(f"Password for {args.key}: "))
        data = sign(private, args.version, catalog, args.empty)
        verify(data, [encode(raw(private.public_key()))])
        create(args.out, data, 0o644)
        print(f"Signed: {args.out}")
    else:
        keys = [path.read_text().strip() for path in args.key or []]
        place, version, catalog = verify(
            args.signed.read_bytes(), app_keys(args.app) if args.app else keys
        )
        print("Signed with the", ("primary", "backup")[place] if place < 2 else place + 1, "key")
        describe(version, catalog)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    actions = parser.add_subparsers(dest="mode", required=True)
    key = actions.add_parser("key", help="create a key, its public part goes to a second file")
    key.add_argument("path", type=Path, metavar=f"NAME{SUFFIX}")
    signing = actions.add_parser("sign", help="check a catalog and sign it")
    signing.add_argument("key", type=Path)
    signing.add_argument("catalog", type=Path)
    signing.add_argument("out", type=Path)
    signing.add_argument("--version", required=True, help="higher than all before with this key")
    signing.add_argument("--empty", action="store_true", help="there are no servers now")
    checking = actions.add_parser("verify", help="check a signed list like the app")
    checking.add_argument("signed", type=Path)
    keys = checking.add_mutually_exclusive_group(required=True)
    keys.add_argument("--key", type=Path, action="append", help="public key, first the primary one")
    keys.add_argument("--app", type=Path, help="push_remote.json with the keys of the app")
    try:
        run(parser.parse_args(argv))
    except (Refused, ValueError, OSError) as e:
        sys.exit(f"Refused: {e}")


if __name__ == "__main__":
    main()
