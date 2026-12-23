"""Opt-in local test. Generates a disposable pair. Only FCM leaves the host."""

import asyncio
import json
import time
from pathlib import Path

from aiohttp import ClientSession, web
from aiohttp.test_utils import TestServer
from common import DELIVERY, canonical, decryptor, new_access, new_keys, open_box, require
from gateway import make_server
from watcher import Watcher, follow_once

ROOT = Path(__file__).resolve().parents[2]


async def relay_roundtrip(watcher, commands, event):
    """Nostr test double. The Watcher uses its real websocket path."""
    sent = asyncio.Event()

    async def relay(request):
        ws = web.WebSocketResponse()
        await ws.prepare(request)
        async for frame in ws:
            data = json.loads(frame.data)
            if data[:2] == ["REQ", "control"]:
                for cmd in commands:
                    await ws.send_json(["EVENT", "control", cmd])
                await ws.send_json(["EOSE", "control"])
            elif data[0] == "REQ":
                sub = data[1]
                if len(data[2]["#h"]) != 2:
                    continue
                require(event["tags"][0][1] in data[2]["#h"])
                await ws.send_json(["EOSE", sub])
                await ws.send_json(["EVENT", sub, event])
                await ws.send_json(["EVENT", sub, event])
                sent.set()
                await ws.close()
        return ws

    app = web.Application()
    app.router.add_get("/", relay)
    async with TestServer(app) as server, ClientSession() as session:
        await asyncio.wait_for(follow_once(watcher, session, str(server.make_url("/"))), 12)
    require(sent.is_set())


async def one_phone(reader, writer, sleeping=None, awake_first=False):
    w = new_keys("watcher", "test-watcher")
    g = new_keys("gateway", "test-gateway")
    catalog = {"watchers": [w["public"]], "gateways": [g["public"]]}
    watcher = Watcher(w, ":memory:", {g["public"]["id"]: True}, jitter=0)
    access, known = new_access()
    proc = await asyncio.create_subprocess_exec(
        str(ROOT / "build/android-host/peer"),
        stdin=asyncio.subprocess.PIPE,
        stdout=asyncio.subprocess.PIPE,
        limit=1000000,
    )

    async def pc(op, **kwargs):
        proc.stdin.write(canonical(dict(op=op, **kwargs)) + b"\n")
        await proc.stdin.drain()
        reply = json.loads(await proc.stdout.readline())
        require("error" not in reply)
        return reply

    async def reply(**kwargs):
        writer.write(canonical(kwargs) + b"\n")
        await writer.drain()

    async def read(op):
        data = json.loads(await asyncio.wait_for(reader.readline(), 80))
        require(data["op"] == op)
        return data

    try:
        await read("hello")
        await pc("tor")
        invite = await pc("invite")
        await reply(catalog=catalog, link=invite["link"])
        joined = await pc("receive", event=(await read("join"))["event"])
        await reply(code=joined["number"], event=joined["events"][0])
        print("EchoLinux and Android exchanged signed invitations", flush=True)
        status = asyncio.Queue()
        app = make_server(
            g,
            "mailto:echo-test@example.com",
            2,
            {known["token"]: "test-watcher"},
            report_status=status.put_nowait,
        )
        async with (
            TestServer(app) as server,
            ClientSession(headers={"Authorization": "Bearer " + access["token"]}) as client,
        ):

            async def submit(payload):
                async with client.post(server.make_url("/v2/push"), json=payload) as response:
                    require(response.status == 202)
                # HTTP 202 only covers local queuing. Confirm the external response
                # independently without printing any subscription data.
                attempts = 2 if "code" in payload else 1
                for _ in range(attempts):
                    try:
                        code = await asyncio.wait_for(status.get(), 26)
                    except TimeoutError:
                        raise RuntimeError("No HTTP status from FCM") from None
                    print(f"FCM HTTP {code}", flush=True)
                    # Gateway repeats a confirmation for an address that is too new.
                    if code not in (404, 410):
                        break
                if code not in (200, 201, 202):
                    raise RuntimeError(f"FCM refused Web Push (HTTP {code})")

            def signal():
                # The wait between two signals for one chat is not under test here.
                lease = watcher.next_signal(time.monotonic() + 30)[0]
                require(lease and lease.gateway == g["public"]["id"])
                return {"box": lease.box}

            # Two chats. Each one asks for a code and returns it.
            confirmed = 0
            while confirmed < 2:
                request = (await read("register"))["event"]
                before = len(watcher.leases)
                watcher.event(request, True)
                probe = watcher.next_probe(time.monotonic())[0]
                if probe:
                    await submit({"box": probe.box, "code": probe.code})
                confirmed = len(watcher.leases)
                require(confirmed == before + (probe is None))
                await reply(asked=probe is not None, confirmed=confirmed)
            print("Google delivered both confirmation codes", flush=True)
            boxes = [lease.box for lease in watcher.leases.values()]
            require(len(set(boxes)) == 2)
            subs = [open_box(decryptor(g), x, DELIVERY) for x in boxes]
            require(subs[0]["endpoint"] == subs[1]["endpoint"])
            fields = {"endpoint", "auth", "p256dh", "gateway", "expires"}
            require(all(set(s) == fields for s in subs))
            await read("watch")
            event = (await pc("send", text="С компьютера"))["events"][0]
            await relay_roundtrip(watcher, [], event)
            box = signal()
            require(watcher.next_signal(time.monotonic() + 3600)[0] is None)
            print(
                "Two distinct grants, one endpoint. One event delivered after deduplication",
                flush=True,
            )
            if sleeping:
                if awake_first:
                    await submit(box)
                    await reply(queued=True, event=event)
                    await read("standby")
                    print("First signal displayed with Echo open", flush=True)
                    # Use the same live subscription after Gateway's normal
                    # 12-second coalescing window. No new Google registration.
                    await asyncio.sleep(13)
                await reply(park=True)

                async def send_asleep():
                    if awake_first:
                        next_event = (await pc("send", text="Второе сообщение"))["events"][0]
                        await relay_roundtrip(watcher, [], next_event)
                        next_box = signal()
                        require(next_box == box)
                        print("Same subscription, fresh event from EchoLinux", flush=True)
                        await submit(next_box)
                    else:
                        await submit(box)

                await sleeping(send_asleep)
                return
            await submit(box)
            await reply(queued=True, event=event)
            revoked = await read("revoke")
            for command in revoked["events"]:
                watcher.event(command, False)
            require(not watcher.labels())
            await reply(empty=True)
            print("Generic Android notification displayed. Both leases revoked", flush=True)
    finally:
        proc.stdin.close()
        await proc.wait()
        writer.close()
        await writer.wait_closed()
        watcher.db.close()


async def main(sleeping=None, ready=None, awake_first=False):
    result = asyncio.get_running_loop().create_future()

    async def run(reader, writer):
        try:
            await one_phone(reader, writer, sleeping, awake_first)
        except Exception as e:
            result.set_exception(e)
        else:
            result.set_result(True)

    server = await asyncio.start_server(run, "127.0.0.1", 18125, limit=2000000)
    async with server:
        print("Ready on loopback", flush=True)
        if ready:
            ready.set()
        await asyncio.wait_for(result, 180)


if __name__ == "__main__":
    asyncio.run(main())
