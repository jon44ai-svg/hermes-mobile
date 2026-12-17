#!/usr/bin/env python3
"""Keep the fork's default branch up to date with its upstream.

Usage: sync_upstream.py [--repo DIR] [--origin origin] [--upstream upstream]
                        [--branch main] [--upstream-branch main]
                        [--preserve-workflows]

Behavior:
- Fast-forwards the fork branch when it is strictly behind upstream.
- Merges upstream into the fork branch (merge commit) when histories diverged,
  so fork-only commits are preserved. Never force-pushes.
- With --preserve-workflows, the fork's own .github/workflows tree is kept and
  upstream workflow edits are dropped from the merge. GITHUB_TOKEN cannot write
  .github/workflows/, so use this flag when no PAT with workflow scope is set.
- On merge conflicts outside the preserved workflows, abort, list the files in
  the job summary and exit 2.

Stdlib only; needs git in PATH and push credentials configured by the caller.
"""

import argparse
import os
import subprocess
import sys

WORKFLOWS = ".github/workflows"


class SyncError(RuntimeError):
    pass


class SyncConflict(SyncError):
    def __init__(self, files, upstream_sha):
        super().__init__("merge conflict: " + ", ".join(files))
        self.files = files
        self.upstream_sha = upstream_sha


def git(repo, *args, check=True):
    proc = subprocess.run(["git", *args], cwd=repo, text=True, capture_output=True)
    if check and proc.returncode != 0:
        detail = proc.stderr.strip() or proc.stdout.strip()
        raise SyncError(f"git {' '.join(args)} failed: {detail}")
    return proc


def write_summary(markdown):
    path = os.environ.get("GITHUB_STEP_SUMMARY")
    if path:
        with open(path, "a", encoding="utf-8") as fh:
            fh.write(markdown.rstrip() + "\n")


def restore_workflows(repo):
    """Drop the merge result under .github/workflows and restore HEAD's copies."""
    git(repo, "rm", "-r", "--force", "--ignore-unmatch", "--", WORKFLOWS)
    tracked = git(repo, "ls-tree", "-r", "--name-only", "HEAD", "--", WORKFLOWS).stdout.splitlines()
    if tracked:
        git(repo, "checkout", "HEAD", "--", WORKFLOWS)
    leftover = git(repo, "diff", "--cached", "--name-only", "HEAD", "--", WORKFLOWS).stdout.strip()
    if leftover:
        raise SyncError(f"could not preserve workflow files: {leftover}")


def merge_upstream(repo, target, branch, upstream_branch, preserve_workflows):
    proc = git(repo, "merge", "--no-ff", "--no-commit", target, check=False)
    if proc.returncode != 0:
        conflicts = git(repo, "diff", "--name-only", "--diff-filter=U").stdout.splitlines()
        if not conflicts:
            git(repo, "merge", "--abort", check=False)
            raise SyncError(f"git merge failed: {proc.stderr.strip() or proc.stdout.strip()}")
        if not preserve_workflows or [f for f in conflicts if not f.startswith(WORKFLOWS + "/")]:
            git(repo, "merge", "--abort", check=False)
            raise SyncConflict(conflicts, target)
    if preserve_workflows:
        restore_workflows(repo)
        remaining = git(repo, "diff", "--name-only", "--diff-filter=U").stdout.splitlines()
        if remaining:
            git(repo, "merge", "--abort", check=False)
            raise SyncConflict(remaining, target)
    body = f"Upstream {target[:7]}" + ("; fork workflow files preserved." if preserve_workflows else ".")
    git(
        repo,
        "commit",
        "-m",
        f"chore(sync): merge upstream {upstream_branch} into fork {branch}",
        "-m",
        body,
    )


def summary_markdown(result):
    if result["status"] == "up-to-date":
        return f"## Upstream sync\n\n- **up-to-date** at `{result['head'][:7]}`."
    if result["status"] == "fast-forward":
        return (
            "## Upstream sync\n\n"
            f"- **fast-forwarded** `{result['upstream_sha'][:7]}` "
            f"({result['behind']} commit(s) pulled)."
        )
    note = (
        "\n- **Note:** upstream changes under `.github/workflows/` were skipped because "
        "no `FORK_SYNC_TOKEN` secret is set; GITHUB_TOKEN cannot write workflow files."
        if result.get("preserved_workflows")
        else ""
    )
    return (
        "## Upstream sync\n\n"
        f"- **merged** upstream `{result['upstream_sha'][:7]}` into fork `{result['branch']}` "
        f"({result['behind']} behind, {result['ahead']} fork commit(s) kept)." + note
    )


