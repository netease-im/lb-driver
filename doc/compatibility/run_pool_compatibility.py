#!/usr/bin/env python3
"""Run fake-backend connection-pool checks without adding Maven dependencies to lb-driver."""

import argparse
import concurrent.futures
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile


COMMON_JARS = [
    "org/slf4j/slf4j-api/2.0.18/slf4j-api-2.0.18.jar",
    "mysql/mysql-connector-java/5.1.30/mysql-connector-java-5.1.30.jar",
]
POOLS = {
    "hikari": ("com/zaxxer/HikariCP", "HikariCP", {
        version: [] for version in ["2.7.9", "3.4.5", "4.0.3", "5.1.0", "6.3.3", "7.0.2"]
    }),
    "dbcp1": ("commons-dbcp/commons-dbcp", "commons-dbcp", {"1.4": [
        "commons-pool/commons-pool/1.5.4/commons-pool-1.5.4.jar",
        "commons-logging/commons-logging/1.1.1/commons-logging-1.1.1.jar",
    ]}),
    "dbcp2": ("org/apache/commons/commons-dbcp2", "commons-dbcp2", {}),
    "tomcat": ("org/apache/tomcat/tomcat-jdbc", "tomcat-jdbc", {}),
    "c3p0": ("com/mchange/c3p0", "c3p0", {}),
    "druid": ("com/alibaba/druid", "druid", {"1.2.28": []}),
}
for version, pool_version, logging_version in [
    ("2.0.1", "2.2", "1.1.3"), ("2.1.1", "2.4.2", "1.2"),
    ("2.2.0", "2.5.0", "1.2"), ("2.5.0", "2.6.0", "1.2"),
    ("2.9.0", "2.10.0", "1.2"), ("2.13.0", "2.12.0", "1.3.4"),
]:
    POOLS["dbcp2"][2][version] = [
        f"org/apache/commons/commons-pool2/{pool_version}/commons-pool2-{pool_version}.jar",
        f"commons-logging/commons-logging/{logging_version}/commons-logging-{logging_version}.jar",
    ]
for version in ["8.0.32", "9.0.31", "9.0.46"]:
    POOLS["tomcat"][2][version] = [
        f"org/apache/tomcat/tomcat-juli/{version}/tomcat-juli-{version}.jar",
    ]
for version, commons_version in [
    ("0.9.2.1", "0.2.3.4"), ("0.9.5.2", "0.2.11"), ("0.9.5.5", "0.2.19"),
]:
    POOLS["c3p0"][2][version] = [
        f"com/mchange/mchange-commons-java/{commons_version}/mchange-commons-java-{commons_version}.jar",
    ]
CASES = [
    ("business", "08", "sql"), ("business", "ob", "sql"),
    ("borrow", "08", "sql"), ("creation", "08", "sql"),
    ("business", "08", "default"), ("business", "ob", "default"),
    ("healthy", "08", "default"),
]


def executable(name):
    java_home = os.environ.get("JAVA_HOME")
    candidate = Path(java_home) / "bin" / name if java_home else None
    if candidate and candidate.exists():
        return str(candidate)
    found = shutil.which(name)
    if not found:
        raise RuntimeError(f"Cannot locate {name}; set JAVA_HOME to JDK 21")
    return found


def run_case(args, classes, job):
    pool, version, scenario, error, validation = job
    group, artifact, extras = POOLS[pool]
    jars = [args.m2_repo / f"{group}/{version}/{artifact}-{version}.jar"]
    jars += [args.m2_repo / relative for relative in extras[version] + COMMON_JARS]
    row = dict(pool=pool, version=version, scenario=scenario, error=error, validation=validation)
    missing = [str(path) for path in jars if not path.exists()]
    if missing:
        return dict(row, status="missing-dependency", detail=missing)
    classpath = os.pathsep.join(str(path) for path in [args.lb_driver, classes] + jars)
    command = [
        executable("java"), "-cp", classpath, "PoolCompatibilityProbe",
        pool, scenario, error, validation,
    ]
    try:
        result = subprocess.run(command, capture_output=True, text=True, timeout=args.timeout)
    except subprocess.TimeoutExpired:
        return dict(row, status="timeout")
    line = next((line for line in result.stdout.splitlines() if line.startswith("RESULT ")), None)
    if result.returncode or not line:
        return dict(row, status="execution-failed", detail=result.stderr[-6000:])
    for key, value in re.findall(
        r"(injected|commitsRejected|healthyQueries|logical|physical|actualOpen)=(\d+)", line
    ):
        row[key] = int(value)
    expected = 0 if scenario == "healthy" else 3 if scenario == "creation" else 20
    row["coverageComplete"] = row.get("injected") == expected
    if scenario == "business":
        row["commitCheckComplete"] = row.get("commitsRejected") == expected
    row["status"] = "completed" if row["coverageComplete"] else "incomplete-injection"
    if row.get("commitCheckComplete") is False:
        row["status"] = "commit-check-failed"
    if scenario in ("healthy", "borrow") and row.get("healthyQueries") != 20:
        row["status"] = "healthy-query-check-failed"
    return row


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--lb-driver", type=Path, required=True, help="Driver jar or target/classes")
    parser.add_argument("--m2-repo", type=Path, default=Path.home() / ".m2/repository")
    parser.add_argument("--pool", action="append", choices=POOLS, help="Repeat to select pools; default: all")
    parser.add_argument("--version", help="Select one version; requires exactly one --pool")
    parser.add_argument("--validation", choices=["sql", "default"], help="Limit validation mode")
    parser.add_argument("--workers", type=int, default=3)
    parser.add_argument("--timeout", type=float, default=30)
    parser.add_argument("--output", type=Path, help="Optional JSON result path")
    parser.add_argument("--require-clean", action="store_true", help="Fail if completed checks retain connections")
    args = parser.parse_args()
    args.lb_driver = args.lb_driver.resolve()
    if not args.lb_driver.exists():
        parser.error("--lb-driver does not exist")
    selected = args.pool or list(POOLS)
    if args.version and (len(selected) != 1 or args.version not in POOLS[selected[0]][2]):
        parser.error("--version must select a supported version of exactly one --pool")
    if args.workers < 1:
        parser.error("--workers must be positive")
    jobs = [
        (pool, version, scenario, error, validation)
        for pool in selected for version in ([args.version] if args.version else POOLS[pool][2])
        for scenario, error, validation in CASES
        if not args.validation or validation == args.validation
    ]
    with tempfile.TemporaryDirectory(prefix="lb-driver-pool-compat-") as temporary:
        classes = Path(temporary)
        source = Path(__file__).with_name("PoolCompatibilityProbe.java")
        subprocess.run([
            executable("javac"), "--release", "8", "-cp", str(args.lb_driver),
            "-d", str(classes), str(source),
        ], check=True)
        results = []
        with concurrent.futures.ThreadPoolExecutor(max_workers=args.workers) as executor:
            for row in executor.map(lambda job: run_case(args, classes, job), jobs):
                results.append(row)
                print(json.dumps(row, ensure_ascii=False), flush=True)
    if args.output:
        args.output.write_text(json.dumps(results, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    failed = any(row["status"] != "completed" for row in results)
    retained = any(
        row.get("logical", 0) or row.get("physical", 0) or row.get("actualOpen", 3) != 3
        for row in results
    )
    return int(failed or args.require_clean and retained)


if __name__ == "__main__":
    raise SystemExit(main())
