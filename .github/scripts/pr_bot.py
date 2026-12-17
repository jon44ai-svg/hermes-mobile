#!/usr/bin/env python3
"""PR bot for Hermes Mobile: labels, template feedback, conflict label, optional AI review.

Usage:
  pr_bot.py --ensure-labels --repo OWNER/REPO [--labeler-file .github/labeler.yml]
  pr_bot.py --review --repo OWNER/REPO --pr NUMBER [--dry-run]

Stdlib only. Needs GITHUB_TOKEN (contents: read, pull-requests: write,
issues: write). The review mode also reads:
  PR_BOT_API_KEY  optional OpenAI-compatible API key; AI review is skipped when unset
  PR_BOT_API_URL  chat-completions endpoint (default: DeepSeek)
  PR_BOT_MODEL    model name (default: deepseek-chat)
No PR code is executed or checked out by the review pass.
"""

import argparse
import hashlib
import json
import os
import re
import sys
import time
import urllib.error
import urllib.request

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import check_pr_template as template  # noqa: E402

API = "https://api.github.com"
MARKER = "<!-- pr-bot -->"
CONFLICT_LABEL = "has-conflicts"
LABEL_OPTIONS = {"changed-files-labels-limit", "max-files-changed"}
AI_MAX_FILES = 25
AI_MAX_CHARS = 60000
AI_MAX_FINDINGS = 8
AI_DEFAULT_URL = "https://api.deepseek.com/chat/completions"
AI_DEFAULT_MODEL = "deepseek-chat"

HUNK = re.compile(r"^@@ -\d+(?:,\d+)? \+(\d+)(?:,\d+)? @@")
SKIP_AI = re.compile(
    r"(^|/)(bun\.lock|package-lock\.json|yarn\.lock|pnpm-lock\.yaml)$|"
    r"\.(png|jpe?g|webp|gif|ico|pdf|jar|apk|zip|ttf|woff2?)$|"
    r"^node_modules/|^\.gradle/|^app/src/test/resources/gateway-contract/"
)
DOCS_ONLY = re.compile(r"(^docs/|\.md$|^README|^LICENSE$|^DESIGN|^AGENTS|^CONTRIBUTING|^fastlane/)")
REVIEWABLE = re.compile(r"\.(kt|kts|java|py|ya?ml|sh|json|xml|ts|js|toml|properties|nix)$")
SEVERITY_ORDER = {"blocker": 0, "major": 1, "minor": 2}

SYSTEM_PROMPT = """You are the Hermes Mobile pull-request reviewer. Hermes Mobile is a
Kotlin/Jetpack Compose Android app (package com.m57.hermescontrol) that talks to the
Hermes gateway over a REST API and a WebSocket JSON-RPC channel.

Review ONLY the changed code in the diff below. Look for real defects:
- crashes, null/state/lifecycle bugs, race conditions, leaks, data loss
- security or privacy mistakes (tokens, logs, cleartext assumptions)
- protocol/contract mismatches with the gateway, wrong error handling
- missing tests for new behavior, breaking API or data-format changes
Do not report formatting or style nits (ktlint runs in CI) and do not praise.
Each finding must name a file from the diff and a line number shown in the left
column of an added (+) line, or 0 for a file-level concern. Be concise.

Respond with one JSON object and nothing else:
{"summary": "2-3 sentence assessment", "findings": [{"severity": "blocker|major|minor", "path": "exact file path", "line": 123, "comment": "what is wrong and how to fix it"}]}
Return {"summary": "...", "findings": []} when the changed code looks sound."""


def api(method, url, token, data=None):
    body = json.dumps(data).encode() if data is not None else None
    req = urllib.request.Request(
        url,
        method=method,
        data=body,
        headers={
            "Authorization": f"Bearer {token}",
            "Accept": "application/vnd.github+json",
            "Content-Type": "application/json",
        },
    )
    with urllib.request.urlopen(req, timeout=30) as resp:  # noqa: S310 - fixed https host
        raw = resp.read()
    return json.loads(raw) if raw else None


def repo_url(repo, suffix):
    return f"{API}/repos/{repo}{suffix}"


