import hashlib
import os
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import collect


class BackupTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        paths = patch.multiple(collect, STATE=self.root, DAILY=self.root)
        paths.start()
        self.addCleanup(paths.stop)

    def pair(self, day):
        file = self.root / f"bunch-202612{day}T000000Z.dump.cms"
        file.write_bytes(b"test")
        digest = hashlib.sha256(file.read_bytes()).hexdigest()
        Path(str(file) + ".sha256").write_text(f"{digest}  {file.name}\n")
        return file

    def test_cache_and_broken_newest_pair(self):
        self.pair(20)
        newest = self.pair(21)
        self.assertTrue(collect.latest(self.root)[1])
        with patch.object(hashlib, "file_digest", side_effect=AssertionError):
            self.assertTrue(collect.latest(self.root)[1])
        newest.write_bytes(b"oops")
        self.assertFalse(collect.latest(self.root)[1])
        newest.unlink()
        self.assertFalse(collect.latest(self.root)[1])

    def test_retry_latch(self):
        old = self.pair(20)
        os.utime(old, (1, 1))
        for state, expected in [("auto-restart", 1), ("start", 1), ("dead", 0)]:
            if state == "dead":
                self.pair(21)
            props = f"Result=success\nSubState={state}\nActiveState=activating"
            with patch.object(collect, "run", side_effect=["active", props]):
                self.assertEqual(collect.backup()["backup_failed"], expected)
