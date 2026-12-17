import tempfile
import unittest
import zipfile
from pathlib import Path

from audit_public_apk import audit_apk


class AuditPublicApkTests(unittest.TestCase):
    def test_clean_apk_passes(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            apk = Path(td) / "OnceCar-v1.0.0.apk"
            with zipfile.ZipFile(apk, "w") as zf:
                zf.writestr("AndroidManifest.xml", b"wiki.once.car OnceCar")
                zf.writestr("classes.dex", b"dex\n035\x00CarPlayService")
                zf.writestr("resources.arsc", b"OnceCar v1.0.0")
            self.assertEqual([], audit_apk(apk))

    def test_dirty_apk_is_blocked(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            apk = Path(td) / "dirty.apk"
            with zipfile.ZipFile(apk, "w") as zf:
                zf.writestr("AndroidManifest.xml", "GatewayLogService".encode("utf-16le"))
                zf.writestr("classes.dex", b"dex\n035\x00/v1/logs/batches")
                zf.writestr("assets/cardeck_private_log_seed.json", b"{}")
            findings = audit_apk(apk)
            self.assertTrue(any("GatewayLogService" in item for item in findings))
            self.assertTrue(any("/v1/logs/batches" in item for item in findings))
            self.assertTrue(any("forbidden private asset" in item for item in findings))

    def test_missing_manifest_or_dex_is_blocked(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            apk = Path(td) / "incomplete.apk"
            with zipfile.ZipFile(apk, "w") as zf:
                zf.writestr("resources.arsc", b"empty")
            findings = audit_apk(apk)
            self.assertTrue(any("AndroidManifest.xml missing" in item for item in findings))
            self.assertTrue(any("No classes*.dex" in item for item in findings))


if __name__ == "__main__":
    unittest.main()
