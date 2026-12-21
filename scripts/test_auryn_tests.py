"""Unit tests for auryn_tests.py (no network, no server). Run with `just falkordb-image-test`."""

import os
import tempfile
import unittest

import auryn_tests


class MavenArgsTest(unittest.TestCase):
    def setUp(self):
        self.root = tempfile.mkdtemp()
        self.write("src/test/java/com/falkordb/GraphAPIIT.java", "package com.falkordb;\nclass GraphAPIIT {}")
        self.write("src/test/java/com/falkordb/HeaderTest.java", "// c\npackage com.falkordb;\nclass HeaderTest {}")
        self.write("src/test/java/NoPkgTest.java", "class NoPkgTest {}")
        self.write("src/test/java/com/falkordb/ServerVersion.java", "package com.falkordb;\nclass ServerVersion {}")

    def write(self, rel, text):
        path = os.path.join(self.root, rel)
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, "w", encoding="utf-8") as fh:
            fh.write(text)

    def args(self, *ids):
        return auryn_tests.maven_args(ids, self.root)

    def test_splits_unit_and_integration_tests_grouping_methods(self):
        self.assertEqual(
            self.args(
                "src/test/java/com/falkordb/GraphAPIIT.java::GraphAPIIT::a",
                "src/test/java/com/falkordb/HeaderTest.java::HeaderTest::x",
                "src/test/java/com/falkordb/GraphAPIIT.java::GraphAPIIT::b",
                "src/test/java/com/falkordb/GraphAPIIT.java::GraphAPIIT::a",
                "",
            ),
            [
                "-Dtest=com.falkordb.HeaderTest#x",
                "-Dsurefire.failIfNoSpecifiedTests=false",
                "-Dit.test=com.falkordb.GraphAPIIT#a+b",
                "-Dfailsafe.failIfNoSpecifiedTests=false",
            ],
        )

    def test_nested_class_whole_class_and_default_package(self):
        self.assertEqual(
            self.args(
                "src/test/java/com/falkordb/HeaderTest.java::HeaderTest::Inner::m",
                "src/test/java/NoPkgTest.java::NoPkgTest::m",
                "src/test/java/NoPkgTest.java::NoPkgTest",
            )[0],
            "-Dtest=com.falkordb.HeaderTest$Inner#m,NoPkgTest",
        )

    def test_only_one_kind_skips_the_other(self):
        self.assertEqual(
            self.args("src/test/java/com/falkordb/HeaderTest.java::HeaderTest::x")[-1], "-DskipITs")
        self.assertEqual(
            self.args("src/test/java/com/falkordb/GraphAPIIT.java::GraphAPIIT::a")[0],
            "-Dtest=" + auryn_tests.NONE_SELECTED,
        )

    def test_nothing_selected_skips_every_test(self):
        self.assertEqual(self.args(), ["-DskipTests", "-DskipITs"])

    def test_unplaceable_ids_run_everything(self):
        for rid in (
            "src/test/java/com/falkordb/ServerVersion.java::ServerVersion::m",  # neither *Test nor *IT
            "src/test/java/com/falkordb/GoneIT.java::GoneIT::m",  # file not there
            "tests/test_x.py::test_y",  # not Java
        ):
            with self.subTest(rid=rid), self.assertRaises(auryn_tests.Unplaced):
                self.args(rid)


if __name__ == "__main__":
    unittest.main()
