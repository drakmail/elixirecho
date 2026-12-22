"""Optional FCM test. Only runs against an explicitly selected disposable AVD."""

import argparse
import asyncio
import os
import re
import time

from chain_test import main as server
from common import require

PACKAGE = "cloud.aiomi.echo.dev"
TEST_NAMESPACE = "org.echolinux.android"


async def adb(*args):
    serial = os.environ.get("ANDROID_SERIAL", "")
    require(re.fullmatch("emulator-[0-9]+", serial))
    port = os.environ.get("ANDROID_ADB_SERVER_PORT", "5037")
    proc = await asyncio.create_subprocess_exec(
        "adb",
        "-P",
        port,
        "-s",
        serial,
        *args,
        stdout=asyncio.subprocess.PIPE,
        stderr=asyncio.subprocess.STDOUT,
    )
    text = (await asyncio.wait_for(proc.communicate(), 100))[0].decode(errors="replace")
    if proc.returncode and args[:2] != ("shell", "pidof"):
        raise RuntimeError("Emulator command failed")
    return text.strip()


async def shell(*args):
    return await adb("shell", *args)


async def instrument(name):
    result = await shell(
        "am",
        "instrument",
        "-w",
        "-r",
        "-e",
        "pushChain",
        "1",
        "-e",
        "doze",
        "1",
        "-e",
        "class",
        TEST_NAMESPACE + "." + name,
        PACKAGE + ".test/androidx.test.runner.AndroidJUnitRunner",
    )
    if "OK (1 test)" not in result:
        location = re.findall(r"at org\.echolinux\.android\.\S+\((\w+\.kt:\d+)\)", result)
        raise RuntimeError(f"{name} failed at {location[:3]}")


async def main(awake_first=False):
    require(await shell("getprop", "ro.kernel.qemu") == "1")
    require("emulator" in (await adb("get-serialno")))
    parked = asyncio.Event()
    ready = asyncio.Event()

    async def send_asleep(submit):
        await asyncio.wait_for(parked.wait(), 15)
        await shell("input", "keyevent", "KEYCODE_HOME")
        await shell("dumpsys", "battery", "unplug")
        await shell("input", "keyevent", "KEYCODE_SLEEP")
        for _ in range(12):
            await shell("am", "kill", PACKAGE)
            await asyncio.sleep(0.45)
            if not await shell("pidof", PACKAGE):
                break
        require(not await shell("pidof", PACKAGE))
        require(PACKAGE not in await shell("cmd", "notification", "list"))
        await shell("dumpsys", "deviceidle", "force-idle", "deep")
        require((await shell("dumpsys", "deviceidle", "get", "deep")) == "IDLE")
        require(not await shell("pidof", PACKAGE))
        print("No Echo process. Screen off. Device in deep IDLE.", flush=True)
        start = time.monotonic()
        await submit()

        async def visible():
            result = (await shell("cmd", "notification", "list")).splitlines()
            return any("|" + PACKAGE + "|210|" in key for key in result)

        while time.monotonic() - start < 60:
            if await visible():
                print(
                    f"Notification received in {time.monotonic() - start:.1f} seconds", flush=True
                )
                return
            await asyncio.sleep(0.5)
        running = bool(await shell("pidof", PACKAGE))
        print(f"No notification in 60 seconds. Echo process running: {running}", flush=True)
        await shell("dumpsys", "deviceidle", "unforce")
        await shell("input", "keyevent", "KEYCODE_WAKEUP")
        for _ in range(20):
            if await visible():
                raise RuntimeError("Signal arrived only after waking the emulator")
            await asyncio.sleep(0.5)
        raise RuntimeError("FCM accepted the signal but no notification appeared")

    await adb("reverse", "tcp:18125", "tcp:18125")
    task = asyncio.create_task(server(send_asleep, ready, awake_first))
    try:
        await asyncio.wait_for(ready.wait(), 5)
        await shell("pm", "grant", PACKAGE, "android.permission.POST_NOTIFICATIONS")
        try:
            await instrument("PushChainTest")
        except RuntimeError:
            if task.done():
                await task
            raise
        parked.set()
        await task
    finally:
        if not task.done():
            task.cancel()
        await asyncio.gather(task, return_exceptions=True)
        await shell("dumpsys", "deviceidle", "unforce")
        await shell("dumpsys", "battery", "reset")
        await shell("input", "keyevent", "KEYCODE_WAKEUP")
        await shell("wm", "dismiss-keyguard")
        await adb("reverse", "--remove", "tcp:18125")
        await instrument("DropDozeFixture")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--awake-first", action="store_true")
    asyncio.run(main(parser.parse_args().awake_first))
