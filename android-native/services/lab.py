"""Disposable, single-host push lab. Do not use it for private conversations."""

import argparse
import asyncio
import os
import shutil
import subprocess
import tempfile
from pathlib import Path

from common import canonical, new_keys, require
from gateway import delivery
from limits import Busy
from push import DEFAULT_RELAYS
from watcher import BAD, Watcher, observe


def write_catalog(folder, w, g):
    blob = canonical(dict(watchers=[w["public"]], gateways=[g["public"]]))
    text = Path(folder, "catalog.json")
    text.write_bytes(blob)
    print("Каталог для вставки в Echo —", text, flush=True)
    if shutil.which("qrencode"):
        qr = Path(folder, "catalog.png")
        subprocess.run(["qrencode", "-l", "M", "-s", "8", "-o", str(qr)], input=blob, check=True)
        print("QR-код для сканирования —", qr, flush=True)


async def operate(watcher, gateway, relays):
    rejected = 0

    async def forward(identifier, box, code=None):
        nonlocal rejected
        try:
            require(identifier == gateway.identifier)
            gateway.accept({"box": box} if code is None else {"box": box, "code": code})
        except (*BAD, Busy):
            rejected += 1

    async def counts():
        last = None
        while True:
            size = len(watcher.labels())
            sent, failed = gateway.stats["sent"], gateway.stats["failed"] + rejected
            if last != (size, sent, failed):
                print(f"Чатов {size} · FCM принял {sent} · Ошибок {failed}", flush=True)
                last = (size, sent, failed)
            await asyncio.sleep(1)

    async with asyncio.TaskGroup() as tasks:
        tasks.create_task(observe(watcher, relays, forward))
        tasks.create_task(counts())


async def lab(contact):
    print("Только для тестов. Один компьютер видит и метки чатов, и адреса доставки.")
    print("Не закрывайте окно до отключения уведомлений в Echo. Выход по Ctrl+C.")
    w = new_keys("watcher", "LAB - Watcher (same PC)")
    g = new_keys("gateway", "LAB - Gateway (same PC)")
    watcher = Watcher(w, ":memory:", {g["public"]["id"]: True})
    try:
        async with delivery(g, contact, 2) as gateway:
            with tempfile.TemporaryDirectory(prefix="echo-push-") as folder:
                write_catalog(folder, w, g)
                await operate(watcher, gateway, DEFAULT_RELAYS)
    finally:
        watcher.db.close()


if __name__ == "__main__":
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--contact", required=True, help="VAPID contact, e.g. mailto:me@example.org"
    )
    args = parser.parse_args()
    try:
        asyncio.run(lab(args.contact))
    except KeyboardInterrupt:
        pass
