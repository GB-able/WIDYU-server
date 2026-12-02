"""개발 서버에 배포된 서버 PR을 앱 개발자가 읽기 쉬운 슬랙 메시지로 팀 채널에 알린다(#1220, #1224, #1228).

AI로 PR이 많아(많은 날 하루 20건 넘게) PR마다 알리면 팀이 채널을 끄게 된다. 그래서 주의를 끄는 알림은 할 일이 있을 때만 보낸다.
- 즉시 알림(배포 모드): 「앱 대응」에 수정 필요 또는 확인 필요가 있는 PR만, 배포가 끝나면 PR별로 보내고 담당자를 멘션한다.
- 묶음 알림(묶음 모드): 그 밖의 기능, 버그 PR은 평일 아침 한 메시지로 PR당 한 줄씩 보낸다.
- 서버 내부 변경은 보내지 않는다. 앱 대응이 있거나, 내부 라벨 없이 Feature, bug 라벨일 때만 대상이다.

즉시 알림 메시지 순서: 변경 요약(「한눈에 보기」) → 앱 대응 사항(「앱 대응」) → API 변경 상세(「API 변경 상세」).
저장소가 공개라 노션 주소는 PR, 이슈에 쓰지 않으며 이 알림도 노션 링크를 붙이지 않는다(#1226).

배포 모드(DEPLOY_HEAD_SHA): 직전 성공 배포 커밋부터 이번 배포 커밋까지 머지된 PR을 찾는다(배포 취소로 한 배포에 여러 PR이 들 수 있다).
  입력: DEPLOY_HEAD_SHA, GITHUB_REPOSITORY, GITHUB_TOKEN, DEPLOY_WORKFLOW(기본 deploy-dev.yml),
        SLACK_MENTION_WIDYU, SLACK_MENTION_WIDYU_CARE(선택, 슬랙 사용자 ID U… 또는 그룹 ID S…, 쉼표 구분)
묶음 모드(DIGEST=1): 직전 묶음 시각에 마지막으로 성공한 배포 커밋부터 지금 마지막 성공 배포 커밋까지의 PR을 모은다.
  입력: GITHUB_REPOSITORY, GITHUB_TOKEN, GITHUB_RUN_ID, DEPLOY_WORKFLOW, DIGEST_WORKFLOW(기본 server-change-digest.yml)
단일 PR 모드(미리보기, 테스트): PR_NUMBER, PR_TITLE, PR_AUTHOR, PR_BODY, PR_LABELS(쉼표 구분). 즉시 알림 모양을 그대로 만든다.
DRY_RUN=1이면 보내지 않고 슬랙 JSON만 출력한다. 알림 실패가 워크플로를 실패시키지 않도록 항상 0으로 끝낸다.
PR 본문은 신뢰할 수 없는 입력이다. 셸에 끼워 넣지 않는다.
"""
import json
import os
import re
import sys
import time
import urllib.error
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
SIGNATURE = re.compile(r"^🤖 Generated with .*$", re.M)
TABLE_SEPARATOR = re.compile(r"^\|[\s:|-]+\|$")
BULLET = re.compile(r"^(\s*)[-*]\s+")
# 슬랙 서식으로 바꾼 뒤(**① → *①)에도 맞게 별표 개수를 묻지 않는다.
API_ITEM = re.compile(r"^\**[①-⑳]")
SENTENCE_END = re.compile(r"(?<=[다요])\.(?=\s|$)")
# 「앱 대응」의 앱별 상태 표기(pr 스킬 템플릿). 위듀케어를 먼저 맞춰 위듀와 헷갈리지 않게 한다.
APP_STATUS = re.compile(r"(위듀케어|위듀)\s*:\s*(수정 필요|확인 필요|수정 불필요)")
ACTION_STATUSES = {"수정 필요", "확인 필요"}
MENTION_VARS = {"위듀": "SLACK_MENTION_WIDYU", "위듀케어": "SLACK_MENTION_WIDYU_CARE"}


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


def action_apps(env):
    """앱 대응이 필요한 앱 목록. 상태 표기 없이 할 일만 적은 예전 형식은 두 앱 모두 확인이 필요한 것으로 본다."""
    app = section(env.get("PR_BODY", ""), APP_KEYS)
    if not has_app_work(app):
        return []
    statuses = APP_STATUS.findall(app)
    if not statuses:
        return ["위듀", "위듀케어"]
    return list(dict.fromkeys(name for name, status in statuses if status in ACTION_STATUSES))


