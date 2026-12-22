#!/usr/bin/env python3
"""Run only one role per operator. Configuration and HTTPS stay local."""

import argparse
import asyncio
import json
import os
from pathlib import Path
from urllib.parse import urlsplit

from aiohttp import web
from common import TAG, canonical, require, write_keys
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
    gw.add_argument("--jitter", type=int, default=10, choices=range(11))
    w = actions.add_parser("watcher")
    w.add_argument("keys")
    w.add_argument("--db", required=True)
    w.add_argument("--relay", action="append")
    w.add_argument("--gateway", action="append", required=True, metavar="PUBLIC_FILE=HTTPS_URL")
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
        require(len({n["id"] for n in nodes}) == len(nodes))
        require(
            any(not same_operator(w["operator"], g["operator"]) for w in watchers for g in gateways)
        )
        print(canonical(dict(watchers=watchers, gateways=gateways)).decode())
    elif args.mode == "gateway":
        app = make_server(read(args.keys), args.contact, args.jitter)
        web.run_app(app, host="127.0.0.1", port=args.port, access_log=None)
    else:
        gateways = {}
        keys = read(args.keys)
        for item in args.gateway:
            filename, url = item.split("=", 1)
            pub = read(filename)
            dest = urlsplit(url)
            require(
                dest.scheme == "https"
                and dest.port in (None, 443)
                and dest.hostname
                and dest.path == "/v1/push"
                and not (dest.username or dest.password or dest.query or dest.fragment)
            )
            require(
                TAG.fullmatch(pub["id"])
                and not same_operator(keys["public"]["operator"], pub["operator"])
            )
            gateways[pub["id"]] = url
        relays = args.relay or DEFAULT_RELAYS
        require(
            all(url.startswith("wss://") for url in relays) and args.socks.startswith("socks5://")
        )
        asyncio.run(serve(keys, args.db, relays, gateways, args.socks))


if __name__ == "__main__":
    main()
