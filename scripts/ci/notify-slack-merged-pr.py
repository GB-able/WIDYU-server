"""개발 서버 배포가 끝나면, 그 배포에 반영된 서버 PR을 앱 개발자가 읽기 쉬운 슬랙 메시지로 팀 채널에 보낸다(#1220, #1224).

메시지 순서: 변경 요약(「한눈에 보기」) → 앱 대응 사항(「앱 대응」) → API 변경 상세(「API 변경 상세」) → 노션 요청.
앱 개발자가 5초 안에 자기 할 일이 있는지, 30초 안에 무엇이 바뀌었는지 알게 하는 것이 목적이다.
서버 내부 변경은 보내지 않는다. 앱 대응이 있거나, 내부 라벨 없이 Feature, bug 라벨일 때만 보낸다.

배포 모드(DEPLOY_HEAD_SHA가 있을 때): 직전 성공 배포 커밋부터 이번 배포 커밋까지 머지된 PR을 GitHub API로 찾아 PR마다 보낸다.
새 push가 이전 배포를 취소하면 한 번의 배포에 여러 PR이 들어가기 때문이다.
  입력: DEPLOY_HEAD_SHA, GITHUB_REPOSITORY, GITHUB_TOKEN, DEPLOY_WORKFLOW(기본 deploy-dev.yml), SLACK_SERVER_CHANGES_WEBHOOK_URL
단일 PR 모드(미리보기, 테스트): PR_NUMBER, PR_TITLE, PR_URL, PR_AUTHOR, PR_BODY, PR_LABELS(쉼표 구분),
  LINKED_ISSUE_BODIES(선택, PR이 닫는 이슈 본문. 배포 모드에서는 API로 채운다).
DRY_RUN=1이면 보내지 않고 슬랙 JSON만 출력한다. 알림 실패가 워크플로를 실패시키지 않도록 항상 0으로 끝낸다.
PR 본문은 신뢰할 수 없는 입력이다. 셸에 끼워 넣지 않는다.
"""
import json
import os
import re
import sys
import urllib.request

SUMMARY_KEYS = ("한눈에 보기",)
# 「앱 대응」이 현재 템플릿이다. 예전 PR의 「앱 영향」, 「클라이언트 영향」, 「프론트」 제목도 받는다.
APP_KEYS = ("앱 대응", "앱 영향", "클라이언트 영향", "프론트")
API_KEYS = ("API 변경 상세",)
# 앱 할 일이 없다는 템플릿 문장. 이 문장으로 시작하면 앱 대응이 없다.
NO_APP_WORK = ("앱 대응 없음", "앱 변경은 필요 없습니다")
# 사용자가 겪는 동작이 바뀌는 PR 라벨. 앱 수정이 없어도 팀이 알아야 한다.
USER_FACING_LABELS = {"Feature", "bug"}
# 서버 내부 변경 라벨. bug와 함께 붙어도(예: CI 설정 수정) 앱 대응이 없으면 보내지 않는다.
INTERNAL_LABELS = {"Devops", "Setting", "Test", "Docs", "Refactor"}
SUMMARY_LIMIT = 400
APP_LIMIT = 1000
API_LIMIT = 1500

HEADING = re.compile(r"^#{1,6}\s+(.*?)\s*$")
COMMENT = re.compile(r"<!--.*?-->", re.S)
DETAILS = re.compile(r"<details>.*?</details>", re.S | re.I)
LINK = re.compile(r"\[([^\]]+)\]\((https?://[^)\s]+)\)")
BOLD = re.compile(r"\*\*(.+?)\*\*")
NOTION_URL = re.compile(r"https://(?:www\.)?(?:[\w-]+\.)?notion\.(?:so|site)/[^\s)\]>\"']+")
SIGNATURE = re.compile(r"^🤖 Generated with .*$", re.M)
TABLE_SEPARATOR = re.compile(r"^\|[\s:|-]+\|$")
BULLET = re.compile(r"^(\s*)[-*]\s+")
# 슬랙 서식으로 바꾼 뒤(**① → *①)에도 맞게 별표 개수를 묻지 않는다.
API_ITEM = re.compile(r"^\**[①-⑳]")
SENTENCE_END = re.compile(r"(?<=[다요])\.(?=\s|$)")