def needs_action(env):
    return bool(action_apps(env))


def mention_of(apps, env):
    """앱별 담당자 슬랙 ID를 멘션 문법으로 바꾼다. 변수가 없으면 빈 문자열(멘션 없이 보낸다)."""
    tags = []
    for name in apps:
        for slack_id in env.get(MENTION_VARS[name], "").split(","):
            slack_id = slack_id.strip()
            if slack_id.startswith("S"):
                tags.append(f"<!subteam^{slack_id}>")
            elif slack_id:
                tags.append(f"<@{slack_id}>")
    return " ".join(dict.fromkeys(tags))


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


def by_items(text, limit):
    """API 상세는 항목 단위로 담고, 넘치면 남은 API 수만 알린다. 항목 중간에서 자르지 않는다."""
    if len(text) <= limit:
        return text
    items = items_of(text)
    kept = []
    used = 0
    for index, item in enumerate(items):
        if used + len(item) > limit and kept:
            remaining = sum(1 for rest in items[index:] if is_item(rest))
            note = "_나머지 상세는 길어서 생략했습니다._"
            if remaining:
                note = f"_API {remaining}개가 더 바뀌었습니다. 길어서 생략했습니다._"
            kept.append(note)
            break
        kept.append(item)
        used += len(item) + 2
    return "\n\n".join(kept)


def first_sentence(text):
    text = text.replace("\n", " ")
    match = SENTENCE_END.search(text)
    if match:
        text = text[: match.end()]
    return by_sentences(text, 200)


def parts_of(env):
    """메시지에 쓰는 절들(원문 마크다운). PR 링크와 번호는 쓰지 않는다(#1238)."""
    body = env.get("PR_BODY", "")
    summary = section(body, SUMMARY_KEYS) or first_paragraph(body) or "PR 본문에 요약이 없습니다."
    # pr 스킬은 앱 할 일이 있으면 「앱 대응」 절을 반드시 쓰게 한다. 절이 없으면 할 일이 없는 PR로 본다.
    app = section(body, APP_KEYS) or "앱 대응 없음."
    return {"title": env.get("PR_TITLE", ""), "summary": summary, "app": app,
            "api": section(body, API_KEYS), "author": env.get("PR_AUTHOR", "")}


def markdown_message(parts):
    """슬랙 markdown 블록에 넣을 일반 마크다운. 표는 이 블록이 지원하지 않아 목록으로 바꾼다."""
    blocks = [
        f"## 🛠️ {parts['title']}",
        "### 🖥️ 서버 변경",
        by_sentences(tables_to_lines(parts["summary"]), SUMMARY_LIMIT),
        "### 📱 앱 대응",
        by_items(tables_to_lines(parts["app"]), APP_LIMIT),
    ]
    if parts["api"]:
        blocks += ["### 🔧 API 변경 상세", by_items(tables_to_lines(parts["api"]), API_LIMIT)]
    blocks.append(f"_작성: {parts['author']} · 개발 서버 배포 완료_")
    return "\n\n".join(blocks)


def text_message(parts, mentions):
    """markdown 블록을 못 쓸 때 보내는 슬랙 mrkdwn 텍스트. 알림 미리보기 문구로도 쓰인다."""
    header = "*서버 변경 알림*"
    if mentions:
        header += f" · {mentions} 앱 대응이 필요합니다"
    lines = [
        header,
        f"🛠️ *{escape(parts['title'])}*\n{by_sentences(to_slack(parts['summary']), SUMMARY_LIMIT)}",
        f"📱 *앱 대응 사항*\n{by_items(to_slack(parts['app']), APP_LIMIT)}",
    ]
    if parts["api"]:
        lines.append(f"🔧 *API 변경 상세*\n{by_items(to_slack(parts['api']), API_LIMIT)}")
    lines.append(f"_작성: {parts['author']} · 개발 서버 배포 완료_")
    return "\n\n".join(lines)


def payload_of(text, markdown, mentions=""):
    """text는 알림 미리보기와 대체 표시, blocks는 본문. 멘션은 markdown 블록 밖에 둔다."""
    blocks = []
    if mentions:
        blocks.append({"type": "section", "text": {"type": "mrkdwn", "text": f"{mentions} 앱 대응이 필요합니다"}})
    blocks.append({"type": "markdown", "text": markdown})
    return {"text": text, "blocks": blocks, "unfurl_links": False, "unfurl_media": False}


