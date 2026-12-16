#!/usr/bin/env python3
"""App version names, taken from the release tags (vMAJOR.MINOR.PATCH).

The tags are the source of truth for the version name both stores show (Android versionName, iOS
CFBundleShortVersionString). The build numbers stay the stores' own (highest + 1), which
codemagic.yaml looks up at build time.

Reads `git ls-remote --tags origin` output on stdin ("<sha>\\trefs/tags/v8.2.0", plus the peeled
"refs/tags/v8.2.0^{}" line of an annotated tag), or bare tag names (v8.2.0), one per line:

    git ls-remote --tags origin 'refs/tags/v*' | tools/release/app_version.py current
    git ls-remote --tags origin 'refs/tags/v*' | tools/release/app_version.py next --bump minor
    git ls-remote --tags origin 'refs/tags/v*' | tools/release/app_version.py release --head "$CM_COMMIT"

`current` prints the newest release version and `next` the one after it. With no release tag yet,
both start from --default: 8.1.4, the version name Google Play had before tagging began (the App
Store had 1.2), so the first tagged release is 8.2.0 on both stores. `previous` prints the newest
release version, or nothing before the first tag.

`release` is what the store workflows use. Codemagic runs the Android and iOS workflows separately,
so they must agree on a version without talking to each other: if the newest release tag already
points at --head (the other workflow tagged this commit), it prints that version; otherwise it
prints `next`. Both workflows on the same commit therefore ship the same version name, and a rerun
on a tagged commit reuses its version instead of bumping again.
"""
import argparse
import re
import sys

TAG = re.compile(r"^(?:refs/tags/)?v(\d+)\.(\d+)\.(\d+)(\^\{\})?$")
PARTS = ("major", "minor", "patch")
DEFAULT = "8.1.4"


def _entries(lines):
    """(version, sha or None, peeled) for every release tag line."""
    for line in lines:
        fields = line.split()
        if not fields:
            continue
        m = TAG.match(fields[-1])
        if not m:
            continue
        version = tuple(int(g) for g in m.groups()[:3])
        sha = fields[0] if len(fields) > 1 else None
        yield version, sha, m.group(4) is not None


def parse(lines):
    """Release versions found in `lines`, as (major, minor, patch) tuples (peeled lines skipped)."""
    return [version for version, _, peeled in _entries(lines) if not peeled]


def commit_of(lines, version):
    """The commit the tag for `version` points at: the peeled sha of an annotated tag, else the tag's."""
    plain = peeled = None
    for v, sha, is_peeled in _entries(lines):
        if v != version:
            continue
        if is_peeled:
            peeled = sha
        else:
            plain = sha
    return peeled or plain


def parse_version(text):
    m = TAG.match("v" + text.strip())
    if not m or m.group(4):
        raise ValueError(f"not a MAJOR.MINOR.PATCH version: {text!r}")
    return tuple(int(g) for g in m.groups()[:3])


def latest(lines, default):
    versions = parse(lines)
    return max(versions) if versions else parse_version(default)


def bump(version, part):
    major, minor, patch = version
    if part == "major":
        return (major + 1, 0, 0)
    if part == "minor":
        return (major, minor + 1, 0)
    if part == "patch":
        return (major, minor, patch + 1)
    raise ValueError(f"unknown part: {part!r}")


def release(lines, head, part, default):
    """The version to ship from commit `head`: the newest tag's if it points at `head`, else the next."""
    versions = parse(lines)
    if versions and head:
        newest = max(versions)
        if commit_of(lines, newest) == head:
            return newest
    return bump(latest(lines, default), part)


def fmt(version):
    return ".".join(str(n) for n in version)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("command", choices=("current", "next", "previous", "release"))
    parser.add_argument("--bump", choices=PARTS, default="minor")
    parser.add_argument("--default", default=DEFAULT, help="version before the first release tag")
    parser.add_argument("--head", default="", help="commit being built (release only)")
    args = parser.parse_args(argv)
    lines = sys.stdin.read().splitlines()
    if args.command == "previous":
        versions = parse(lines)
        print(fmt(max(versions)) if versions else "")
        return
    if args.command == "release":
        print(fmt(release(lines, args.head, args.bump, args.default)))
        return
    version = latest(lines, args.default)
    if args.command == "next":
        version = bump(version, args.bump)
    print(fmt(version))


if __name__ == "__main__":
    main()
