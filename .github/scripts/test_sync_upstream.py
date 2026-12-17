#!/usr/bin/env python3
"""Offline tests for sync_upstream.py using throwaway local git repositories."""

import os
import subprocess
import tempfile
import unittest
from pathlib import Path

import sync_upstream as su

CI_V1 = "name: CI\non: push\njobs:\n  build:\n    runs-on: ubuntu-latest\n"
CI_FORK = CI_V1 + "# fork edit\n"
CI_UPSTREAM = CI_V1 + "# upstream edit\n"


def git(cwd, *args, check=True):
    proc = subprocess.run(["git", *args], cwd=cwd, text=True, capture_output=True)
    if check and proc.returncode != 0:
        raise AssertionError(f"git {' '.join(args)} failed: {proc.stderr or proc.stdout}")
    return proc.stdout.strip()


def configure(repo):
    git(repo, "config", "user.name", "Test Bot")
    git(repo, "config", "user.email", "test@example.com")


def write(repo, files):
    for rel, content in files.items():
        path = Path(repo) / rel
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(content)


def commit(repo, files, message):
    write(repo, files)
    git(repo, "add", "-A")
    git(repo, "commit", "-m", message)


class Fixture:
    """upstream (working repo) <- fork (clone) -> origin.git (bare push target)."""

    def __init__(self, tmp):
        self.root = Path(tmp)
        self.upstream = self.root / "upstream"
        self.origin = self.root / "origin.git"
        self.fork = self.root / "fork"
        self.upstream.mkdir()
        git(self.upstream, "init", "-b", "main")
        configure(self.upstream)
        commit(
            self.upstream,
            {"app.txt": "base\n", "docs.txt": "docs\n", ".github/workflows/ci.yml": CI_V1},
            "chore: base",
        )
        git(self.root, "init", "--bare", "-b", "main", str(self.origin))
        git(self.root, "clone", str(self.upstream), str(self.fork))
        configure(self.fork)
        git(self.fork, "remote", "rename", "origin", "upstream")
        git(self.fork, "remote", "add", "origin", str(self.origin))
        git(self.fork, "push", "-u", "origin", "main")
        self.base = git(self.fork, "rev-parse", "HEAD")

    def upstream_commit(self, files, message="feat: upstream work"):
        commit(self.upstream, files, message)
        return git(self.upstream, "rev-parse", "HEAD")

    def fork_commit(self, files, message="feat: fork work"):
        commit(self.fork, files, message)
        return git(self.fork, "rev-parse", "HEAD")

    def run_sync(self, **kwargs):
        return su.sync(repo=str(self.fork), **kwargs)

    def origin_file(self, path):
        return subprocess.run(
            ["git", "-C", str(self.origin), "show", f"main:{path}"],
            check=True,
            text=True,
            capture_output=True,
        ).stdout

    def origin_sha(self):
        return git(self.origin, "rev-parse", "main")

    def merge_parent_count(self):
        return len(git(self.origin, "rev-list", "--parents", "-n", "1", "main").split()) - 1


