#!/usr/bin/env python3
"""Turn the test ids Auryn selected for a pull request into Maven arguments, one per line.

Usage: auryn_tests.py <tests-file> [<repo-root>]

<tests-file> holds one id per line, as FalkorDB/auryn-test-impact writes them for JUnit:
`src/test/java/com/falkordb/GraphAPIIT.java::GraphAPIIT::testCreate` (`::Outer::Inner::method` for a
nested class, `::Class` for a whole class). Unit tests (*Test, Surefire) become `-Dtest=` and
integration tests (*IT, Failsafe) `-Dit.test=`, as `pkg.Class#m1+m2,pkg.Other`, the package read from
each file's `package` line.

Exits with 3 (and prints nothing) when an id can't be placed -- a file that's gone or named like
neither kind of test -- so the caller runs the whole suite rather than skip something.
"""

import os
import re
import sys

PACKAGE = re.compile(r"^\s*package\s+([\w.]+)\s*;", re.MULTILINE)
# Surefire's and Failsafe's default includes (the pom keeps them)
UNIT = re.compile(r"^(Test\w*|\w*Test|\w*Tests|\w*TestCase)$")
INTEGRATION = re.compile(r"^(IT\w*|\w*IT|\w*ITCase)$")
RUN_ALL = 3
NONE_SELECTED = "AurynNoTestSelected"


class Unplaced(Exception):
    pass


def _package(path, cache):
    if path not in cache:
        try:
            with open(path, encoding="utf-8") as fh:
                m = PACKAGE.search(fh.read(8192))
        except OSError as e:
            raise Unplaced(f"{path}: {e}") from e
        cache[path] = m.group(1) + "." if m else ""
    return cache[path]


def maven_args(ids, root="."):
    """The ids -> Maven arguments. Raises Unplaced for an id it can't turn into a test filter."""
    selected = {"unit": {}, "it": {}}  # kind -> {class: [methods] or None for the whole class}
    packages = {}
    for rid in ids:
        rid = rid.strip()
        if not rid:
            continue
        path, *names = rid.split("::")
        if not path.endswith(".java") or not names:
            raise Unplaced(f"not a Java test id: {rid}")
        stem = os.path.basename(path)[: -len(".java")]
        kind = "it" if INTEGRATION.match(stem) else "unit" if UNIT.match(stem) else None
        if kind is None:
            raise Unplaced(f"{path} is named like neither a *Test nor an *IT: {rid}")
        pkg = _package(os.path.join(root, path), packages)
        classes, method = (names[:-1], names[-1]) if len(names) > 1 else (names, None)
        cls = pkg + "$".join(classes)
        methods = selected[kind].setdefault(cls, [])
        if method is None:
            selected[kind][cls] = None
        elif methods is not None and method not in methods:
            methods.append(method)

    def spec(classes):
        return ",".join(c if m is None else c + "#" + "+".join(m) for c, m in classes.items())

    unit, it = selected["unit"], selected["it"]
    if not unit and not it:
        return ["-DskipTests", "-DskipITs"]
    args = []
    # Surefire has no skip of its own (skipTests skips Failsafe too): a filter matching nothing
    args.append("-Dtest=" + (spec(unit) if unit else NONE_SELECTED))
    args.append("-Dsurefire.failIfNoSpecifiedTests=false")
    if it:
        args += ["-Dit.test=" + spec(it), "-Dfailsafe.failIfNoSpecifiedTests=false"]
    else:
        args.append("-DskipITs")
    return args


def main(argv):
    if len(argv) not in (2, 3):
        print(__doc__.strip().splitlines()[2], file=sys.stderr)
        return 2
    with open(argv[1], encoding="utf-8") as fh:
        ids = fh.read().splitlines()
    try:
        args = maven_args(ids, argv[2] if len(argv) == 3 else ".")
    except Unplaced as e:
        print(f"auryn_tests: {e}; running the whole suite", file=sys.stderr)
        return RUN_ALL
    print("\n".join(args))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