def clean(body):
    text = DETAILS.sub("", COMMENT.sub("", body or "")).replace("\r\n", "\n")
    return SIGNATURE.sub("", text)


def section(body, keys):
    """제목에 keys 중 하나가 든 첫 절의 본문. 없으면 빈 문자열."""
    collected = None
    for line in clean(body).split("\n"):
        heading = HEADING.match(line)
        if heading and collected is not None:
            break
        if heading and any(key in heading.group(1) for key in keys):
            collected = []
            continue
        if collected is not None:
            collected.append(line)
    if collected is None:
        return ""
    return "\n".join(collected).strip()


def first_paragraph(body):
    for paragraph in clean(body).split("\n\n"):
        text = paragraph.strip()
        if text and not HEADING.match(text.split("\n")[0]):
            return text
    return ""


def notion_links(body):
    """PR 본문 어디에 있든 노션 주소를 순서대로 중복 없이 모은다."""
    return list(dict.fromkeys(NOTION_URL.findall(body or "")))


def has_app_work(app):
    return bool(app) and not app.startswith(NO_APP_WORK)


def should_notify(env):
    """서버 내부 변경(리팩터링, CI, 모니터링, 테스트, 문서)은 보내지 않는다."""
    if has_app_work(section(env.get("PR_BODY", ""), APP_KEYS)):
        return True
    labels = {label.strip() for label in env.get("PR_LABELS", "").split(",") if label.strip()}
    if labels & INTERNAL_LABELS:
        return False
    return bool(labels & USER_FACING_LABELS)


def escape(text):
    return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")


def tables_to_lines(text):
    """슬랙은 마크다운 표를 그리지 못한다. 예전 PR의 표는 머리행과 구분행을 버리고 각 행을 한 줄로 바꾼다."""
    lines = text.split("\n")
    result = []
    for index, line in enumerate(lines):
        stripped = line.strip()
        if not stripped.startswith("|"):
            result.append(line)
            continue
        if TABLE_SEPARATOR.match(stripped):
            continue
        following = ""
        if index + 1 < len(lines):
            following = lines[index + 1].strip()
        if TABLE_SEPARATOR.match(following):
            continue
        cells = [cell.strip() for cell in stripped.strip("|").split("|") if cell.strip()]
        result.append("- " + " / ".join(cells))
    return "\n".join(result)


def bullet(match):
    if match.group(1):
        return "      ◦ "
    return "• "


def to_slack(text):
    """GitHub 마크다운을 슬랙 mrkdwn으로 바꾼다: 표 → 줄, 목록 → •, 굵게 → *, 링크 → <url|text>."""
    text = escape(tables_to_lines(text))
    text = "\n".join(BULLET.sub(bullet, line) for line in text.split("\n"))
    text = LINK.sub(lambda m: f"<{m.group(2)}|{m.group(1)}>", text)
    return BOLD.sub(r"*\1*", text)


def by_sentences(text, limit):
    """limit을 넘으면 문장 경계에서 자른다. 문장을 찾지 못하면 글자 수로 자르고 …를 붙인다."""
    if len(text) <= limit:
        return text
    ends = [match.end() for match in SENTENCE_END.finditer(text) if match.end() <= limit]
    if ends:
        return text[: ends[-1]]
    return text[: limit - 1].rstrip() + "…"


def is_item(paragraph):
    return bool(API_ITEM.match(paragraph.lstrip()))


