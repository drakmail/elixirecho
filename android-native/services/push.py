#!/usr/bin/env python3
"""Run only one role per operator. All configuration stays local."""

import argparse
import asyncio
import json
import os
import re
from pathlib import Path
from urllib.parse import urlsplit

from aiohttp import web
from common import (
    TAG,
    canonical,
    check_operator,
    decode,
    new_access,
    onion_host,
    require,
    write_keys,
    write_pair,
)
from gateway import make_server
from watcher import serve

DEFAULT_RELAYS = [
    "wss://nos.lol",
    "wss://relay.primal.net",
    "wss://nostr.mom",
    "wss://relay.snort.social",
    "wss://relay.nostr.net",
    "wss://nostr.girino.org",
]


def read(path):
    return json.loads(Path(path).read_bytes())


def same_operator(a, b):
    return a.strip().casefold() == b.strip().casefold()


def gateway_url(text):
    """An onion service, or HTTPS for an operator who cannot run one."""
    dest = urlsplit(text)
    onion = dest.scheme == "http" and dest.port in (None, 80) and onion_host(dest.hostname)
    tls = dest.scheme == "https" and dest.port in (None, 443) and dest.hostname
    require(
        (onion or tls)
        and dest.path == "/v2/push"
        and not (dest.username or dest.password or dest.query or dest.fragment)
    )
    return text


def main():
    os.umask(0o077)
    parser = argparse.ArgumentParser()
    actions = parser.add_subparsers(dest="mode", required=True)
    init = actions.add_parser("init")
    init.add_argument("role", choices=["watcher", "gateway"])
    init.add_argument("operator")
    init.add_argument("keys")
    cat = actions.add_parser("catalog")
    cat.add_argument("--watcher", action="append", required=True)
    cat.add_argument("--gateway", action="append", required=True)
    gw = actions.add_parser("gateway")
    gw.add_argument("keys")
    gw.add_argument("--contact", required=True)
    gw.add_argument("--port", type=int, default=8761)
    gw.add_argument("--jitter", type=int, default=2, choices=range(11))
    gw.add_argument("--watcher", action="append", required=True, metavar="ACCESS_PUBLIC_FILE")
    access = actions.add_parser("access", help="Watcher: create a token and a Tor key")
    access.add_argument("access")
    onion = actions.add_parser("tor-watcher", help="Watcher: print the key file for its Tor")
    onion.add_argument("access")
    onion.add_argument("host", help="Address of the Gateway, ends with .onion")
    allow = actions.add_parser("tor-gateway", help="Gateway: print the key file for its Tor")
    allow.add_argument("access", help="Public access file of the Watcher")
    w = actions.add_parser("watcher")
    w.add_argument("keys")
    w.add_argument("--db", required=True)
    w.add_argument("--relay", action="append")
    w.add_argument(
        "--gateway",
        action="append",
        required=True,
        nargs=3,
        metavar=("PUBLIC_FILE", "ACCESS_FILE", "URL"),
    )
    w.add_argument("--socks", default="socks5://127.0.0.1:9050")
    args = parser.parse_args()
    if args.mode == "init":
        write_keys(args.keys, args.role, args.operator)
    elif args.mode == "catalog":
        watchers = [read(path) for path in args.watcher]
        gateways = [read(path) for path in args.gateway]
        for item in watchers:
            require(set(item) == {"id", "operator", "key"})
        for item in gateways:
            require(set(item) == {"id", "operator", "key", "vapid"})
        nodes = watchers + gateways
        for node in nodes:
            check_operator(node["operator"])
        require(len({n["id"] for n in nodes}) == len(nodes))
        require(
            any(not same_operator(w["operator"], g["operator"]) for w in watchers for g in gateways)
        )
        print(canonical(dict(watchers=watchers, gateways=gateways)).decode())
    elif args.mode == "access":
        write_pair(args.access, *new_access())
    elif args.mode == "tor-watcher":
        require(onion_host(args.host))
        print(f"{args.host[:56]}:descriptor:x25519:{read(args.access)['onion']}")
    elif args.mode == "tor-gateway":
        public = read(args.access)
        require(re.fullmatch("[A-Z2-7]{52}", public["onion"]) and len(public["token"]) == 64)
        print(f"descriptor:x25519:{public['onion']}")
    elif args.mode == "gateway":
        watchers = {}
        for path in args.watcher:
            public = read(path)
            require(set(public) == {"token", "onion"})
            require(re.fullmatch("[a-f0-9]{64}", public["token"]))
            require(public["token"] not in watchers)
            watchers[public["token"]] = path
        app = make_server(read(args.keys), args.contact, args.jitter, watchers)
        web.run_app(app, host="127.0.0.1", port=args.port, access_log=None)
    else:
        gateways = {}
        keys = read(args.keys)
        for filename, access, url in args.gateway:
            pub = read(filename)
            token = read(access)["token"]
            require(len(decode(token)) == 32)
            require(
                TAG.fullmatch(pub["id"])
                and not same_operator(keys["public"]["operator"], pub["operator"])
            )
            gateways[pub["id"]] = (gateway_url(url), token)
        relays = args.relay or DEFAULT_RELAYS
        require(
            all(url.startswith("wss://") for url in relays) and args.socks.startswith("socks5://")
        )
        asyncio.run(serve(keys, args.db, relays, gateways, args.socks))


if __name__ == "__main__":
    main()
