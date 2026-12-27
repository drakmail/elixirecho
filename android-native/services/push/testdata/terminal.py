"""Type passwords into a program like somebody at a terminal, for sign_test.go."""

import json
import os
import pty
import sys
import termios
import time


def main(texts, command):
    child, screen = pty.fork()
    if child == 0:
        os.execvp(command[0], command)
    shown = b""

    def more():
        """At the end of the program some systems return nothing, and others an error."""
        nonlocal shown
        try:
            text = os.read(screen, 1024)
        except OSError:
            text = b""
        shown += text
        return bool(text)

    for text in texts:
        prompt = len(shown)
        ended = False
        while not ended and not shown[prompt:].endswith(b": "):
            ended = not more()
        if ended:
            break  # without a question
        # The program hides what comes now. Until then it would be on the screen.
        end = time.monotonic() + 10
        while termios.tcgetattr(screen)[3] & termios.ECHO and time.monotonic() < end:
            time.sleep(0.01)
        os.write(screen, text.encode())
    while more():
        pass
    sys.stdout.buffer.write(shown.replace(b"\r\n", b"\n"))
    return os.waitstatus_to_exitcode(os.waitpid(child, 0)[1])


if __name__ == "__main__":
    sys.exit(main(json.loads(sys.argv[1]), sys.argv[2:]))