def items_of(text):
    """문단을 API 항목으로 묶는다. ①, ② … 로 시작하는 문단부터 다음 항목 전까지가 한 항목이다."""
    items = []
    for paragraph in text.split("\n\n"):
        if items and is_item(items[-1]) and not is_item(paragraph):
            items[-1] += "\n\n" + paragraph
            continue
        items.append(paragraph)
    return items


def by_items(text, limit, url):
    """API 상세는 항목 단위로 담고, 넘치면 남은 API 수와 PR 링크로 안내한다. 항목 중간에서 자르지 않는다."""
    if len(text) <= limit:
        return text
    items = items_of(text)
    kept = []
    used = 0
    for index, item in enumerate(items):
        if used + len(item) > limit and kept:
            remaining = sum(1 for rest in items[index:] if is_item(rest))
            note = "나머지 상세는"
            if remaining:
                note = f"API {remaining}개 더 바뀌었습니다. 상세는"
            kept.append(f"_{note} <{url}|PR에서> 확인해 주세요._")
            break
        kept.append(item)
        used += len(item) + 2
    return "\n\n".join(kept)


def build_payload(env):
    number = env.get("PR_NUMBER", "")
    title = escape(env.get("PR_TITLE", ""))
    url = env.get("PR_URL", "")
    body = env.get("PR_BODY", "")

    summary = section(body, SUMMARY_KEYS) or first_paragraph(body)
    summary = by_sentences(to_slack(summary), SUMMARY_LIMIT)
    if not summary:
        summary = "PR 본문에 요약이 없습니다. 링크에서 확인해 주세요."
    app = section(body, APP_KEYS)
    if app:
        app = by_items(to_slack(app), APP_LIMIT, url)
    else:
        # pr 스킬은 앱 할 일이 있으면 이 절을 반드시 쓰게 한다. 절이 없으면 할 일이 없는 PR로 본다.
        app = "앱 대응 없음."

    lines = [
        "*서버 변경 알림*",
        f"🛠️ *<{url}|#{number} {title}>*\n{summary}",
        f"📱 *앱 대응 사항*\n{app}",
    ]
    api = section(body, API_KEYS)
    if api:
        lines.append(f"🔧 *API 변경 상세*\n{by_items(to_slack(api), API_LIMIT, url)}")
    # 노션 요청은 PR보다 PR이 닫는 이슈에 붙어 있는 경우가 많아 연결 이슈 본문도 본다.
    links = notion_links(body + "\n" + env.get("LINKED_ISSUE_BODIES", ""))
    if links:
        refs = ", ".join(f"<{link}|노션 {index}>" for index, link in enumerate(links, 1))
        lines.append(f"📝 *노션 요청* {refs}")
    lines.append(f"_작성: {env.get('PR_AUTHOR', '')} · 개발 서버 배포 완료_")
    return {"text": "\n\n".join(lines), "unfurl_links": False, "unfurl_media": False}


def pr_env(pr):
    """GitHub REST의 PR 객체를 단일 PR 모드와 같은 키로 바꾼다."""
    return {
        "PR_NUMBER": str(pr["number"]),
        "PR_TITLE": pr.get("title") or "",
        "PR_URL": pr.get("html_url") or "",
        "PR_AUTHOR": (pr.get("user") or {}).get("login", ""),
        "PR_BODY": pr.get("body") or "",
        "PR_LABELS": ",".join(label["name"] for label in pr.get("labels") or []),
    }


def prs_in_deploy(commit_shas, prs):
    """이번 배포 범위의 커밋으로 머지된 PR을 머지 순서대로 고른다."""
    shas = set(commit_shas)
    merged = [pr for pr in prs if pr.get("merged_at") and pr.get("merge_commit_sha") in shas]
    return sorted(merged, key=lambda pr: pr["merged_at"])


def github(path, token):
    request = urllib.request.Request(f"https://api.github.com{path}", headers={
        "Authorization": f"Bearer {token}", "Accept": "application/vnd.github+json"})
    with urllib.request.urlopen(request, timeout=15) as response:
        return json.loads(response.read())


