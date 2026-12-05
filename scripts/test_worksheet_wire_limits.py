"""Guard app-side worksheet bounds against the canonical frozen exporter."""
from pathlib import Path
import re
import unittest


ROOT = Path(__file__).resolve().parents[1]
CONSUMER = ROOT / "native/alldoc-app/src/worksheet.rs"
EXPORTER = ROOT / "native/render/core/src/sheets/reader_impl.rs"


class WorksheetWireLimits(unittest.TestCase):
    def test_wire_bounds_match_frozen_exporter(self):
        consumer, exporter = (path.read_text(encoding="utf-8") for path in (CONSUMER, EXPORTER))
        for name, expected in (("ROWS", 16_384), ("COLUMNS", 512)):
            with self.subTest(bound=name):
                app = re.findall(rf"^const WIRE_MAX_{name}: u32 = ([0-9_]+);$", consumer, re.M)
                frozen = re.findall(rf"^pub const {name}: u32 = ([0-9_]+);$", exporter, re.M)
                self.assertEqual([int(n) for n in app], [expected], "worksheet consumer")
                self.assertEqual([int(n) for n in frozen], [expected], "frozen exporter")


if __name__ == "__main__":
    unittest.main()
