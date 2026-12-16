"""Tests for the release tools. Run: python3 -m unittest discover -s tools/release"""
import subprocess
import sys
import unittest
from pathlib import Path

import app_version
import github_release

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
        self.assertEqual(app_version.latest(LS_REMOTE.splitlines(), "8.1.4"), (8, 10, 0))

    def test_other_and_prerelease_tags_are_ignored(self):
        self.assertEqual(app_version.parse(["refs/tags/build-9.9.9", "v9.0.0-rc1", "v9.0"]), [])

    def test_bare_tag_names_are_accepted(self):
        self.assertEqual(app_version.parse(["v8.4.0", "", "v8.3.2"]), [(8, 4, 0), (8, 3, 2)])

    def test_no_release_tag_starts_above_the_play_version(self):
        self.assertEqual(run("current", stdin=""), "8.1.4")
        self.assertEqual(run("next", stdin=""), "8.2.0")
        self.assertEqual(run("release", "--head", "abc", stdin=""), "8.2.0")

    def test_previous_is_empty_before_the_first_release_tag(self):
        self.assertEqual(run("previous", stdin="x\trefs/tags/build-7016\n"), "")
        self.assertEqual(run("previous", stdin=LS_REMOTE), "8.10.0")

    def test_minor_bump_resets_patch(self):
        self.assertEqual(run("next", stdin="v8.4.2\n"), "8.5.0")

    def test_other_bumps(self):
        self.assertEqual(run("next", "--bump", "patch", stdin=LS_REMOTE), "8.10.1")
        self.assertEqual(run("next", "--bump", "major", stdin=LS_REMOTE), "9.0.0")

    def test_release_reuses_the_version_already_tagged_on_this_commit(self):
        # Annotated tag: the peeled line names the commit.
        self.assertEqual(run("release", "--head", "4" * 40, stdin=LS_REMOTE), "8.10.0")
        # Lightweight tag: the tag line itself names the commit.
        self.assertEqual(run("release", "--head", "a" * 40, stdin=f"{'a' * 40}\trefs/tags/v8.2.0\n"), "8.2.0")

    def test_release_bumps_on_a_new_commit(self):
        self.assertEqual(run("release", "--head", "5" * 40, stdin=LS_REMOTE), "8.11.0")
        # An older tag on this commit doesn't count; only the newest does.
        self.assertEqual(run("release", "--head", "2" * 40, stdin=LS_REMOTE), "8.11.0")

    def test_bad_default_is_refused(self):
        with self.assertRaises(ValueError):
            app_version.parse_version("8.1")


class ReleaseBodyTest(unittest.TestCase):
    ANDROID = github_release.row("Google Play", "internal", "version code 7017", "")
    IOS = github_release.row("App Store", "TestFlight", "build 12", "")

    def test_second_store_adds_its_row_to_the_table(self):
        body = github_release.new_body("8.2.0", "0123456789abcdef", self.ANDROID)
        body += "\n## What's Changed\n* a pull request\n"
        merged = github_release.add_row(body, "App Store", self.IOS)
        lines = merged.splitlines()
        self.assertEqual(lines[lines.index(self.ANDROID) + 1], self.IOS)
        self.assertIn("* a pull request", merged)

    def test_rerun_replaces_its_own_row(self):
        body = github_release.new_body("8.2.0", "0123456789abcdef", self.ANDROID)
        again = github_release.row("Google Play", "internal", "version code 7018", "")
        merged = github_release.add_row(body, "Google Play", again)
        self.assertIn(again, merged)
        self.assertNotIn(self.ANDROID, merged)

    def test_body_without_a_table_gets_one(self):
        merged = github_release.add_row("Hand-written notes.", "App Store", self.IOS)
        self.assertIn(github_release.TABLE_HEAD, merged)
        self.assertTrue(merged.rstrip().endswith(self.IOS))


if __name__ == "__main__":
    unittest.main()