class SyncUpstreamTest(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.fx = Fixture(self._tmp.name)

    def tearDown(self):
        self._tmp.cleanup()

    def test_up_to_date_is_noop(self):
        before = self.fx.origin_sha()
        result = self.fx.run_sync(preserve_workflows=True)
        self.assertEqual(result["status"], "up-to-date")
        self.assertEqual(self.fx.origin_sha(), before)

    def test_fast_forward_when_no_workflow_change(self):
        target = self.fx.upstream_commit({"app.txt": "upstream change\n"})
        result = self.fx.run_sync(preserve_workflows=True)
        self.assertEqual(result["status"], "fast-forward")
        self.assertEqual(self.fx.origin_sha(), target)
        self.assertEqual(self.fx.merge_parent_count(), 1)

    def test_strictly_behind_with_workflow_change_uses_preserving_merge(self):
        target = self.fx.upstream_commit(
            {"app.txt": "upstream change\n", ".github/workflows/ci.yml": CI_UPSTREAM}
        )
        result = self.fx.run_sync(preserve_workflows=True)
        self.assertEqual(result["status"], "merge")
        self.assertTrue(result["preserved_workflows"])
        self.assertEqual(self.fx.origin_file("app.txt"), "upstream change\n")
        self.assertEqual(self.fx.origin_file(".github/workflows/ci.yml"), CI_V1)
        self.assertEqual(self.fx.merge_parent_count(), 2)
        parents = git(self.fx.origin, "rev-list", "--parents", "-n", "1", "main").split()
        self.assertEqual(set(parents[1:]), {target, self.fx.base})

    def test_diverged_merge_preserves_fork_workflows_and_commits(self):
        fork_sha = self.fx.fork_commit(
            {"fork.txt": "fork\n", ".github/workflows/ci.yml": CI_FORK}
        )
        upstream_sha = self.fx.upstream_commit(
            {"upstream.txt": "upstream\n", ".github/workflows/ci.yml": CI_UPSTREAM}
        )
        result = self.fx.run_sync(preserve_workflows=True)
        self.assertEqual(result["status"], "merge")
        self.assertEqual(result["ahead"], 1)
        self.assertEqual(result["behind"], 1)
        self.assertTrue(result["preserved_workflows"])
        self.assertEqual(self.fx.origin_file("fork.txt"), "fork\n")
        self.assertEqual(self.fx.origin_file("upstream.txt"), "upstream\n")
        self.assertEqual(self.fx.origin_file(".github/workflows/ci.yml"), CI_FORK)
        self.assertEqual(self.fx.merge_parent_count(), 2)
        parents = git(self.fx.origin, "rev-list", "--parents", "-n", "1", "main").split()
        self.assertEqual(set(parents[1:]), {fork_sha, upstream_sha})

    def test_diverged_merge_with_pat_keeps_upstream_workflow_edit(self):
        self.fx.fork_commit(
            {"fork.txt": "fork\n", ".github/workflows/fork.yml": "name: Fork\n"}
        )
        self.fx.upstream_commit(
            {"upstream.txt": "upstream\n", ".github/workflows/ci.yml": CI_UPSTREAM}
        )
        result = self.fx.run_sync(preserve_workflows=False)
        self.assertEqual(result["status"], "merge")
        self.assertFalse(result["preserved_workflows"])
        self.assertEqual(self.fx.origin_file(".github/workflows/ci.yml"), CI_UPSTREAM)
        self.assertEqual(self.fx.origin_file(".github/workflows/fork.yml"), "name: Fork\n")
        self.assertEqual(self.fx.origin_file("fork.txt"), "fork\n")

    def test_workflow_only_conflict_is_resolved_by_preserving_fork_copy(self):
        self.fx.fork_commit({".github/workflows/ci.yml": "# fork line\n"})
        self.fx.upstream_commit(
            {".github/workflows/ci.yml": "# upstream line\n", "upstream.txt": "new\n"}
        )
        result = self.fx.run_sync(preserve_workflows=True)
        self.assertEqual(result["status"], "merge")
        self.assertEqual(self.fx.origin_file(".github/workflows/ci.yml"), "# fork line\n")
        self.assertEqual(self.fx.origin_file("upstream.txt"), "new\n")

    def test_code_conflict_aborts_and_leaves_repos_untouched(self):
        fork_sha = self.fx.fork_commit({"app.txt": "fork edit\n"})
        self.fx.upstream_commit({"app.txt": "upstream edit\n"})
        before = self.fx.origin_sha()
        with self.assertRaises(su.SyncConflict) as caught:
            self.fx.run_sync(preserve_workflows=True)
        self.assertIn("app.txt", caught.exception.files)
        self.assertEqual(git(self.fx.fork, "status", "--porcelain"), "")
        self.assertEqual(git(self.fx.fork, "rev-parse", "HEAD"), fork_sha)
        self.assertEqual(self.fx.origin_sha(), before)

    def test_wrong_branch_raises(self):
        git(self.fx.fork, "checkout", "-b", "other")
        with self.assertRaises(su.SyncError):
            self.fx.run_sync(preserve_workflows=True)

    def test_step_summary_reports_fast_forward(self):
        target = self.fx.upstream_commit({"app.txt": "upstream change\n"})
        summary = Path(self._tmp.name) / "summary.md"
        os.environ["GITHUB_STEP_SUMMARY"] = str(summary)
        try:
            self.fx.run_sync(preserve_workflows=True)
        finally:
            os.environ.pop("GITHUB_STEP_SUMMARY", None)
        text = summary.read_text()
        self.assertIn("fast-forwarded", text)
        self.assertIn(target[:7], text)


if __name__ == "__main__":
    unittest.main()