def labeler_labels(text):
    names = []
    for line in text.splitlines():
        m = re.match(r"^([A-Za-z0-9][A-Za-z0-9 _-]*):\s*$", line)
        if m and m.group(1) not in LABEL_OPTIONS and m.group(1) not in names:
            names.append(m.group(1))
    return names


def ensure_labels(repo, token, names, dry_run=False):
    existing, page = [], 1
    while True:
        batch = api("GET", repo_url(repo, f"/labels?per_page=100&page={page}"), token)
        existing += [label["name"].lower() for label in batch]
        if len(batch) < 100:
            break
        page += 1
    created = []
    for name in names:
        if name.lower() in existing:
            continue
        created.append(name)
        if dry_run:
            print(f"dry-run: would create label {name!r}")
            continue
        color = hashlib.md5(name.encode()).hexdigest()[:6]
        api(
            "POST",
            repo_url(repo, "/labels"),
            token,
            {"name": name, "color": color, "description": "Auto-label applied by PR Bot"},
        )
    return created


def list_pr_files(repo, number, token):
    files, page = [], 1
    while True:
        batch = api("GET", repo_url(repo, f"/pulls/{number}/files?per_page=100&page={page}"), token)
        files += batch
        if len(batch) < 100:
            return files
        page += 1


def annotate_patch(patch):
    """Return (numbered diff text, set of added new-file line numbers)."""
    out, added, new_ln = [], set(), None
    for raw in patch.splitlines():
        m = HUNK.match(raw)
        if m:
            new_ln = int(m.group(1))
            out.append("      " + raw)
            continue
        if new_ln is None:
            continue
        if raw.startswith("+"):
            out.append(f"{new_ln:>5} +{raw[1:]}")
            added.add(new_ln)
            new_ln += 1
        elif raw.startswith("-"):
            out.append(f"      -{raw[1:]}")
        elif raw.startswith(" "):
            out.append(f"{new_ln:>5}  {raw[1:]}")
            new_ln += 1
    return "\n".join(out), added


def reviewable_files(files, max_files=AI_MAX_FILES, max_chars=AI_MAX_CHARS):
    """Pick code files worth an AI pass. Returns (selected, truncated)."""
    selected, total = [], 0
    for entry in files:
        if len(selected) >= max_files:
            return selected, True
        name = entry.get("filename", "")
        patch = entry.get("patch")
        if not patch or SKIP_AI.search(name) or DOCS_ONLY.search(name) or not REVIEWABLE.search(name):
            continue
        annotated, added = annotate_patch(patch)
        if total + len(annotated) > max_chars:
            return selected, True
        total += len(annotated)
        selected.append({"path": name, "annotated": annotated, "added": added})
    return selected, False


def build_messages(pr, selected, truncated):
    lines = [
        f"PR title: {pr.get('title', '')}",
        f"Author: {(pr.get('user') or {}).get('login', 'unknown')}",
        f"Base: {pr['base']['ref']} <- {pr['head']['ref']}",
        "",
        "PR description:",
        (pr.get("body") or "").strip()[:4000] or "(empty)",
        "",
        "Changed files (left column = new-file line number; + marks added lines):",
    ]
    for item in selected:
        entry = item
        lines += ["", f"### {entry['path']}", entry["annotated"]]
    if truncated:
        lines += ["", "(Diff truncated: more files or lines were not included.)"]
    return [
        {"role": "system", "content": SYSTEM_PROMPT},
        {"role": "user", "content": "\n".join(lines)},
    ]


def call_ai(api_key, url, model, messages, timeout=120):
    payload = {"model": model, "messages": messages, "temperature": 0.2}
    req = urllib.request.Request(
        url,
        method="POST",
        data=json.dumps(payload).encode(),
        headers={
            "Authorization": f"Bearer {api_key}",
            "Content-Type": "application/json",
            "Accept": "application/json",
        },
    )
    with urllib.request.urlopen(req, timeout=timeout) as resp:  # noqa: S310 - configured endpoint
        data = json.load(resp)
    return data["choices"][0]["message"]["content"]


