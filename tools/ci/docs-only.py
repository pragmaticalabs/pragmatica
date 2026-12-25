#!/usr/bin/env python3
"""Does this run change documentation only? ci.yml's push-dedupe publishes the answer as `docs_only`, and the cluster,
consensus and simulator jobs skip on it.

True only when EVERY file changed against the commit the change is merged onto is documentation. Anything unknown is false:
another event, no base, a git error, an empty change. A rename counts as a delete plus an add, so both names are judged.

  pull_request  HEAD is the merge commit of the PR into its base; the base is HEAD^1
  merge_group   BASE_SHA is merge_group.base_sha, the previous queue entry's commit, so each entry is judged alone
"""
import os
import subprocess
from pathlib import Path

DOCS_DIRS = ("docs/", "aether/docs/", "core/docs/", "jbct/docs/", "changelog.d/")
NEVER_DOCS = {"src", "tools", ".github"}


def is_documentation(path):
    """A top-level *.md, or a *.md in a documentation folder; never one inside a source, tool or workflow tree."""
    parts = path.split("/")
    return path.endswith(".md") and not NEVER_DOCS.intersection(parts) and (len(parts) == 1 or path.startswith(DOCS_DIRS))


def git(repo, *args):
    return subprocess.run(["git", "-C", str(repo), *args], check=True, capture_output=True, text=True).stdout


def docs_only(event, base_sha, repo):
    try:
        if event == "pull_request":
            git(repo, "rev-parse", "--verify", "HEAD^2")  # not a merge commit: HEAD^1 would hide the PR's earlier commits
            base = "HEAD^1"
        elif event == "merge_group" and base_sha:
            base = base_sha
        else:
            return False
        changed = [path for path in git(repo, "diff", "--name-only", "--no-renames", "-z", base, "HEAD", "--").split("\0") if path]
    except (OSError, subprocess.CalledProcessError, UnicodeError) as error:
        print(f"::warning::cannot list the changed files, running everything: {error}")
        return False
    print(f"{len(changed)} changed file(s); first not documentation: {next((p for p in changed if not is_documentation(p)), None)}")
    return bool(changed) and all(map(is_documentation, changed))


if __name__ == "__main__":
    verdict = f"docs_only={str(docs_only(os.environ.get('EVENT', ''), os.environ.get('BASE_SHA', ''), Path.cwd())).lower()}"
    print(verdict)
    with open(os.environ["GITHUB_OUTPUT"], "a") as output:
        output.write(verdict + "\n")
