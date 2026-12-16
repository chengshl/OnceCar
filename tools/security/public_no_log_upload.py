#!/usr/bin/env python3
"""Fail closed before any public release of a checkout that retains private upload code.

Run on the *public export tree*, not the private development tree. A clean public
source tree and a separate manifest/DEX/resources/asset audit of its APK are both
required. This check is a source preflight, not proof of clean compiled output.
"""
from pathlib import Path
import sys

ROOT = Path(__file__).resolve().parents[2]
APP = ROOT / "app" / "src"
FORBIDDEN_NAMES = {
    "GatewayLogService.kt", "GatewayLogBuffer.kt", "GatewayLogRuntime.kt",
    "GatewayProbe.kt", "GatewayNetworkRoute.kt", "UnifiedLogBatch.kt",
    "GatewayIdentity.kt", "GatewayDeviceInfo.kt", "GatewayVehicleIdentity.kt",
    "PrivateLogWire.kt", "cardeck_private_log_seed.json"
}
FORBIDDEN_MARKERS = (
    "GatewayLogService", "GatewayLogBuffer", "GatewayProbe", "GatewayLogRuntime",
    "uploadConfirmedSystemLogs", "gatewayReportingSwitch", "uploadSystemLogs",
    "gateway_app_logs", "gateway_log_notification", "cardeck_private_log_seed",
    "update_read_token", "CARDECK_LOG_WRITER_TOKEN", "CARDECK_UPDATE_READ_TOKEN",
    "gitlab." + "once" + ".wiki", "once" + ".wiki:8443", "/v1/logs/batches",
)
def violations(root=APP):
    findings = []
    if not root.is_dir():
        return ["app/src missing"]
    for path in sorted(root.rglob("*")):
        if not path.is_file():
            continue
        rel = path.relative_to(root).as_posix()
        if path.name in FORBIDDEN_NAMES:
            findings.append(rel + ": private upload component")
        if path.suffix.lower() not in {".kt", ".java", ".xml", ".json", ".properties", ".txt", ".aidl"}:
            continue
        text = path.read_text(encoding="utf-8", errors="replace")
        for marker in FORBIDDEN_MARKERS:
            if marker in text:
                findings.append(rel + ": forbidden private implementation marker")
                break
    return findings

if __name__ == "__main__":
    problems = violations()
    if problems:
        print("PUBLIC_NO_LOG_UPLOAD=BLOCKED")
        print("\n".join(problems))
        sys.exit(2)
    print("PUBLIC_NO_LOG_UPLOAD_SOURCE=PASS; compiled APK audit still required")
