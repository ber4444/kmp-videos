"""Tests for app_version.py. Run: python3 -m unittest discover -s tools/release"""
import subprocess
import sys
import unittest
from pathlib import Path

import app_version

SCRIPT = Path(__file__).with_name("app_version.py")

LS_REMOTE = """\
1111111111111111111111111111111111111111\trefs/tags/build-7016
2222222222222222222222222222222222222222\trefs/tags/v8.9.0
3333333333333333333333333333333333333333\trefs/tags/v8.10.0
4444444444444444444444444444444444444444\trefs/tags/v8.10.0^{}
6666666666666666666666666666666666666666\trefs/tags/v8.2.3-rc1
"""


def run(*args, stdin=""):
    return subprocess.run([sys.executable, str(SCRIPT), *args], input=stdin, capture_output=True, text=True, check=True).stdout.strip()


class AppVersionTest(unittest.TestCase):
    def test_newest_release_is_compared_numerically_not_as_text(self):
        self.assertEqual(app_version.latest(LS_REMOTE.splitlines(), "1.4.0"), (8, 10, 0))

    def test_other_and_prerelease_tags_are_ignored(self):
        self.assertEqual(app_version.parse(["refs/tags/build-9.9.9", "v9.0.0-rc1", "v9.0"]), [])

    def test_bare_tag_names_are_accepted(self):
        self.assertEqual(app_version.parse(["v8.4.0", "", "v8.3.2"]), [(8, 4, 0), (8, 3, 2)])

    def test_no_release_tag_starts_above_the_store_version(self):
        self.assertEqual(run("current", stdin=""), "1.4.0")
        self.assertEqual(run("next", stdin=""), "1.5.0")

    def test_previous_is_empty_before_the_first_release_tag(self):
        self.assertEqual(run("previous", stdin="x\trefs/tags/build-7016\n"), "")
        self.assertEqual(run("previous", stdin=LS_REMOTE), "8.10.0")

    def test_minor_bump_resets_patch(self):
        self.assertEqual(run("next", stdin="v8.4.2\n"), "8.5.0")

    def test_other_bumps(self):
        self.assertEqual(run("next", "--bump", "patch", stdin=LS_REMOTE), "8.10.1")
        self.assertEqual(run("next", "--bump", "major", stdin=LS_REMOTE), "9.0.0")

    def test_bad_default_is_refused(self):
        with self.assertRaises(ValueError):
            app_version.parse_version("8.1")


if __name__ == "__main__":
    unittest.main()
