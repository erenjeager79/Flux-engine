#!/usr/bin/env python3
"""Fail-closed JUnit XML test-report gate (P18 section 05, task F0.3).

Counts <testcase> elements across TEST-*.xml reports in the given
directories, rejects any failure/error/skipped case, and enforces a
minimum total test count so silent test loss fails the build.

Adapted from the P18 reference script: wrapped in main() for
testability; CLI and pass/fail semantics unchanged.
"""

import argparse
import collections
import sys
import xml.etree.ElementTree as ET
from pathlib import Path


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Validate JUnit test reports against a minimum count."
    )
    parser.add_argument("directories", nargs="+", type=Path)
    parser.add_argument("--minimum", type=int, required=True)
    args = parser.parse_args()

    if args.minimum < 1:
        raise SystemExit("Minimum must be positive")

    reports = set()
    for directory in args.directories:
        if not directory.is_dir():
            raise SystemExit(f"Missing test directory: {directory}")
        reports.update(
            path.resolve() for path in directory.rglob("TEST-*.xml")
        )

    if not reports:
        raise SystemExit("No test reports found")

    total = 0
    failed = 0
    errors = 0
    skipped = 0
    classes = collections.Counter()

    for report in sorted(reports):
        try:
            root = ET.parse(report).getroot()
        except ET.ParseError as exc:
            raise SystemExit(f"Malformed XML: {report}: {exc}") from exc

        for case in root.iter("testcase"):
            total += 1
            class_name = case.get("classname", "UNKNOWN")
            classes[class_name] += 1
            if case.find("failure") is not None:
                failed += 1
            if case.find("error") is not None:
                errors += 1
            if case.find("skipped") is not None:
                skipped += 1

    print(f"Reports: {len(reports)}")
    print(f"Tests: {total}")
    print(f"Failures: {failed}")
    print(f"Errors: {errors}")
    print(f"Skipped: {skipped}")
    for name, count in sorted(classes.items()):
        print(f"{name}: {count}")

    if total < args.minimum:
        print(
            "ERROR: Unexpected test-count regression",
            file=sys.stderr,
        )
        return 1

    if failed or errors or skipped:
        print(
            "ERROR: Test verification failed",
            file=sys.stderr,
        )
        return 1

    print("PASS: Test report gate")
    return 0


if __name__ == "__main__":
    sys.exit(main())
