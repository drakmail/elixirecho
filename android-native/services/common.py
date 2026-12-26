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
from tink.proto import hpke_pb2, tink_pb2

hybrid.register()
WATCH = b"echo/push/v2/lease"
DELIVERY = b"echo/push/v2/delivery"
LEASE = 14 * 86400
TEMPLATE = hybrid.hybrid_key_templates.DHKEM_X25519_HKDF_SHA256_HKDF_SHA256_AES_256_GCM
ROLES = dict(watchers=("operator", "id", "key"), gateways=("operator", "id", "key", "vapid"))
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


def same_operator(a, b):
    return a.strip().casefold() == b.strip().casefold()


def check_key(node):
    raw = decode(node["key"])
    require(64 <= len(raw) <= 1024 and node["id"] == digest(raw)[:32])
    keyset = tink_pb2.Keyset.FromString(raw)
    require(len(keyset.key) == 1 and keyset.primary_key_id == keyset.key[0].key_id)
    entry = keyset.key[0]
    require(entry.status == tink_pb2.ENABLED and entry.output_prefix_type == tink_pb2.TINK)
    require(entry.key_data.type_url == "type.googleapis.com/google.crypto.tink.HpkePublicKey")
    key = hpke_pb2.HpkePublicKey.FromString(entry.key_data.value)
    expected = hpke_pb2.HpkeKeyFormat.FromString(TEMPLATE.value).params
    require(key.params == expected and len(key.public_key) == 32)
    tink.proto_keyset_format.parse_without_secret(raw).primitive(hybrid.HybridEncrypt)


def check_catalog(catalog, empty=False):
    """The rules of PushPlan.kt, which rejects a catalog with one mistake as a whole.

    Returns the catalog with the fields in the order that a signed list must have.
    """

    def check(value, problem):
        if not value:
            raise ValueError(f"Rejected catalog: {problem}")

    check(isinstance(catalog, dict) and set(catalog) == set(ROLES), "unexpected fields")
    result = {}
    for role, fields in ROLES.items():
        nodes = catalog[role]
        check(isinstance(nodes, list), f"{role} must be a list")
        for number, node in enumerate(nodes, 1):
            check(
                isinstance(node, dict) and set(node) == set(fields),
                f"unexpected fields in number {number} of {role}",
            )
            check_operator(node["operator"])
            try:
                check_key(node)
                if "vapid" in fields:
                    point = decode(node["vapid"])
                    require(len(point) == 65)
                    ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(), point)
            except Exception:
                check(False, f"wrong key or id of {node['operator']!r}")
        result[role] = [{field: node[field] for field in fields} for node in nodes]
    watchers, gateways = result.values()
    if empty:
        check(not watchers and not gateways, "it is not empty")
        return result
    check(watchers and gateways, "it needs both a Watcher and a Gateway")
    check(len(watchers) <= 64 and len(gateways) <= 64, "more than 64 servers of one kind")
    nodes = watchers + gateways
    check(len({node["id"] for node in nodes}) == len(nodes), "the same id twice")
    check(
        any(not same_operator(w["operator"], g["operator"]) for w in watchers for g in gateways),
        "the Watcher and the Gateway need different operators",
    )
    return result


def new_keys(role, operator):
    require(role in ("watcher", "gateway"))
    check_operator(operator)
    handle = tink.new_keyset_handle(TEMPLATE)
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
