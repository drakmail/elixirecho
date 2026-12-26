"""Public catalog and independent Tink HPKE keys for Echo push operators."""

import base64
import hashlib
import json
import os
import re
import time
from pathlib import Path

import tink
from cryptography.hazmat.primitives import serialization as ser
from cryptography.hazmat.primitives.asymmetric import ec, x25519
from tink import hybrid, secret_key_access

hybrid.register()
WATCH = b"echo/push/v2/lease"
DELIVERY = b"echo/push/v2/delivery"
LEASE = 14 * 86400
TAG = re.compile(r"[a-f0-9]{32}")
CODE = re.compile(r"[A-Za-z0-9_-]{30}")
ENDPOINT = re.compile(r"https://fcm\.googleapis\.com/(?:fcm/send|wp)/[A-Za-z0-9._:=-]{1,1024}")
# The characters that String.clean removes in Wire.kt, and lone surrogates, which UTF-8 can't carry.
HIDDEN = re.compile(
    r"[\x00-\x1f\x7f-\x9f\u061c\u200b-\u200f\u2028-\u202e\u2060-\u2069\ufeff\ud800-\udfff]"
)


def require(value):
    if not value:
        raise ValueError("Rejected push request")


def encode(data):
    return base64.urlsafe_b64encode(data).decode().rstrip("=")


def decode(text):
    require(isinstance(text, str) and 0 < len(text) <= 8192)
    data = base64.urlsafe_b64decode(text + "=" * (-len(text) % 4))
    require(encode(data) == text)
    return data


def canonical(data):
    return json.dumps(data, separators=(",", ":"), ensure_ascii=False).encode()


def digest(value):
    return hashlib.sha256(value).hexdigest()


def check_operator(name):
    """The rules of PushPlan.kt. One bad name makes the client reject the whole catalog."""
    if not isinstance(name, str) or not name.strip():
        problem = "it must be text and not blank"
    elif HIDDEN.search(name):
        problem = "it has control, invisible or invalid characters"
    elif name != name.strip():
        problem = "it starts or ends with a space"
    elif len(name.encode("utf-16-le")) > 2 * 64:
        problem = "it is longer than 64 UTF-16 units"
    else:
        return
    raise ValueError(f"Rejected operator name {name!r}: {problem}")


def new_keys(role, operator):
    require(role in ("watcher", "gateway"))
    check_operator(operator)
    handle = tink.new_keyset_handle(
        hybrid.hybrid_key_templates.DHKEM_X25519_HKDF_SHA256_HKDF_SHA256_AES_256_GCM
    )
    pub = tink.proto_keyset_format.serialize_without_secret(handle.public_keyset_handle())
    public = dict(operator=operator, id=digest(pub)[:32], key=encode(pub))
    keyset = tink.proto_keyset_format.serialize(handle, secret_key_access.TOKEN)
    private = dict(role=role, public=public, secret=encode(keyset))
    if role == "gateway":
        sk = ec.generate_private_key(ec.SECP256R1())
        private["sign"] = encode(
            sk.private_bytes(ser.Encoding.DER, ser.PrivateFormat.PKCS8, ser.NoEncryption())
        )
        public["vapid"] = encode(
            sk.public_key().public_bytes(ser.Encoding.X962, ser.PublicFormat.UncompressedPoint)
        )
    return private


def write_pair(filename, private, public):
    path = Path(filename)
    with os.fdopen(os.open(path, os.O_CREAT | os.O_WRONLY | os.O_EXCL, 0o600), "wb") as f:
        f.write(canonical(private))
    with Path(str(path) + ".public").open("xb") as f:
        f.write(canonical(public))


def write_keys(filename, role, operator):
    data = new_keys(role, operator)
    write_pair(filename, data, data["public"])


def base32(data):
    return base64.b32encode(data).decode().rstrip("=")


def new_access():
    """What one Watcher needs to reach one Gateway. The Gateway only gets hashes and public keys."""
    key = x25519.X25519PrivateKey.generate()
    token = encode(os.urandom(32))
    private = dict(
        token=token,
        onion=base32(
            key.private_bytes(ser.Encoding.Raw, ser.PrivateFormat.Raw, ser.NoEncryption())
        ),
    )
    public = dict(
        token=digest(token.encode()),
        onion=base32(key.public_key().public_bytes(ser.Encoding.Raw, ser.PublicFormat.Raw)),
    )
    return private, public


def onion_host(host):
    """Check a v3 address, its version and its checksum."""
    if not re.fullmatch(r"[a-z2-7]{56}\.onion", host or ""):
        return False
    raw = base64.b32decode(host[:56].upper())
    check = hashlib.sha3_256(b".onion checksum" + raw[:32] + raw[34:]).digest()[:2]
    return raw[34] == 3 and raw[32:34] == check


def decryptor(keys):
    handle = tink.proto_keyset_format.parse(decode(keys["secret"]), secret_key_access.TOKEN)
    return handle.primitive(hybrid.HybridDecrypt)


def open_box(primitive, box, context):
    clear = primitive.decrypt(decode(box), context)
    require(len(clear) <= 4096)
    value = json.loads(clear)
    require(isinstance(value, dict))
    return value


def seal(public, data, context):
    handle = tink.proto_keyset_format.parse_without_secret(decode(public["key"]))
    return encode(handle.primitive(hybrid.HybridEncrypt).encrypt(canonical(data), context))


def seconds():
    return int(time.time())
