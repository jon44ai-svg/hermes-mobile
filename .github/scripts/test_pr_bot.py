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


class PatchAnnotationTest(unittest.TestCase):
    def test_annotate_patch_numbers_new_lines(self):
        patch = "\n".join(
            [
                "@@ -1,3 +1,4 @@",
                " context",
                "-old line",
                "+new line",
                "+added line",
                " tail",
            ]
        )
        annotated, added = pr_bot.annotate_patch(patch)
        self.assertEqual(added, {2, 3})
        self.assertIn("    2 +new line", annotated)
        self.assertIn("    3 +added line", annotated)
        self.assertIn("      -old line", annotated)
        self.assertIn("    4  tail", annotated)

    def test_annotate_patch_second_hunk_restarts_counter(self):
        patch = "@@ -10,1 +10,1 @@\n-a\n+b\n@@ -50,2 +60,2 @@\n c\n+d"
        _, added = pr_bot.annotate_patch(patch)
        self.assertEqual(added, {10, 61})


def _file(name, patch=None, additions=1, deletions=0):
    entry = {"filename": name, "additions": additions, "deletions": deletions}
    if patch is not None:
        entry["patch"] = patch
    return entry


class FileSelectionTest(unittest.TestCase):
    def test_reviewable_files_skips_docs_binaries_locks_and_missing_patches(self):
        files = [
            _file("README.md", "@@ -1 +1 @@\n-a\n+b"),
            _file("bun.lock", "@@ -1 +1 @@\n-a\n+b"),
            _file("app/src/main/res/icon.png"),
            _file("app/src/main/java/A.kt", "@@ -1 +1 @@\n-a\n+b"),
            _file("gradle/libs.versions.toml", "@@ -1 +1 @@\n-a\n+b"),
        ]
        selected, truncated = pr_bot.reviewable_files(files)
        self.assertEqual([s["path"] for s in selected], [
            "app/src/main/java/A.kt",
            "gradle/libs.versions.toml",
        ])
        self.assertFalse(truncated)

    def test_reviewable_files_respects_limits(self):
        files = [
            _file(f"app/{i}.kt", "@@ -1 +1 @@\n-a\n+" + "b" * 60)
            for i in range(5)
        ]
        selected, truncated = pr_bot.reviewable_files(files, max_files=2)
        self.assertEqual(len(selected), 2)
        self.assertTrue(truncated)
        selected, truncated = pr_bot.reviewable_files(files, max_chars=100)
        self.assertEqual(len(selected), 1)
        self.assertTrue(truncated)


class ModelOutputTest(unittest.TestCase):
    def test_parse_ai_json_handles_fences_and_prose(self):
        raw = 'Here you go:\n```json\n{"summary": "ok", "findings": []}\n```\nthanks'
        self.assertEqual(pr_bot.parse_ai_json(raw), {"summary": "ok", "findings": []})

    def test_parse_ai_json_rejects_garbage(self):
        with self.assertRaises(ValueError):
            pr_bot.parse_ai_json("not json")
        with self.assertRaises(ValueError):
            pr_bot.parse_ai_json("[1, 2, 3]")

    def test_sanitize_findings_validates_and_orders(self):
        selected = [{"path": "app/A.kt", "added": {10, 11}}]
        data = {
            "summary": "  looks fine ",
            "findings": [
                {"severity": "minor", "path": "app/A.kt", "line": 10, "comment": "small"},
                {"severity": "BLOCKER", "path": "app/A.kt", "line": 11, "comment": "crash"},
                {"severity": "major", "path": "app/A.kt", "line": 99, "comment": "not in diff"},
                {"severity": "major", "path": "other/B.kt", "line": 1, "comment": "unknown file"},
                {"severity": "weird", "path": "app/A.kt", "line": 10, "comment": "small"},
                {"severity": "major", "path": "app/A.kt", "line": 10, "comment": ""},
            ],
        }
        result = pr_bot.sanitize_findings(data, selected)
        self.assertEqual(result["summary"], "looks fine")
        self.assertEqual(
            [(f["severity"], f["line"], f["comment"]) for f in result["findings"]],
            [
                ("blocker", 11, "crash"),
                ("major", 0, "not in diff"),
                ("minor", 10, "small"),
            ],
        )

    def test_sanitize_findings_caps_count(self):
        selected = [{"path": "app/A.kt", "added": set()}]
        findings = [
            {"severity": "minor", "path": "app/A.kt", "line": 0, "comment": f"issue {i}"}
            for i in range(12)
        ]
        result = pr_bot.sanitize_findings({"findings": findings}, selected)
        self.assertEqual(len(result["findings"]), pr_bot.AI_MAX_FINDINGS)

    def test_build_messages_includes_pr_context_and_diff(self):
        pr = {
            "title": "fix(ws): test",
            "body": "body text",
            "user": {"login": "alice"},
            "base": {"ref": "main"},
            "head": {"ref": "fix/ws"},
        }
        selected = [{"path": "app/A.kt", "annotated": "    1 +code", "added": {1}}]
        messages = pr_bot.build_messages(pr, selected, truncated=True)
        self.assertEqual(messages[0]["role"], "system")
        self.assertIn("fix(ws): test", messages[1]["content"])
        self.assertIn("### app/A.kt", messages[1]["content"])
        self.assertIn("Diff truncated", messages[1]["content"])


class CommentRenderTest(unittest.TestCase):
    BASE_PR = {
        "title": "ci: test",
        "user": {"type": "User", "login": "alice"},
        "base": {"ref": "main"},
        "head": {"ref": "ci/test", "sha": "abcdef123456"},
    }

    def test_render_comment_with_ai_findings_and_conflict(self):
        files = [_file("app/A.kt", additions=5, deletions=2)]
        problems = [("**Summary** is empty or only placeholder text.", "fill it in")]
        ai = {
            "summary": "One issue.",
            "findings": [
                {"severity": "major", "path": "app/A.kt", "line": 7, "comment": "null deref"},
                {"severity": "minor", "path": "app/A.kt", "line": 0, "comment": "file-level"},
            ],
        }
        body = pr_bot.render_comment(
            self.BASE_PR, files, problems, False, ai, None, "deepseek-chat"
        )
        self.assertTrue(body.startswith(pr_bot.MARKER))
        self.assertIn("1 file(s)** changed (+5 / -2)", body)
        self.assertIn("1 template item(s)", body)
        self.assertIn("conflicts with `main`", body)
        self.assertIn("### AI review · `deepseek-chat`", body)
        self.assertIn("`app/A.kt:7` — null deref", body)
        self.assertIn("`app/A.kt` — file-level", body)
        self.assertIn("commit `abcdef1`", body)

    def test_render_comment_clean_no_ai_key(self):
        body = pr_bot.render_comment(
            self.BASE_PR,
            [_file("app/A.kt")],
            [],
            True,
            None,
            "AI review is off.",
            "deepseek-chat",
        )
        self.assertIn("matches the template", body)
        self.assertIn("mergeable with `main`", body)
        self.assertIn("_AI review is off._", body)
        self.assertNotIn("AI review ·", body)

    def test_render_comment_skips_template_for_bot_pr(self):
        pr = dict(self.BASE_PR, user={"type": "Bot", "login": "dependabot[bot]"})
        body = pr_bot.render_comment(pr, [], [], None, None, None, "m")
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


if __name__ == "__main__":
    unittest.main()
