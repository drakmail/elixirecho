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
from cryptography.hazmat.primitives.asymmetric import ec
from tink import hybrid, secret_key_access

hybrid.register()
WATCH = b"echo/push/v1/lease"
DELIVERY = b"echo/push/v1/delivery"
LEASE = 14 * 86400
TAG = re.compile(r"[a-f0-9]{32}")
ENDPOINT = re.compile(r"https://fcm\.googleapis\.com/(?:fcm/send|wp)/[A-Za-z0-9._:=-]{1,1024}")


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


def new_keys(role, operator):
    require(role in ("watcher", "gateway") and 0 < len(operator) <= 64)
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


def write_keys(filename, role, operator):
    data = new_keys(role, operator)
    path = Path(filename)
    with os.fdopen(os.open(path, os.O_CREAT | os.O_WRONLY | os.O_EXCL, 0o600), "wb") as f:
        f.write(canonical(data))
    with Path(str(path) + ".public").open("xb") as f:
        f.write(canonical(data["public"]))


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
