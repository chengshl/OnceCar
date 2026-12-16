#!/usr/bin/env python3
"""Fail-closed compiled APK audit for public GitHub releases.

Verifies that a built public APK contains no private log upload classes,
services, private update feeds, private domains, seed configs, or credential markers
across assets, AndroidManifest.xml, resources.arsc, and DEX bytecode.
"""
from __future__ import annotations

import argparse
import sys
import zipfile
from pathlib import Path

PRIVATE_DOMAIN_ASCII = "once" + "." + "wiki"
FORBIDDEN_ASSET_NAMES = {
    "cardeck_private_log_seed.json",
}
FORBIDDEN_MARKERS = (
    "GatewayLogService",
    "GatewayLogBuffer",
    "GatewayLogRuntime",
    "GatewayProbe",
    "GatewayIdentity",
    "GatewayDeviceInfo",
    "GatewayVehicleIdentity",
    "GatewayNetworkRoute",
    "UnifiedLogBatch",
    "PrivateLogWire",
    "PrivateUpdateFeed",
    "GitLabReleaseFeed",
    "EntryConfigActivity",
    "uploadConfirmedSystemLogs",
    "gatewayReportingSwitch",
    "cardeck_private_log_seed",
    "CARDECK_LOG_WRITER_TOKEN",
    "CARDECK_UPDATE_READ_TOKEN",
    "update_read_token",
    "/v1/logs/batches",
    "gitlab." + PRIVATE_DOMAIN_ASCII,
    PRIVATE_DOMAIN_ASCII + ":8443",
)


def audit_apk(apk_path: Path) -> list[str]:
    findings: list[str] = []
    if not apk_path.is_file():
        return [f"APK file not found: {apk_path}"]

    with zipfile.ZipFile(apk_path, "r") as zf:
        names = zf.namelist()
        if "AndroidManifest.xml" not in names:
            findings.append("AndroidManifest.xml missing from APK")
        dex_files = [n for n in names if n.startswith("classes") and n.endswith(".dex")]
        if not dex_files:
            findings.append("No classes*.dex found in APK")

        for name in names:
            base = Path(name).name
            if name.startswith("assets/") and (
                base in FORBIDDEN_ASSET_NAMES or "private_log" in base.lower() or "seed" in base.lower()
            ):
                findings.append(f"{name}: forbidden private asset")

        scan_targets = [
            n
            for n in names
            if n == "AndroidManifest.xml"
            or n == "resources.arsc"
            or (n.startswith("classes") and n.endswith(".dex"))
            or n.startswith("assets/")
        ]

        marker_bytes = [
            (m, m.encode("ascii"), m.encode("utf-16le"))
            for m in FORBIDDEN_MARKERS
        ]
        for entry in scan_targets:
            data = zf.read(entry)
            for marker, b_ascii, b_utf16 in marker_bytes:
                if b_ascii in data or b_utf16 in data:
                    findings.append(f"{entry}: contains forbidden private marker ({marker})")
    return findings


def main() -> int:
    parser = argparse.ArgumentParser(description="Audit a compiled public OnceCar APK.")
    parser.add_argument("apk", type=Path, help="Path to the APK file to audit")
    args = parser.parse_args()

    findings = audit_apk(args.apk)
    if findings:
        print("PUBLIC_APK_AUDIT=BLOCKED")
        for item in findings:
            print(f"  - {item}")
        return 2
    print(f"PUBLIC_APK_AUDIT=PASS apk={args.apk.name}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
