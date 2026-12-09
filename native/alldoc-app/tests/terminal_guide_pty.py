"""Exercise the linked Linux terminal reader through its public keyboard interface.

Run: python3 terminal_guide_pty.py /path/to/alldoc-terminal
Test dependency: pyte (VT screen decoder). No display, device or document grant needed.
"""
import argparse
import contextlib
import fcntl
import os
from pathlib import Path
import pty
import select
import struct
import subprocess
import termios
import time

import pyte


OPEN = "Open Office guide example"
TITLE = "AllDoc field guide"
BODY = ("Normal view scrolls vertically. Present view shows one page at a time. "
        "Second page Keep a notebook close and a reading list short.")


class GuideTerminal:
    def __init__(self, master, slave):
        self.master, self.slave = master, slave
        self.resize(45, 40)

    def resize(self, columns, rows):
        self.screen = pyte.Screen(columns, rows)
        self.stream = pyte.ByteStream(self.screen)
        self.pending = bytearray()
        fcntl.ioctl(self.slave, termios.TIOCSWINSZ, struct.pack("HHHH", rows, columns, 0, 0))

    def visible(self):
        return " ".join(" ".join(self.screen.display).split())

    def focus(self):
        # Read the underlined cells actually emitted by the host, not action IDs or view state.
        return " ".join(" ".join(
            "".join(self.screen.buffer[y][x].data for x in range(self.screen.columns)
                    if self.screen.buffer[y][x].underscore)
            for y in range(self.screen.lines)).split())

    def wait(self, check, description):
        deadline = time.monotonic() + 5
        while not check():
            left = deadline - time.monotonic()
            if left <= 0 or not select.select([self.master], [], [], left)[0]:
                raise AssertionError(f"{description}; focus={self.focus()!r}\n{self.visible()}")
            data = os.read(self.master, 65536)
            if not data:
                raise EOFError(description)
            # A PTY read can split even one repaint into several chunks. The stock
            # true-color writer ends each updated frame with a plain SGR reset.
            # Don't mistake half an underlined label for a separate focus stop.
            self.pending.extend(data)
            reset = b"\x1b[0m"
            end = self.pending.rfind(reset)
            if end >= 0:
                end += len(reset)
                self.stream.feed(bytes(self.pending[:end]))
                del self.pending[:end]

    def activate(self, label, expected):
        before = self.visible()
        seen = set()
        while (focused := self.focus()) != label:
            if focused in seen:
                raise AssertionError(f"Tab cycled without reaching {label!r}: {seen}")
            seen.add(focused)
            os.write(self.master, b"\t")
            self.wait(lambda: self.focus() != focused, "Tab did not move visible focus")
            assert self.visible() == before, "focus traversal activated a control"
        os.write(self.master, b"\r")
        self.wait(lambda: expected in self.visible(), f"Enter on {label!r} did not show {expected!r}")


def check_guide(binary):
    with contextlib.ExitStack() as cleanup:
        master, slave = pty.openpty()
        cleanup.callback(os.close, master)
        cleanup.callback(os.close, slave)
        original = termios.tcgetattr(slave)
        terminal = GuideTerminal(master, slave)
        child = subprocess.Popen([binary], stdin=slave, stdout=slave, stderr=slave,
                                 env=dict(os.environ, TERM="xterm-256color"), start_new_session=True)
        try:
            terminal.wait(lambda: OPEN in terminal.visible() and "(selected)" in terminal.visible(),
                          "Home did not show its launcher and selected tab")
            for visit in range(2):
                terminal.activate(OPEN, TITLE)
                terminal.activate("Next text", BODY)
                if visit == 0:
                    terminal.resize(80, 45)
                    terminal.wait(lambda: BODY in terminal.visible(), "resize lost the current guide page")
                terminal.activate("Previous text", TITLE)
                terminal.activate("Back to Home", OPEN)
                assert TITLE not in terminal.visible()
            os.write(master, b"\x03")
            assert child.wait(timeout=5) == 0
            assert termios.tcgetattr(slave) == original, "launcher did not restore terminal attributes"
        finally:
            if child.poll() is None:
                child.kill()
                child.wait()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    check_guide(parser.parse_args().binary.resolve(strict=True))
    print("Guide keyboard traversal, resize, return, reopen and terminal restoration passed.")