def build_payload(env, mentions=""):
    parts = parts_of(env)
    return payload_of(text_message(parts, mentions), markdown_message(parts), mentions)


def pr_env(pr):
    """GitHub REST의 PR 객체를 단일 PR 모드와 같은 키로 바꾼다."""
    return {
        "PR_NUMBER": str(pr["number"]),
        "PR_TITLE": pr.get("title") or "",
        "PR_AUTHOR": (pr.get("user") or {}).get("login", ""),
        "PR_BODY": pr.get("body") or "",
        "PR_LABELS": ",".join(label["name"] for label in pr.get("labels") or []),
    }


def prs_in_deploy(commit_shas, prs):
    """이번 배포 범위의 커밋으로 머지된 PR을 머지 순서대로 고른다."""
    shas = set(commit_shas)
    merged = [pr for pr in prs if pr.get("merged_at") and pr.get("merge_commit_sha") in shas]
    return sorted(merged, key=lambda pr: pr["merged_at"])


def build_digest(prs_values):
    """묶음 메시지. PR당 제목과 요약 한 문장. PR 링크는 쓰지 않는다."""
    count = len(prs_values)
    footer = "_앱 대응이 필요한 변경은 배포 때 따로 알렸습니다._"
    md_items, text_items = [], []
    for values in prs_values:
        summary = parts_of(values)["summary"]
        md_items.append(f"- **{values.get('PR_TITLE', '')}**  \n  {first_sentence(tables_to_lines(summary))}")
        text_items.append(f"• *{escape(values.get('PR_TITLE', ''))}*\n   {first_sentence(to_slack(summary))}")
    markdown = "\n\n".join([f"## 📋 서버 변경 요약 · 배포 {count}건", "\n".join(md_items), footer])
    text = "\n\n".join([f"*서버 변경 요약* · 개발 서버 배포 {count}건", "\n".join(text_items), footer])
    return payload_of(text, markdown)


def digest_bounds(deploy_runs, previous_digest_at):
    """묶음 범위 (시작 커밋, 끝 커밋). 끝은 지금 마지막 성공 배포, 시작은 직전 묶음 시각에 마지막이던 성공 배포.
    deploy_runs는 성공한 배포 실행을 최신순으로 담는다. 시작을 못 찾으면 None(끝 커밋의 PR만 본다)."""
    if not deploy_runs:
        return None, None
    end = deploy_runs[0]["head_sha"]
    start = next((run["head_sha"] for run in deploy_runs if run["updated_at"] <= previous_digest_at), None)
    return start, end


def github(path, token):
    request = urllib.request.Request(f"https://api.github.com{path}", headers={
        "Authorization": f"Bearer {token}", "Accept": "application/vnd.github+json"})
    with urllib.request.urlopen(request, timeout=15) as response:
        return json.loads(response.read())


def successful_deploys(env, per_page):
    workflow = env.get("DEPLOY_WORKFLOW", "deploy-dev.yml")
    return github(f"/repos/{env['GITHUB_REPOSITORY']}/actions/workflows/{workflow}/runs?branch=develop"
                  f"&event=push&status=success&per_page={per_page}", env["GITHUB_TOKEN"])["workflow_runs"]


def prs_between(env, start, end):
    """start 다음부터 end까지의 커밋으로 develop에 머지된 PR. start가 없으면 end 커밋의 PR만 본다."""
    repo, token = env["GITHUB_REPOSITORY"], env["GITHUB_TOKEN"]
    commit_shas = [end]
    if start:
        compare = github(f"/repos/{repo}/compare/{start}...{end}", token)
        commit_shas = [commit["sha"] for commit in compare.get("commits", [])]
    prs = github(f"/repos/{repo}/pulls?state=closed&base=develop&sort=updated&direction=desc&per_page=100", token)
    return prs_in_deploy(commit_shas, prs)


def deployed_prs(env):
    """직전 성공 배포부터 이번 배포까지 develop에 머지된 PR."""
    head = env["DEPLOY_HEAD_SHA"]
    previous = next((run["head_sha"] for run in successful_deploys(env, 10) if run["head_sha"] != head), None)
    return prs_between(env, previous, head)