def parse_ai_json(text):
    text = (text or "").strip()
    text = re.sub(r"^```(?:json)?\s*|\s*```$", "", text)
    start, end = text.find("{"), text.rfind("}")
    if start < 0 or end <= start:
        raise ValueError("model output has no JSON object")
    data = json.loads(text[start : end + 1])
    if not isinstance(data, dict):
        raise ValueError("model output is not a JSON object")
    return data


def sanitize_findings(data, selected):
    by_path = {item["path"]: item for item in selected}
    findings, seen = [], set()
    for raw in data.get("findings") or []:
        if not isinstance(raw, dict):
            continue
        path = str(raw.get("path") or "").strip()
        comment = str(raw.get("comment") or "").strip()
        if path not in by_path or not comment:
            continue
        try:
            line = int(raw.get("line") or 0)
        except (TypeError, ValueError):
            line = 0
        if line not in by_path[path]["added"]:
            line = 0
        severity = str(raw.get("severity") or "minor").lower()
        if severity not in SEVERITY_ORDER:
            severity = "minor"
        key = (path, line, comment[:80])
        if key in seen:
            continue
        seen.add(key)
        findings.append(
            {"severity": severity, "path": path, "line": line, "comment": comment[:1500]}
        )
    findings.sort(key=lambda f: (SEVERITY_ORDER[f["severity"]], f["path"], f["line"]))
    summary = str(data.get("summary") or "").strip()[:1200]
    return {"summary": summary, "findings": findings[:AI_MAX_FINDINGS]}


def template_problems(pr, files):
    if (pr.get("user") or {}).get("type") == "Bot":
        return []
    ui_files = [f["filename"] for f in files if template.UI_PATHS.match(f["filename"])]
    return template.validate(pr.get("body"), ui_files, pr.get("title"), pr["base"]["ref"])


def poll_mergeable(repo, number, token, pr, tries=8, delay=3):
    for attempt in range(tries):
        state = pr.get("mergeable")
        if state is not None:
            return state, pr
        if attempt < tries - 1:
            time.sleep(delay)
            pr = api("GET", repo_url(repo, f"/pulls/{number}"), token)
    return None, pr


def set_conflict_label(repo, number, token, mergeable, current_labels, dry_run=False):
    has = any(label["name"] == CONFLICT_LABEL for label in current_labels)
    if mergeable is False and not has:
        action = "add"
    elif mergeable is True and has:
        action = "remove"
    else:
        return None
    if dry_run:
        return action
    if action == "add":
        api("POST", repo_url(repo, f"/issues/{number}/labels"), token, {"labels": [CONFLICT_LABEL]})
    else:
        try:
            api("DELETE", repo_url(repo, f"/issues/{number}/labels/{CONFLICT_LABEL}"), token)
        except urllib.error.HTTPError as exc:
            if exc.code != 404:
                raise
    return action


def current_login(token):
    try:
        return api("GET", f"{API}/user", token).get("login")
    except Exception:
        return None


def upsert_comment(repo, number, body, token, login=None):
    base = repo_url(repo, f"/issues/{number}/comments")
    page = 1
    while True:
        batch = api("GET", f"{base}?per_page=100&page={page}", token)
        for comment in batch:
            user = comment.get("user") or {}
            mine = user.get("type") == "Bot" or (login and user.get("login") == login)
            if MARKER in (comment.get("body") or "") and mine:
                if comment["body"] != body:
                    api("PATCH", f"{API}/repos/{repo}/issues/comments/{comment['id']}", token, {"body": body})
                return "updated"
        if len(batch) < 100:
            break
        page += 1
    api("POST", base, token, {"body": body})
    return "created"


