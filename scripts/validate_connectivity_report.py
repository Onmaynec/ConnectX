#!/usr/bin/env python3
"""Check a manually copied ConnectX direct HTTPS report against a known commit and APK."""

from __future__ import annotations

import argparse
import hashlib
from pathlib import Path
import re
import sys

STAGES = {
    "DNS": {"INVALID_HOST", "NO_NETWORK", "DNS_TIMEOUT", "DNS_FAILED", "ADDRESS_REJECTED"},
    "TCP": {"TCP_TIMEOUT", "TCP_FAILED"},
    "TLS": {"TLS_TIMEOUT", "TLS_FAILED", "CERTIFICATE_FAILED"},
    "HTTPS": {"HTTP_TIMEOUT", "HTTP_INVALID"},
}
COMMON = {"NETWORK_CHANGED", "CANCELLED", "INTERNAL"}
STEP = re.compile(r"(PASSED|FAILED|NOT_RUN);ms=(-|0|[1-9][0-9]{0,8});reason=([A-Z_]+|-)")
LIMIT = 2048


def validate(text: str, commit: str, apk_sha256: str, physical: bool = False) -> str:
    """Return a closed outcome code. Never echo untrusted input, even for a rejected report."""
    if not re.fullmatch("[a-f0-9]{40}", commit) or commit == "0" * 40:
        raise ValueError("invalid-commit")
    if not re.fullmatch("[a-f0-9]{64}", apk_sha256) or apk_sha256 == "0" * 64:
        raise ValueError("invalid-apk-hash")
    if len(text) > LIMIT or not text.isascii():
        raise ValueError("invalid-format")
    lines = text.replace("\r\n", "\n").removesuffix("\n").split("\n")
    if len(lines) != 14 or lines[:4] != [
        "ConnectX connectivity report schema=2", "scope=direct_https_not_vpn",
        f"source_commit={commit}", f"apk_sha256={apk_sha256}",
    ] or lines[-1] != "claim=observed_response_only":
        raise ValueError("schema-or-build-mismatch")
    if lines[4] not in {"device_class=PHYSICAL", "device_class=EMULATOR", "device_class=UNKNOWN"}:
        raise ValueError("invalid-device-class")
    if not re.fullmatch(r"android_api=(29|[3-9][0-9])", lines[5]):
        raise ValueError("invalid-api")
    if lines[6] not in {"abi_family=ARM64", "abi_family=X86_64", "abi_family=OTHER", "abi_family=UNKNOWN"}:
        raise ValueError("invalid-abi")
    if lines[7] not in {f"transport={kind}" for kind in ("WIFI", "CELLULAR", "ETHERNET", "OTHER", "UNKNOWN")}:
        raise ValueError("invalid-transport")
    if physical and (lines[4] != "device_class=PHYSICAL" or lines[6] != "abi_family=ARM64"
                     or lines[7] not in {"transport=WIFI", "transport=CELLULAR"}):
        raise ValueError("outside-device-matrix")

    failure = None
    for line, (stage, reasons) in zip(lines[8:12], STAGES.items()):
        key, _, value = line.partition("=")
        match = STEP.fullmatch(value)
        if key != stage or not match:
            raise ValueError("invalid-stage")
        status, ms, reason = match.groups()
        if failure:
            if (status, ms, reason) != ("NOT_RUN", "-", "-"):
                raise ValueError("stage-after-failure")
        elif status == "NOT_RUN" or ms == "-":
            raise ValueError("missing-stage")
        elif status == "PASSED":
            if reason != "-":
                raise ValueError("unexpected-reason")
        elif reason not in reasons | COMMON:
            raise ValueError("invalid-reason")
        else:
            failure = reason
    if lines[7] == "transport=UNKNOWN" and failure not in {"NO_NETWORK", "INVALID_HOST", "INTERNAL", "CANCELLED"}:
        raise ValueError("missing-transport")
    if failure in {"NO_NETWORK", "INVALID_HOST"} and lines[7] != "transport=UNKNOWN":
        raise ValueError("unexpected-transport")
    if failure:
        if lines[12] != "http_status=-":
            raise ValueError("status-after-failure")
        return failure
    if not re.fullmatch(r"http_status=[2-5][0-9]{2}", lines[12]):
        raise ValueError("invalid-http-status")
    return "RESPONSE"


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("report", type=Path)
    parser.add_argument("--commit", required=True, help="full commit of the tested release")
    parser.add_argument("--apk", required=True, type=Path, help="original single APK installed on the device")
    parser.add_argument("--physical", action="store_true", help="require declared physical ARM64 on Wi-Fi or cellular")
    args = parser.parse_args()
    try:
        with args.report.open("rb") as stream:
            text = stream.read(LIMIT + 1).decode("ascii")
        digest = hashlib.sha256()
        with args.apk.open("rb") as stream:
            for block in iter(lambda: stream.read(1024 * 1024), b""):
                digest.update(block)
        result = validate(text, args.commit, digest.hexdigest(), args.physical)
    except (OSError, UnicodeError):
        print("Cannot read report or APK", file=sys.stderr)
        return 2
    except ValueError as error:
        print(f"Rejected: {error}", file=sys.stderr)
        return 1
    print(f"Schema and build match. Observed outcome: {result}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
