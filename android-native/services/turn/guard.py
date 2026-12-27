"""Stop TURN when this month's outgoing traffic reaches the budget; resume next month (UTC)."""

import json
import os
import subprocess
import time
from pathlib import Path


def account(state, month, boot, counter):
    """Add bytes sent since the last run. The interface counter restarts at boot."""
    same = state.get("boot") == boot and counter >= state.get("counter", 0)
    delta = counter - state["counter"] if same else counter
    used = state.get("used", 0) if state.get("month") == month else 0
    return {"month": month, "boot": boot, "counter": counter, "used": used + delta}


def load(path):
    try:
        return json.loads(path.read_text())
    except FileNotFoundError:
        return {}


def save(path, state):
    temporary = path.with_suffix(".tmp")
    temporary.write_text(json.dumps(state))
    temporary.replace(path)


def apply(used, budget, paused, systemctl):
    if used >= budget:
        # The flag comes first: the unit's condition keeps coturn down after a reboot too.
        if not paused.exists():
            paused.touch(mode=0o644)
            print(f"Traffic budget reached: {used} of {budget} bytes. TURN is paused.")
        systemctl("stop")
    elif paused.exists():
        paused.unlink()
        systemctl("start")
        print("New traffic budget: TURN is resumed.")


def main():
    env = os.environ
    folder = Path(env["STATE_DIRECTORY"])
    state = account(
        load(folder / "traffic.json"),
        time.strftime("%Y-%m", time.gmtime()),
        Path("/proc/sys/kernel/random/boot_id").read_text().strip(),
        int(Path(f"/sys/class/net/{env['INTERFACE']}/statistics/tx_bytes").read_text()),
    )
    save(folder / "traffic.json", state)
    apply(
        state["used"],
        int(env["BUDGET_BYTES"]),
        folder / "paused",
        lambda verb: subprocess.run(["systemctl", verb, "coturn.service"], check=True),
    )


if __name__ == "__main__":
    main()