def digest_prs(env):
    """직전 묶음 이후 배포된 PR. 직전 묶음이 없으면 24시간 전을 직전 묶음 시각으로 본다."""
    workflow = env.get("DIGEST_WORKFLOW", "server-change-digest.yml")
    try:
        runs = github(f"/repos/{env['GITHUB_REPOSITORY']}/actions/workflows/{workflow}/runs?status=success&per_page=5",
                      env["GITHUB_TOKEN"])["workflow_runs"]
    except Exception:  # 워크플로가 아직 기본 브랜치에 없으면 404다. 첫 실행처럼 24시간 전을 쓴다.
        runs = []
    previous = next((run["created_at"] for run in runs if str(run["id"]) != env.get("GITHUB_RUN_ID")), None)
    if previous is None:
        previous = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(time.time() - 86400))
    start, end = digest_bounds(successful_deploys(env, 100), previous)
    if end is None or start == end:
        return []
    return prs_between(env, start, end)


def post(payload, webhook):
    request = urllib.request.Request(webhook, data=json.dumps(payload).encode(), method="POST",
                                     headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(request, timeout=10) as response:
        return response.status


def send(payload, webhook):
    """블록(markdown)으로 보내고, webhook이 블록을 거절하면(4xx) 같은 내용을 텍스트로 다시 보낸다."""
    try:
        print(f"Slack notification sent: HTTP {post(payload, webhook)}")
        return
    except urllib.error.HTTPError as error:
        if not (400 <= error.code < 500 and payload.get("blocks")):
            print(f"Slack notification failed: HTTP {error.code}", file=sys.stderr)
            return
        print(f"Slack rejected blocks (HTTP {error.code}), retrying as text", file=sys.stderr)
    except Exception as error:  # 알림 실패는 배포 결과와 무관하다. URL은 출력하지 않는다.
        print(f"Slack notification failed: {type(error).__name__}", file=sys.stderr)
        return
    text_only = {key: value for key, value in payload.items() if key != "blocks"}
    try:
        print(f"Slack notification sent as text: HTTP {post(text_only, webhook)}")
    except Exception as error:
        print(f"Slack notification failed: {type(error).__name__}", file=sys.stderr)


def deliver(payload, env):
    if env.get("DRY_RUN") == "1":
        print(json.dumps(payload, ensure_ascii=False))
        return
    webhook = env.get("SLACK_SERVER_CHANGES_WEBHOOK_URL", "")
    if not webhook:
        print("Slack notification skipped: SLACK_SERVER_CHANGES_WEBHOOK_URL is not set")
        return
    send(payload, webhook)


def notify(pr_values, env):
    """단일 PR 모드(미리보기): 대상 PR이면 즉시 알림 모양을 만든다."""
    if not should_notify(pr_values):
        print(f"Slack notification skipped for #{pr_values.get('PR_NUMBER')}: internal server change")
        return
    deliver(build_payload(pr_values, mention_of(action_apps(pr_values), env)), env)


def notify_deploy(prs, env):
    """배포 모드: 앱 대응이 필요한 PR만 즉시 보낸다. 나머지 대상 PR은 묶음 알림이 맡는다."""
    for pr in prs:
        values = pr_env(pr)
        apps = action_apps(values)
        if not apps:
            print(f"Deferred to digest or skipped: #{values['PR_NUMBER']}")
            continue
        deliver(build_payload(values, mention_of(apps, env)), env)


def notify_digest(prs, env):
    """묶음 모드: 앱 대응이 필요 없는 대상 PR을 한 메시지로 보낸다. 보낼 것이 없으면 보내지 않는다."""
    values = [pr_env(pr) for pr in prs]
    picked = [v for v in values if should_notify(v) and not needs_action(v)]
    print(f"Digest PRs: {[v['PR_NUMBER'] for v in picked]}")
    if picked:
        deliver(build_digest(picked), env)


def main():
    env = os.environ
    if env.get("DIGEST") == "1":
        mode, collect, handle = "digest", digest_prs, notify_digest
    elif env.get("DEPLOY_HEAD_SHA"):
        mode, collect, handle = "deploy", deployed_prs, notify_deploy
    else:
        notify(env, env)
        return
    try:
        prs = collect(env)
    except Exception as error:  # GitHub API 실패는 배포 결과와 무관하다.
        print(f"Slack notification skipped: could not list {mode} PRs ({type(error).__name__})", file=sys.stderr)
        return
    print(f"{mode} PRs: {[pr['number'] for pr in prs]}")
    handle(prs, env)


if __name__ == "__main__":
    main()
