import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))
from validate_connectivity_report import validate

FIXTURE = ROOT / "app/src/test/resources/connectivity-report.txt"
REPORT = FIXTURE.read_text()
SHA = "a" * 40
DIGEST = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
FAILURE = REPORT.replace("TLS=PASSED;ms=1;reason=-", "TLS=FAILED;ms=53;reason=CERTIFICATE_FAILED").replace(
    "HTTPS=PASSED;ms=1", "HTTPS=NOT_RUN;ms=-").replace("http_status=204", "http_status=-")


class ReportTest(unittest.TestCase):
    def test_shared_android_fixture_with_windows_newlines(self):
        self.assertEqual("RESPONSE", validate(REPORT.replace("\n", "\r\n"), SHA, DIGEST, True))
        self.assertEqual("RESPONSE", validate(REPORT.replace("WIFI", "CELLULAR").strip(), SHA, DIGEST, True))
        self.assertEqual("CERTIFICATE_FAILED", validate(FAILURE, SHA, DIGEST))
        self.assertEqual("NETWORK_CHANGED", validate(FAILURE.replace("CERTIFICATE_FAILED", "NETWORK_CHANGED"), SHA, DIGEST))

    def test_rejects_inconsistent_stages_and_injections(self):
        for text in (
            REPORT + "ssid=private\n", REPORT.replace("DNS=", "TLS="), REPORT.replace("WIFI", "example.org"),
            REPORT.replace("ms=1", "ms=01"), REPORT.replace("204", "101"), REPORT.replace("WIFI", "UNKNOWN"),
            REPORT.replace("reason=-", "reason=DNS_FAILED"), REPORT.replace("PASSED", "NOT_RUN"),
            FAILURE.replace("CERTIFICATE_FAILED", "DNS_TIMEOUT"), FAILURE.replace("http_status=-", "http_status=204"),
            FAILURE.replace("NOT_RUN;ms=-", "PASSED;ms=1"), FAILURE.replace("CERTIFICATE_FAILED", "raw.message"),
            REPORT.replace("WIFI", "WIFI\x00"), REPORT.replace("WIFI", "WI\rFI"), REPORT + "\n",
        ):
            with self.subTest(text=text), self.assertRaises(ValueError):
                validate(text, SHA, DIGEST)

    def test_mismatched_identity_and_device_matrix(self):
        for text in (REPORT.replace(SHA, "-"), REPORT.replace(DIGEST, "b" * 64),
                     REPORT.replace("PHYSICAL", "EMULATOR"), REPORT.replace("ARM64", "X86_64"),
                     REPORT.replace("WIFI", "ETHERNET")):
            with self.subTest(text=text), self.assertRaises(ValueError):
                validate(text, SHA, DIGEST, True)

    def test_cli_hashes_supplied_apk_and_never_echoes_report_contents(self):
        with tempfile.TemporaryDirectory() as directory:
            apk = Path(directory) / "test.apk"
            report = Path(directory) / "report.txt"
            command = [sys.executable, str(ROOT / "scripts/validate_connectivity_report.py"),
                       str(report), "--apk", str(apk), "--commit", SHA, "--physical"]
            apk.write_bytes(b"abc")
            report.write_text(REPORT)
            self.assertEqual(0, subprocess.run(command, capture_output=True).returncode)
            apk.write_bytes(b"abcd")
            self.assertEqual(1, subprocess.run(command, capture_output=True).returncode)
            apk.write_bytes(b"abc")
            report.write_text(REPORT + "private.example.org")
            result = subprocess.run(command, capture_output=True)
            self.assertEqual(1, result.returncode)
            self.assertNotIn(b"private", result.stdout + result.stderr)
