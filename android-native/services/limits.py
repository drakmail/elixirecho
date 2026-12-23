"""Small rate limits shared by both roles. Nothing here is written to disk."""

import time


class Rate:
    """Allow `burst` actions at once, then one per `every` seconds.

    The state of one subject is a single number, the time when its budget is
    full again (GCRA). An absent subject has the state 0.
    """

    def __init__(self, burst, every):
        self.slack = (burst - 1) * every + 1e-6  # for rounding errors
        self.every = every

    def ready(self, state, now):
        """The earliest time for the next action, never before now."""
        return max(now, state - self.slack)

    def spend(self, state, now):
        return max(state, now) + self.every


class Bucket:
    """The same limit for a single subject."""

    def __init__(self, burst, every):
        self.rate = Rate(burst, every)
        self.state = 0

    def ready(self, now=None):
        return self.rate.ready(self.state, time.monotonic() if now is None else now)

    def take(self, now=None):
        now = time.monotonic() if now is None else now
        if self.rate.ready(self.state, now) > now:
            return False
        self.state = self.rate.spend(self.state, now)
        return True


class Busy(Exception):
    """The other side asked us to slow down."""

    def __init__(self, after):
        super().__init__("Too many requests")
        self.after = after


def retry_after(headers, default=30, limit=3600):
    """Only the form in seconds. A date or nonsense means the default."""
    value = headers.get("Retry-After", "")
    seconds = int(value) if value.isascii() and value.isdigit() and len(value) < 9 else default
    return min(limit, max(1, seconds))