CLOSING_ISSUE = re.compile(r"\b(?:close[sd]?|fix(?:e[sd])?|resolve[sd]?)\s+#(\d+)", re.I)


def closing_issues(body):
    """PR 본문의 Closes #N, Fixes #N, Resolves #N 번호를 순서대로 중복 없이 모은다."""
    return list(dict.fromkeys(int(number) for number in CLOSING_ISSUE.findall(body or "")))


def linked_issue_bodies(pr_values, env):
    """PR이 닫는 이슈의 본문을 이어 붙인다. 이슈를 못 읽어도 알림은 보낸다."""
    bodies = []
    for number in closing_issues(pr_values.get("PR_BODY", "")):
        try:
            bodies.append(github(f"/repos/{env['GITHUB_REPOSITORY']}/issues/{number}", env["GITHUB_TOKEN"]).get("body") or "")
        except Exception as error:
            print(f"Could not read linked issue #{number} ({type(error).__name__})", file=sys.stderr)
    return "\n".join(bodies)


def deployed_prs(env):
    """직전 성공 배포부터 이번 배포까지 develop에 머지된 PR. 직전 배포를 못 찾으면 이번 커밋의 PR만 본다."""
    repo, token, head = env["GITHUB_REPOSITORY"], env["GITHUB_TOKEN"], env["DEPLOY_HEAD_SHA"]
    workflow = env.get("DEPLOY_WORKFLOW", "deploy-dev.yml")
    runs = github(f"/repos/{repo}/actions/workflows/{workflow}/runs?branch=develop&event=push"
                  f"&status=success&per_page=10", token)["workflow_runs"]
    previous = next((run["head_sha"] for run in runs if run["head_sha"] != head), None)
    commit_shas = [head]
    if previous:
        compare = github(f"/repos/{repo}/compare/{previous}...{head}", token)
        commit_shas = [commit["sha"] for commit in compare.get("commits", [])] or [head]
    prs = github(f"/repos/{repo}/pulls?state=closed&base=develop&sort=updated&direction=desc&per_page=50", token)
    return prs_in_deploy(commit_shas, prs)


def send(payload, webhook):
    request = urllib.request.Request(webhook, data=json.dumps(payload).encode(), method="POST",
                                     headers={"Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(request, timeout=10) as response:
            print(f"Slack notification sent: HTTP {response.status}")
    except Exception as error:  # 알림 실패는 배포 결과와 무관하다. URL은 출력하지 않는다.
        print(f"Slack notification failed: {type(error).__name__}", file=sys.stderr)


def notify(pr_values, env):
    if not should_notify(pr_values):
        print(f"Slack notification skipped for #{pr_values.get('PR_NUMBER')}: internal server change")
        return
    payload = build_payload(pr_values)
    if env.get("DRY_RUN") == "1":
        print(json.dumps(payload, ensure_ascii=False))
        return
    webhook = env.get("SLACK_SERVER_CHANGES_WEBHOOK_URL", "")
    if not webhook:
        print("Slack notification skipped: SLACK_SERVER_CHANGES_WEBHOOK_URL is not set")
        return
    send(payload, webhook)


def main():
    env = os.environ
    if not env.get("DEPLOY_HEAD_SHA"):
        notify(env, env)
        return
    try:
        prs = deployed_prs(env)
    except Exception as error:  # GitHub API 실패는 배포 결과와 무관하다.
        print(f"Slack notification skipped: could not list deployed PRs ({type(error).__name__})", file=sys.stderr)
        return
    print(f"Deployed PRs: {[pr['number'] for pr in prs]}")
    for pr in prs:
        values = pr_env(pr)
        values["LINKED_ISSUE_BODIES"] = linked_issue_bodies(values, env)
        notify(values, env)


if __name__ == "__main__":
    main()
