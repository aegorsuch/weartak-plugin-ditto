import tempfile
import unittest
import zipfile
from pathlib import Path

from ci.apk_identity_canary import CANARY, verify_apk


class ApkIdentityCanaryTest(unittest.TestCase):
    def test_detects_canary_across_chunks_in_compressed_entry(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "test.apk"
            with zipfile.ZipFile(path, "w", zipfile.ZIP_DEFLATED) as apk:
                apk.writestr("classes.dex", b"x" * 65530 + CANARY)
            with self.assertRaisesRegex(ValueError, "classes.dex"):
                verify_apk(path)

    def test_accepts_clean_apk_and_rejects_missing_dex(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "test.apk"
            with zipfile.ZipFile(path, "w", zipfile.ZIP_DEFLATED) as apk:
                apk.writestr("classes.dex", b"no identity")
            verify_apk(path)
            with zipfile.ZipFile(path, "w") as apk:
                apk.writestr("assets/example", b"no dex")
            with self.assertRaisesRegex(ValueError, "missing classes.dex"):
                verify_apk(path)


if __name__ == "__main__":
    unittest.main()
