#!/usr/bin/env python3
"""Tag the commit v<version> and record this store's build on its GitHub release.

Run by each codemagic.yaml store workflow as its last build step, once the bundle or IPA is built
and signed, with a GitHub token in GITHUB_TOKEN (the `github_release` variable group):

    python3 tools/release/github_release.py --version 8.2.0 --commit "$CM_COMMIT" \\
        --store "Google Play" --track internal --build 7017

The first workflow to get here creates the release, which creates the tag at --commit, with
GitHub's generated notes (pull requests merged since the previous release). The other workflow
finds the release and adds its own row to the table, so one release lists both stores' builds.

It never fails the build: a missing token or a GitHub error is printed as a warning and the store
upload still goes ahead. Without the tag, the next build simply picks the same version name again.
"""
import argparse
import json
import os
import sys
import urllib.error
import urllib.request

API = "https://api.github.com"
TABLE_HEAD = "| Store | Track | Build | Codemagic |\n|---|---|---|---|"


def row(store, track, build, link):
    return f"| {store} | {track} | {build} | {link} |"


def new_body(version, commit, store_row):
    return (
        f"Store builds of version **{version}**, built from {commit[:8]}.\n\n"
        f"{TABLE_HEAD}\n{store_row}\n"
    )


def add_row(body, store, store_row):
    """`body` with `store_row` in its table, replacing an earlier row for the same store (a rerun)."""
    lines = (body or "").splitlines()
    prefix = f"| {store} |"
    for i, line in enumerate(lines):
        if line.startswith(prefix):
            lines[i] = store_row
            return "\n".join(lines) + "\n"
    for i, line in enumerate(lines):
        if line.startswith("|---"):
            # Insert after the last row of the first table.
            j = i + 1
            while j < len(lines) and lines[j].startswith("|"):
                j += 1
            lines.insert(j, store_row)
            return "\n".join(lines) + "\n"
    return (body or "").rstrip() + f"\n\n{TABLE_HEAD}\n{store_row}\n"


class GitHub:
    def __init__(self, token, repo):
        self.token = token
        self.repo = repo

    def call(self, method, path, payload=None):
        data = json.dumps(payload).encode() if payload is not None else None
        req = urllib.request.Request(f"{API}/repos/{self.repo}{path}", data=data, method=method)
        req.add_header("Authorization", f"Bearer {self.token}")
        req.add_header("Accept", "application/vnd.github+json")
        req.add_header("X-GitHub-Api-Version", "2022-11-28")
        req.add_header("User-Agent", "kmp-videos-release")
        if data is not None:
            req.add_header("Content-Type", "application/json")
        try:
            with urllib.request.urlopen(req, timeout=30) as resp:
                return resp.status, json.loads(resp.read() or b"null")
        except urllib.error.HTTPError as e:
            try:
                body = json.loads(e.read() or b"null")
            except ValueError:
                body = None
            return e.code, body


def tag_commit(gh, tag):
    """The commit `tag` points at, or None if there is no such tag."""
    status, ref = gh.call("GET", f"/git/ref/tags/{tag}")
    if status == 404:
        return None
    if status != 200:
        raise RuntimeError(f"reading tag {tag}: HTTP {status} {ref}")
    obj = ref["object"]
    if obj["type"] == "tag":  # annotated: follow it to the commit
        status, tag_obj = gh.call("GET", f"/git/tags/{obj['sha']}")
        if status != 200:
            raise RuntimeError(f"reading annotated tag {tag}: HTTP {status}")
        return tag_obj["object"]["sha"]
    return obj["sha"]


def publish(gh, version, commit, store, store_row):
    tag = f"v{version}"
    existing = tag_commit(gh, tag)
    if existing and existing != commit:
        raise RuntimeError(f"{tag} already points at {existing[:8]}, not {commit[:8]}; not touching it")

    for _ in range(2):
        status, rel = gh.call("GET", f"/releases/tags/{tag}")
        if status == 200:
            body = add_row(rel.get("body"), store, store_row)
            status, rel = gh.call("PATCH", f"/releases/{rel['id']}", {"body": body})
            if status != 200:
                raise RuntimeError(f"updating release {tag}: HTTP {status} {rel}")
            return rel["html_url"]
        if status != 404:
            raise RuntimeError(f"reading release {tag}: HTTP {status} {rel}")
        status, rel = gh.call("POST", "/releases", {
            "tag_name": tag,
            "target_commitish": commit,
            "name": f"Apollo Videos {version}",
            "body": new_body(version, commit, store_row),
            "generate_release_notes": True,
            "make_latest": "true",
        })
        if status == 201:
            return rel["html_url"]
        if status != 422:
            raise RuntimeError(f"creating release {tag}: HTTP {status} {rel}")
        # 422: the other store's workflow created it a moment ago. Read it again and add our row.
    raise RuntimeError(f"could not create or update release {tag}")


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--version", required=True)
    p.add_argument("--commit", required=True)
    p.add_argument("--store", required=True)
    p.add_argument("--track", required=True)
    p.add_argument("--build", required=True, help="the store build number, e.g. 'version code 7017'")
    p.add_argument("--link", default="", help="Codemagic build page")
    p.add_argument("--repo", default=os.environ.get("GITHUB_REPOSITORY", "ber4444/kmp-videos"))
    args = p.parse_args(argv)

    token = os.environ.get("GITHUB_TOKEN", "")
    if not token:
        print(f"WARNING: GITHUB_TOKEN is not set (variable group github_release), so v{args.version} "
              "was not tagged. The upload goes ahead; the next build picks the same version name.")
        return 0
    link = f"[build]({args.link})" if args.link else ""
    try:
        url = publish(GitHub(token, args.repo), args.version, args.commit, args.store,
                      row(args.store, args.track, args.build, link))
        print(f"Release v{args.version}: {url}")
    except Exception as e:  # never fail the store build over the tag
        print(f"WARNING: could not tag or record release v{args.version}: {e}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
