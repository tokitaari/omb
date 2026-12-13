#!/usr/bin/env python3
"""Compare two OpenSCAP result files (before and after the omb_rhel role) and list broken rules.

A rule is broken when it passed before and fails (or gives an error) after. Waived rules are not
in the results: e2e/rhel/cis-tailoring.xml turns them off.

Usage: cis-compare.py BEFORE.xml AFTER.xml
Exit code: 0 no broken rules, 1 broken rules, 2 the files cannot be read.
Tests: e2e/rhel/tests/test_cis_compare.py (T-205).
"""
import argparse
import sys
import xml.etree.ElementTree as ET

NS = "{http://checklists.nist.gov/xccdf/1.2}"
BAD = {"fail", "error"}


def rule_results(path):
    results = {}
    for element in ET.parse(path).getroot().iter(NS + "rule-result"):
        results[element.get("idref")] = element.findtext(NS + "result")
    return results


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("before")
    parser.add_argument("after")
    args = parser.parse_args()
    try:
        before, after = rule_results(args.before), rule_results(args.after)
    except (OSError, ET.ParseError) as e:
        print(f"ERROR: {e}", file=sys.stderr)
        return 2
    broken = sorted(rule for rule, result in before.items()
                    if result == "pass" and after.get(rule) in BAD)
    for rule in broken:
        print(f"BROKEN: {rule} (pass before, {after[rule]} after)")
    passed = sum(1 for result in after.values() if result == "pass")
    failed = sum(1 for result in after.values() if result in BAD)
    print(f"{len(broken)} rules broken; after: {passed} pass, {failed} fail or error")
    return 1 if broken else 0


if __name__ == "__main__":
    sys.exit(main())
