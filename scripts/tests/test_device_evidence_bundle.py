from __future__ import annotations

import sys
import subprocess
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from validate_device_evidence_bundle import validate  # noqa: E402

VALID = """ConnectX v0.3.0-alpha.7 — physical device evidence bundle
schema_version=1
source_commit=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
apk_sha256=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb
device_class=PHYSICAL
android_api=35
abi_family=ARM64
native_lifecycle=PASS
external_evidence_loopback=PASS
fd_budget_gate=PASS
restricted_network_manual=REQUIRED
claim=readiness-only-not-restricted-network-proof
"""


class DeviceEvidenceBundleTest(unittest.TestCase):
    def test_valid_bundle_is_accepted(self) -> None:
        self.assertEqual([], validate(VALID))

    def test_emulator_and_non_arm64_are_rejected(self) -> None:
        text = VALID.replace("device_class=PHYSICAL", "device_class=EMULATOR")
        text = text.replace("abi_family=ARM64", "abi_family=X86_64")
        errors = validate(text)
        self.assertIn("device-not-physical", errors)
        self.assertIn("device-not-arm64", errors)

    def test_malformed_api_and_zero_hashes_are_rejected(self) -> None:
        for api in ("²9", "٣٥", "035", "28"):
            with self.subTest(api=api):
                self.assertNotEqual([], validate(VALID.replace("android_api=35", f"android_api={api}")))
        self.assertNotEqual([], validate(VALID.replace("a" * 40, "0" * 40)))
        self.assertNotEqual([], validate(VALID.replace("b" * 64, "0" * 64)))

    def test_subsequent_bundle_versions_are_accepted(self) -> None:
        for version in ("alpha.8", "alpha.9"):
            self.assertEqual([], validate(VALID.replace("alpha.7", version)))
        self.assertEqual([], validate(VALID.replace("0.3.0-alpha.7", "0.4.0-alpha.1")))
        self.assertEqual([], validate(VALID.replace("0.3.0-alpha.7", "0.4.0-alpha.2")))
        self.assertEqual([], validate(VALID.replace("0.3.0-alpha.7", "0.4.0-alpha.3")))
        self.assertEqual([], validate(VALID.replace("0.3.0-alpha.7", "0.4.0-alpha.4")))

    def test_collector_refuses_existing_directory_and_symlink(self) -> None:
        script = Path(__file__).resolve().parents[1] / "collect-alpha7-physical-evidence.sh"
        with tempfile.TemporaryDirectory() as temporary:
            output = Path(temporary) / "existing"
            output.mkdir()
            sentinel = output / "keep.txt"
            sentinel.write_text("do not remove")
            link = Path(temporary) / "link"
            link.symlink_to(output, target_is_directory=True)
            dangling = Path(temporary) / "dangling"
            dangling.symlink_to(Path(temporary) / "missing", target_is_directory=True)
            for path in (output, link, dangling):
                result = subprocess.run(["bash", str(script), str(path)], capture_output=True, text=True)
                self.assertEqual(2, result.returncode)
                self.assertIn("already exists", result.stderr)
                self.assertEqual("do not remove", sentinel.read_text())
            self.assertTrue(link.is_symlink())
            self.assertTrue(dangling.is_symlink())

    def test_unknown_field_is_rejected(self) -> None:
        errors = validate(VALID + "extra=value\n")
        self.assertTrue(any(error.startswith("unknown-key:") for error in errors))

    def test_identifiers_targets_and_credentials_are_rejected(self) -> None:
        mutations = (
            VALID.replace("claim=", "serial=ABC123\nclaim="),
            VALID.replace("claim=", "model=Pixel\nclaim="),
            VALID.replace("claim=", "target=93.184.216.34\nclaim="),
            VALID.replace("claim=", "target=blocked.example.org\nclaim="),
            VALID.replace("claim=", "authorization=Bearer secret\nclaim="),
        )
        for text in mutations:
            self.assertNotEqual([], validate(text))


if __name__ == "__main__":
    unittest.main()
