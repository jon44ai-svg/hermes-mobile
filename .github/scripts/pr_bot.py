#!/usr/bin/env python3
"""PR triage bot for Hermes Mobile: labels, template feedback, conflict label and summary.

Usage:
  pr_bot.py --ensure-labels --repo OWNER/REPO [--labeler-file .github/labeler.yml]
  pr_bot.py --review --repo OWNER/REPO --pr NUMBER [--dry-run]

Stdlib only. Needs GITHUB_TOKEN (contents: read, pull-requests: write,
issues: write). AI code review lives in the separate PR-Agent workflow
(.github/workflows/pr-agent.yml); this script never runs PR code.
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


def render_comment(pr, files, problems, mergeable):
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
    lines.append(
        f"<sub>Automated PR triage · commit `{pr['head']['sha'][:7]}` · "
        "code review is posted by PR-Agent</sub>"
    )
    return "\n".join(lines)


def review(repo, number, token, dry_run=False):
    pr = api("GET", repo_url(repo, f"/pulls/{number}"), token)
    files = list_pr_files(repo, number, token)
    problems = template_problems(pr, files)
    mergeable, pr = poll_mergeable(repo, number, token, pr)
    if mergeable is None:
        print("::warning::Could not resolve PR merge state; leaving conflict label as-is")
    label_action = set_conflict_label(repo, number, token, mergeable, pr.get("labels") or [], dry_run)

    body = render_comment(pr, files, problems, mergeable)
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