def sync(
    repo=".",
    origin="origin",
    upstream="upstream",
    branch="main",
    upstream_branch="main",
    preserve_workflows=False,
):
    current = git(repo, "rev-parse", "--abbrev-ref", "HEAD").stdout.strip()
    if current != branch:
        raise SyncError(f"expected branch {branch}, currently on {current}")
    if git(repo, "status", "--porcelain").stdout.strip():
        raise SyncError("working tree is not clean")

    git(repo, "fetch", "--no-tags", upstream, upstream_branch)
    target = git(repo, "rev-parse", "FETCH_HEAD").stdout.strip()
    head = git(repo, "rev-parse", "HEAD").stdout.strip()

    if head == target or git(repo, "merge-base", "--is-ancestor", target, "HEAD", check=False).returncode == 0:
        result = {"status": "up-to-date", "head": head, "upstream_sha": target}
        write_summary(summary_markdown(result))
        return result

    behind = int(git(repo, "rev-list", "--count", f"HEAD..{target}").stdout.strip())
    ahead = int(git(repo, "rev-list", "--count", f"{target}..HEAD").stdout.strip())
    ff_possible = git(repo, "merge-base", "--is-ancestor", "HEAD", target, check=False).returncode == 0
    workflow_diff = git(repo, "diff", "--name-only", "HEAD", target, "--", WORKFLOWS).stdout.strip()
    must_merge = not ff_possible or (preserve_workflows and bool(workflow_diff))

    if not must_merge:
        status = "fast-forward"
        git(repo, "merge", "--ff-only", target)
    else:
        status = "merge"
        merge_upstream(repo, target, branch, upstream_branch, preserve_workflows)

    new_head = git(repo, "rev-parse", "HEAD").stdout.strip()
    push = git(repo, "push", origin, f"HEAD:refs/heads/{branch}", check=False)
    if push.returncode != 0:
        raise SyncError(f"push failed: {push.stderr.strip() or push.stdout.strip()}")
    remote = git(repo, "ls-remote", origin, f"refs/heads/{branch}").stdout.split()
    if not remote or remote[0] != new_head:
        raise SyncError(f"push verification failed: {origin}/{branch} is not {new_head[:7]}")

    result = {
        "status": status,
        "branch": branch,
        "behind": behind,
        "ahead": ahead,
        "upstream_sha": target,
        "head": new_head,
        "preserved_workflows": bool(preserve_workflows and workflow_diff),
    }
    write_summary(summary_markdown(result))
    return result


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--repo", default=".")
    parser.add_argument("--origin", default="origin")
    parser.add_argument("--upstream", default="upstream")
    parser.add_argument("--branch", default="main")
    parser.add_argument("--upstream-branch", default="main")
    parser.add_argument("--preserve-workflows", action="store_true")
    args = parser.parse_args()
    try:
        result = sync(
            repo=args.repo,
            origin=args.origin,
            upstream=args.upstream,
            branch=args.branch,
            upstream_branch=args.upstream_branch,
            preserve_workflows=args.preserve_workflows,
        )
    except SyncConflict as exc:
        message = ", ".join(exc.files)
        print(f"::error::Upstream sync hit merge conflicts in: {message}")
        write_summary(
            "## Upstream sync\n\n"
            f"- **blocked by merge conflicts** with upstream `{exc.upstream_sha[:7]}`: {message}\n"
            "- Resolve locally with `git fetch upstream && git merge upstream/main`, then push."
        )
        return 2
    except SyncError as exc:
        print(f"::error::{exc}")
        write_summary(f"## Upstream sync\n\n- **failed:** {exc}")
        return 1
    print(
        f"{result['status']}: {result.get('branch', 'main')} now at "
        f"{result['head'][:7]} (upstream {result['upstream_sha'][:7]})"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
