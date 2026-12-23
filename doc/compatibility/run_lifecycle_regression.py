#!/usr/bin/env python3
"""Run identical lifecycle tests against a local Git ref without installing artifacts or switching branches."""
import argparse
import hashlib
import json
import subprocess
import tarfile
import tempfile
from pathlib import Path

SHARED_TESTS = [
    "lb-driver/src/test/java/com/netease/nim/lbd/RemoteConnectionLifecycleTest.java",
    "lb-driver/src/test/java/com/netease/nim/lbd/TrackingJdbcDriver.java",
    "lb-driver/src/test/java/com/netease/nim/lbd/test/MockConfigServer.java",
    "lb-driver-druid/src/test/java/com/netease/nim/lbd/LBConnectionLifecycleTest.java",
]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--ref", required=True, help="local Git ref to test, e.g. feature-v1.0.2")
    parser.add_argument("--maven", default="mvnJDK8")
    parser.add_argument("--full-verify", action="store_true", help="run the entire reactor; use --maven mvnJDK21")
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    root = Path(__file__).resolve().parents[2]
    revision = subprocess.check_output(["git", "rev-parse", args.ref + "^{commit}"], cwd=root, text=True).strip()
    output = args.output.resolve()
    output.mkdir(parents=True, exist_ok=True)
    command = [args.maven, "-pl", "lb-driver,lb-driver-druid", "-am",
               "-Dtest=RemoteConnectionLifecycleTest,LBConnectionLifecycleTest",
               "-Dsurefire.failIfNoSpecifiedTests=false", "test", "-q"]
    if args.full_verify:
        command = [args.maven, "clean", "verify", "-q"]
    fingerprints = {name: hashlib.sha256((root / name).read_bytes()).hexdigest() for name in SHARED_TESTS}
    with tempfile.TemporaryDirectory(prefix="lbd-lifecycle-") as temporary:
        snapshot = Path(temporary)
        archive = output / "source.tar"
        with archive.open("wb") as stream:
            subprocess.run(["git", "archive", revision], cwd=root, stdout=stream, check=True)
        with tarfile.open(archive) as stream:
            stream.extractall(snapshot, filter="data")
        archive.unlink()
        for name in SHARED_TESTS:
            target = snapshot / name
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes((root / name).read_bytes())
        with (output / "maven.log").open("w") as log:
            completed = subprocess.run(command, cwd=snapshot, stdout=log, stderr=subprocess.STDOUT)
        import xml.etree.ElementTree as ET
        suites = []
        for report in sorted(snapshot.glob("*/target/surefire-reports/TEST-*.xml")):
            suite = ET.parse(report).getroot()
            suites.append({key: suite.get(key) for key in ["name", "tests", "failures", "errors", "skipped"]})
            (output / report.name).write_bytes(report.read_bytes())
        result = {"ref": args.ref, "revision": revision, "command": command,
                  "exitCode": completed.returncode, "suites": suites, "sharedTestSha256": fingerprints,
                  "scope": "real provider/manager/Druid; mock HTTP configuration and physical JDBC faults"}
        (output / "result.json").write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n")
        print(json.dumps(result, ensure_ascii=False, indent=2))
        return completed.returncode


if __name__ == "__main__":
    raise SystemExit(main())
