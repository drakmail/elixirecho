"""The recorded data for the Go port must describe the present Python code."""

import json
import unittest
from pathlib import Path

from golden import Golden

FILE = Path(__file__).resolve().parent / "push/testdata/golden.json"


class GoldenTest(unittest.TestCase):
    def test_python_still_does_what_was_recorded(self):
        recorded = json.loads(FILE.read_bytes())
        again = json.loads(json.dumps(Golden.replay(recorded)))
        self.assertEqual(set(again), set(recorded))
        for name in recorded:
            with self.subTest(section=name):
                self.assertTrue(again[name] == recorded[name], "The outputs have changed")


if __name__ == "__main__":
    unittest.main()
