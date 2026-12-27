"""The Python servers for mixed_test.go: without random delays, and with a local FCM and relay."""

import sys
from functools import partial
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

import asyncio

import aiohttp
import push
import watcher
from aiohttp import web
from common import check_catalog
from gateway import make_server

FCM = "https://fcm.googleapis.com"


def run_watcher(keys, db, relay, socks, public, access, url):
    watcher.Watcher = partial(watcher.Watcher, jitter=0)
    gateway = (push.gateway_url(url), push.read(access)["token"])
    gateways = {push.read(public)["id"]: gateway}
    asyncio.run(watcher.serve(push.read(keys), db, [relay], gateways, socks))


def run_gateway(keys, port, google, access):
    post = aiohttp.ClientSession.post
    aiohttp.ClientSession.post = lambda self, url, **options: post(
        self, url.replace(FCM, google), **options
    )
    app = make_server(
        push.read(keys), "mailto:tests@example.org", 0, {push.read(access)["token"]: "one"}
    )
    web.run_app(app, host="127.0.0.1", port=int(port), access_log=None, print=None)


def check(path):
    check_catalog(push.read(path))


if __name__ == "__main__":
    dict(watcher=run_watcher, gateway=run_gateway, catalog=check)[sys.argv[1]](*sys.argv[2:])