def render_comment(pr, files, problems, mergeable, ai_result, ai_note, model):
    lines = [MARKER, "## 🤖 PR Bot", ""]
    adds = sum(f.get("additions", 0) for f in files)
    dels = sum(f.get("deletions", 0) for f in files)
    lines.append(
        f"**{len(files)} file(s)** changed (+{adds} / -{dels}) — "
        f"`{pr['head']['ref']}` → `{pr['base']['ref']}`"
    )
    lines.append("")

    if (pr.get("user") or {}).get("type") == "Bot":
        lines.append("- **PR description:** skipped (bot-authored PR).")
    elif problems:
        lines.append(f"- **PR description:** {len(problems)} template item(s) need attention:")
        for problem, _fix in problems[:6]:
            first = problem.splitlines()[0]
            lines.append(f"  - {first}")
    else:
        lines.append("- **PR description:** matches the template.")

    base = pr["base"]["ref"]
    if mergeable is False:
        lines.append(f"- **Merge status:** ⚠️ conflicts with `{base}` (labeled `{CONFLICT_LABEL}`).")
    elif mergeable is True:
        lines.append(f"- **Merge status:** mergeable with `{base}`.")
    else:
        lines.append("- **Merge status:** GitHub is still computing mergeability.")
    lines.append("")

    if ai_result is not None:
        lines.append(f"### AI review · `{model}`")
        lines.append("")
        lines.append(ai_result.get("summary") or "No summary returned.")
        findings = ai_result.get("findings") or []
        if findings:
            lines.append("")
            for finding in findings:
                loc = (
                    f"`{finding['path']}:{finding['line']}`"
                    if finding.get("line")
                    else f"`{finding['path']}`"
                )
                lines.append(f"- **{finding['severity']}** {loc} — {finding['comment']}")
        else:
            lines.append("")
            lines.append("No issues found in the changed code.")
        lines.append("")
    elif ai_note:
        lines.append(f"_{ai_note}_")
        lines.append("")

    lines.append(f"<sub>Automated PR bot · commit `{pr['head']['sha'][:7]}`</sub>")
    return "\n".join(lines)


def review(repo, number, token, dry_run=False):
    pr = api("GET", repo_url(repo, f"/pulls/{number}"), token)
    files = list_pr_files(repo, number, token)
    problems = template_problems(pr, files)
    mergeable, pr = poll_mergeable(repo, number, token, pr)
    if mergeable is None:
        print("::warning::Could not resolve PR merge state; leaving conflict label as-is")
    label_action = set_conflict_label(repo, number, token, mergeable, pr.get("labels") or [], dry_run)

    api_key = os.environ.get("PR_BOT_API_KEY")
    model = os.environ.get("PR_BOT_MODEL") or AI_DEFAULT_MODEL
    ai_result, ai_note = None, None
    if not api_key:
        ai_note = "AI review is off. Add the `PR_BOT_API_KEY` repository secret to enable it."
    elif pr.get("draft"):
        ai_note = "AI review skipped while the PR is a draft."
    else:
        selected, truncated = reviewable_files(files)
        if not selected:
            ai_note = "AI review skipped: no reviewable code files changed."
        else:
            try:
                messages = build_messages(pr, selected, truncated)
                raw = call_ai(api_key, os.environ.get("PR_BOT_API_URL") or AI_DEFAULT_URL, model, messages)
                ai_result = sanitize_findings(parse_ai_json(raw), selected)
            except Exception as exc:  # best-effort: never fail the PR for the AI pass
                print(f"::warning::AI review failed: {exc}")
                ai_note = "AI review could not run this time; see the workflow log."

    body = render_comment(pr, files, problems, mergeable, ai_result, ai_note, model)
    if dry_run:
        print(body)
        print(f"dry-run: labels/comment not written (conflict label action: {label_action})")
    else:
        outcome = upsert_comment(repo, number, body, token, current_login(token))
        print(f"PR bot comment {outcome} for #{number} (conflict label action: {label_action})")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--repo", required=True, help="OWNER/REPO")
    parser.add_argument("--pr", type=int)
    parser.add_argument("--ensure-labels", action="store_true")
    parser.add_argument("--review", action="store_true")
    parser.add_argument("--labeler-file", default=".github/labeler.yml")
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args()
    token = os.environ.get("GITHUB_TOKEN")
    if not token:
        print("::error::GITHUB_TOKEN is required")
        return 2
    if args.ensure_labels:
        with open(args.labeler_file, encoding="utf-8") as fh:
            names = labeler_labels(fh.read()) + [CONFLICT_LABEL]
        created = ensure_labels(args.repo, token, names, args.dry_run)
        print(f"labels created: {created or 'none'}")
    if args.review:
        if not args.pr:
            print("::error::--pr is required with --review")
            return 2
        review(args.repo, args.pr, token, args.dry_run)
    return 0


if __name__ == "__main__":
    sys.exit(main())
