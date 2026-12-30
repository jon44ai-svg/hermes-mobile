#!/usr/bin/env python3
"""Offline tests for pr_bot.py (no network calls)."""

import unittest
from unittest import mock

import pr_bot


class LabelerParsingTest(unittest.TestCase):
    def test_labeler_labels_reads_top_level_keys_only(self):
        text = "\n".join(
            [
                "# comment",
                "max-files-changed: 50",
                "changed-files-labels-limit: 4",
                "documentation:",
                "  - changed-files:",
                "      - any-glob-to-any-file:",
                "          - 'docs/**'",
                "ci:",
                "  - head-branch: ['^ci/']",
                "ux:",
                "  - changed-files:",
                "      - any-glob-to-any-file: 'app/src/main/**/ui/**'",
            ]
        )
        self.assertEqual(pr_bot.labeler_labels(text), ["documentation", "ci", "ux"])


def _file(name, additions=1, deletions=0):
    return {"filename": name, "additions": additions, "deletions": deletions}


class CommentRenderTest(unittest.TestCase):
    BASE_PR = {
        "title": "ci: test",
        "user": {"type": "User", "login": "alice"},
        "base": {"ref": "main"},
        "head": {"ref": "ci/test", "sha": "abcdef123456"},
    }

    def test_render_comment_with_template_problem_and_conflict(self):
        files = [_file("app/A.kt", additions=5, deletions=2)]
        problems = [("**Summary** is empty or only placeholder text.", "fill it in")]
        body = pr_bot.render_comment(self.BASE_PR, files, problems, False)
        self.assertTrue(body.startswith(pr_bot.MARKER))
        self.assertIn("1 file(s)** changed (+5 / -2)", body)
        self.assertIn("1 template item(s)", body)
        self.assertIn("conflicts with `main`", body)
        self.assertIn("PR-Agent", body)
        self.assertIn("commit `abcdef1`", body)

    def test_render_comment_clean(self):
        body = pr_bot.render_comment(self.BASE_PR, [_file("app/A.kt")], [], True)
        self.assertIn("matches the template", body)
        self.assertIn("mergeable with `main`", body)
        self.assertNotIn("AI review", body)

    def test_render_comment_skips_template_for_bot_pr(self):
        pr = dict(self.BASE_PR, user={"type": "Bot", "login": "dependabot[bot]"})
        body = pr_bot.render_comment(pr, [], [], None)
        self.assertIn("skipped (bot-authored PR)", body)
        self.assertIn("still computing mergeability", body)

    def test_template_problems_skips_bot(self):
        pr = {"user": {"type": "Bot"}, "title": "bad", "body": "", "base": {"ref": "main"}}
        self.assertEqual(pr_bot.template_problems(pr, []), [])


class EnsureLabelsTest(unittest.TestCase):
    def test_creates_only_missing_labels(self):
        calls = []

        def fake_api(method, url, token, data=None):
            calls.append((method, url, data))
            if method == "GET":
                return [{"name": "Bug"}, {"name": "documentation"}]
            return {}

        with mock.patch.object(pr_bot, "api", side_effect=fake_api):
            created = pr_bot.ensure_labels("o/r", "t", ["documentation", "bug", "ci", "has-conflicts"])

        self.assertEqual(created, ["ci", "has-conflicts"])
        posted = [c[2]["name"] for c in calls if c[0] == "POST"]
        self.assertEqual(posted, ["ci", "has-conflicts"])
        self.assertEqual(len(calls[0][2] or {}), 0)


class ConflictLabelTest(unittest.TestCase):
    def test_add_remove_and_noop(self):
        calls = []

        def fake_api(method, url, token, data=None):
            calls.append((method, url))
            return None

        with mock.patch.object(pr_bot, "api", side_effect=fake_api):
            self.assertEqual(
                pr_bot.set_conflict_label("o/r", 5, "t", False, [], dry_run=False), "add"
            )
            self.assertEqual(
                pr_bot.set_conflict_label(
                    "o/r", 5, "t", True, [{"name": "has-conflicts"}], dry_run=False
                ),
                "remove",
            )
            self.assertIsNone(pr_bot.set_conflict_label("o/r", 5, "t", None, [], dry_run=False))
            self.assertEqual(
                pr_bot.set_conflict_label("o/r", 5, "t", False, [], dry_run=True), "add"
            )
        self.assertEqual([c[0] for c in calls], ["POST", "DELETE"])


class UpsertCommentTest(unittest.TestCase):
    def test_updates_existing_bot_comment_by_marker(self):
        calls = []

        def fake_api(method, url, token, data=None):
            calls.append((method, url, data))
            if method == "GET":
                return [
                    {
                        "id": 7,
                        "body": "<!-- pr-bot --> old",
                        "user": {"type": "Bot", "login": "github-actions[bot]"},
                    }
                ]
            return {}

        with mock.patch.object(pr_bot, "api", side_effect=fake_api):
            outcome = pr_bot.upsert_comment("o/r", 9, "<!-- pr-bot --> new", "t", None)

        self.assertEqual(outcome, "updated")
        self.assertEqual(calls[1][0], "PATCH")
        self.assertIn("/issues/comments/7", calls[1][1])


if __name__ == "__main__":
    unittest.main()
