#!/usr/bin/env python3
"""Fail CI when a mandatory XML security test did not run, or ran and was skipped.

Gradle reports a skipped test as a pass. The XML security suite checks security properties, so an
Assume/@Ignore, a deleted class or a filter that selects nothing must turn the build red instead of
quietly shrinking the suite.

Usage: verify-security-test-reports.py [RESULTS_DIR ...]   (default: build/test-results)
Reads the JUnit XML of every test* variant directory below each RESULTS_DIR.
"""
import glob
import os
import sys
import xml.etree.ElementTree as ET

# Every test class in these packages is a mandatory security test.
MANDATORY_PACKAGES = (
    "eu.siacs.conversations.xmpp.xml.security.",
    "eu.siacs.conversations.xml.",
)

# Mandatory test classes outside those packages (stream rejection and terminal state).
MANDATORY_CLASSES = (
    "eu.siacs.conversations.services.XmppReconnectLifecycleTest",
)

# Classes whose absence means the suite was thinned out, whatever else ran.
REQUIRED_CLASSES = MANDATORY_CLASSES + (
    "eu.siacs.conversations.xmpp.xml.security.StrictXmlTokenReaderTest",
    "eu.siacs.conversations.xmpp.xml.security.FuzzCorpusReplayTest",
    "eu.siacs.conversations.xmpp.xml.security.fuzz.ChunkedInvariantsTest",
    "eu.siacs.conversations.xmpp.xml.security.fuzz.PublicFixtureManifestTest",
    "eu.siacs.conversations.xmpp.xml.security.fuzz.FragmentationTest",
)

# Mandatory test methods inside classes outside the package-scoped suites. A class running with
# one of these deleted would otherwise go unnoticed, silently shrinking the security coverage.
MANDATORY_METHODS = {
    "eu.siacs.conversations.services.XmppReconnectLifecycleTest": (
        "xmlProtocolRejectionIsTerminalStreamErrorAndClosesTransport",
        "lateXmlProtocolRejectionAfterDeadlineDoesNotOverwriteTimeout",
        "invalidStanzaNeverReachesTheConnectionAndTheStreamIsRejected",
        "reconnectionNeverInheritsReaderStateFromAFailedAttempt",
    ),
}

# Private reproducers are replayed on purpose, outside the public run (see fuzzing/INVARIANTS.md).
PRIVATE_CLASS_SUFFIX = ".PrivateSecurityRegressionTest"


def error(message):
    print(f"::error::{message}")


def main(argv):
    roots = argv[1:] or ["build/test-results"]
    variants = sorted(
        d
        for root in roots
        for d in glob.glob(os.path.join(root, "test*UnitTest"))
        if os.path.isdir(d)
    )

    if not variants:
        error(f"no unit test results found below {', '.join(roots)}")
        return 1

    problems = 0

    required_variants = {
        "testConversationsFreeDebugUnitTest",
        "testConversationsFreeReleaseUnitTest",
    }

    actual_variants = {
        os.path.basename(variant) for variant in variants
    }

    for missing in sorted(required_variants - actual_variants):
        error(f"mandatory test variant missing: {missing}")
        problems += 1

    for variant in variants:
        classes = {}
        skipped_elsewhere = []

        for path in sorted(glob.glob(os.path.join(variant, "TEST-*.xml"))):
            suite = ET.parse(path).getroot()
            name = suite.get("name")
            test_names = [tc.get("name") for tc in suite.iter("testcase")]
            skipped = [
                tc.get("name")
                for tc in suite.iter("testcase")
                if tc.find("skipped") is not None
            ]
            classes[name] = (
                int(suite.get("tests")),
                int(suite.get("failures")) + int(suite.get("errors")),
                skipped,
                test_names,
            )

        label = os.path.basename(variant)
        security = {
            n: v
            for n, v in classes.items()
            if n.startswith(MANDATORY_PACKAGES) or n in MANDATORY_CLASSES
        }

        for name, (tests, failed, skipped, _) in sorted(security.items()):
            if tests == 0:
                error(f"{label}: {name} ran no tests")
                problems += 1
            if failed:
                error(f"{label}: {name} has {failed} failing test(s)")
                problems += 1
            if skipped:
                error(
                    f"{label}: {name} skipped {len(skipped)} mandatory test(s): "
                    + ", ".join(skipped)
                )
                problems += 1

        for name in REQUIRED_CLASSES:
            if name not in classes:
                error(f"{label}: mandatory test class did not run: {name}")
                problems += 1

        for name, methods in MANDATORY_METHODS.items():
            if name not in classes:
                continue  # already reported by the REQUIRED_CLASSES check above
            _, _, skipped, test_names = classes[name]
            for method in methods:
                if method not in test_names:
                    error(f"{label}: {name} missing mandatory test: {method}")
                    problems += 1
                elif method in skipped:
                    error(f"{label}: {name} skipped mandatory test: {method}")
                    problems += 1

        for name in classes:
            if name.endswith(PRIVATE_CLASS_SUFFIX):
                error(f"{label}: private suite {name} ran in the public build")
                problems += 1

        for name, (_, _, skipped, _) in classes.items():
            if skipped and name not in security:
                skipped_elsewhere.append(f"{name} ({len(skipped)})")
        if skipped_elsewhere:
            print(f"::warning::{label}: skipped outside the security suite: "
                  + ", ".join(sorted(skipped_elsewhere)))

        total = sum(v[0] for v in security.values())
        print(f"{label}: {len(security)} mandatory test classes, {total} tests")

    if problems:
        error(f"{problems} problem(s) in the XML security test results")
        return 1

    print("XML security tests: all mandatory classes ran, none skipped")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
