"""Exercise compact recovery in the real terminal. Run with the linked alldoc-terminal binary."""
import argparse
import contextlib
import os
from pathlib import Path
import pty
import subprocess
import tempfile
import termios

from terminal_guide_pty import BODY, GuideTerminal, TITLE


def check_recovery(binary, guide):
    with tempfile.TemporaryDirectory() as directory, contextlib.ExitStack() as cleanup:
        missing = Path(directory) / "absent.rtf"
        master, slave = pty.openpty()
        cleanup.callback(os.close, master)
        cleanup.callback(os.close, slave)
        original = termios.tcgetattr(slave)
        term = GuideTerminal(master, slave)
        term.resize(80, 45)
        child = subprocess.Popen([binary, "--open", guide, "--open", missing],
                                 stdin=slave, stdout=slave, stderr=slave,
                                 env=dict(os.environ, TERM="xterm-256color"), start_new_session=True)
        try:
            term.wait(lambda: TITLE in term.visible(), "the bundled RTF did not open")
            term.activate("Next text", BODY)
            term.activate("Back to Home", "(selected)")
            term.activate("Open a document", "Document not found.")
            term.resize(60, 1)
            term.wait(lambda: "Document not found." in term.visible() and "Back to document" in term.visible(),
                      "one-row recovery must show both the reason and the way back")
            if term.focus() != "Back to document":
                os.write(master, b"\t")
                term.wait(lambda: term.focus() == "Back to document", "Tab did not focus Back")
            print("60x1:", term.screen.display[0].rstrip())
            os.write(master, b"\r")
            term.wait(lambda: "Document not found." not in term.visible(), "Enter did not dismiss the failure")
            term.resize(80, 45)
            term.wait(lambda: BODY in term.visible(), "Back did not restore the previous reading position")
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
    options = parser.parse_args()
    assets = Path(__file__).resolve().parents[3] / "app/src/main/assets/examples/office"
    check_recovery(options.binary.resolve(strict=True), assets / "office-guide.rtf")
