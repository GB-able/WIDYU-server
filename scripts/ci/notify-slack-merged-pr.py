"""develop에 머지된 PR의 「한눈에 보기」, 「앱 영향」 절과 노션 요청 링크를 팀 슬랙 채널에 보낸다(#1220).

서버 내부 변경은 보내지 않는다. 라벨이 Feature, bug이거나 「앱 영향」에 앱 할 일이 있을 때만 보낸다.

입력(환경변수): PR_NUMBER, PR_TITLE, PR_URL, PR_AUTHOR, PR_BODY, PR_LABELS(쉼표 구분), SLACK_SERVER_CHANGES_WEBHOOK_URL.
DRY_RUN=1이면 보내지 않고 슬랙 JSON만 출력한다. 알림 실패가 워크플로를 실패시키지 않도록 항상 0으로 끝낸다.
PR 본문은 신뢰할 수 없는 입력이다. 셸에 끼워 넣지 않고 환경변수로만 받는다.
"""
import json
import os
import re
import sys
import urllib.request

SUMMARY_KEYS = ("한눈에 보기",)
# PR 템플릿의 「앱 영향」 절. 예전 PR의 「클라이언트 영향」, 「프론트」 제목도 받는다.
APP_KEYS = ("앱 영향", "클라이언트 영향", "프론트")
SUMMARY_LIMIT = 900
# 「앱 영향」은 API 비교 코드 블록이라 요약보다 길게 둔다. 슬랙 메시지 한도(4만 자)보다 훨씬 작다.
APP_LIMIT = 1500
# 사용자가 겪는 동작이 바뀌는 PR 라벨. 앱 수정이 없어도 팀이 알아야 한다.
USER_FACING_LABELS = {"Feature", "bug"}
# 서버 내부 변경 라벨. bug와 함께 붙어도(예: CI 설정 수정) 앱 할 일이 없으면 보내지 않는다.
INTERNAL_LABELS = {"Devops", "Setting", "Test", "Docs", "Refactor"}
# PR 템플릿이 「앱 영향」 절에 쓰는 문장. 이 문장으로 시작하면 앱 할 일이 없다.
NO_APP_CHANGE = "앱 변경은 필요 없습니다"

HEADING = re.compile(r"^#{1,6}\s+(.*?)\s*$")
COMMENT = re.compile(r"<!--.*?-->", re.S)
DETAILS = re.compile(r"<details>.*?</details>", re.S | re.I)
LINK = re.compile(r"\[([^\]]+)\]\((https?://[^)\s]+)\)")
BOLD = re.compile(r"\*\*(.+?)\*\*")
NOTION_URL = re.compile(r"https://(?:www\.)?(?:[\w-]+\.)?notion\.(?:so|site)/[^\s)\]>\"']+")
# PR 끝에 붙는 생성 도구 서명. 마지막 절에 딸려 오지 않게 지운다.
SIGNATURE = re.compile(r"^🤖 Generated with .*$", re.M)


def clean(body):
    text = DETAILS.sub("", COMMENT.sub("", body or "")).replace("\r\n", "\n")
    return SIGNATURE.sub("", text)


def section(body, keys):
    """제목에 keys 중 하나가 든 절의 본문. 없으면 빈 문자열."""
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


def summary_section(body):
    """「한눈에 보기」 절 본문. 없으면 첫 문단을 쓴다."""
    return section(body, SUMMARY_KEYS) or first_paragraph(body)


def notion_links(body):
    """PR 본문 어디에 있든 노션 주소를 순서대로 중복 없이 모은다."""
    return list(dict.fromkeys(NOTION_URL.findall(body or "")))


def should_notify(env):
    """서버 내부 변경(리팩터링, CI, 모니터링, 테스트, 문서)은 보내지 않는다.
    「앱 영향」에 앱 할 일이 적혀 있으면 항상 보낸다. 그 밖에는 내부 라벨이 없고 사용자 동작 라벨이 있을 때만 보낸다."""
    app = section(env.get("PR_BODY", ""), APP_KEYS)
    if app and not app.startswith(NO_APP_CHANGE):
        return True
    labels = {label.strip() for label in env.get("PR_LABELS", "").split(",") if label.strip()}
    if labels & INTERNAL_LABELS:
        return False
    return bool(labels & USER_FACING_LABELS)


def escape(text):
    return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")


TABLE_SEPARATOR = re.compile(r"^\|[\s:|-]+\|$")


def tables_to_bullets(text):
    """슬랙은 마크다운 표를 그리지 못한다. 머리행과 구분행을 버리고 각 행을 한 줄 항목으로 바꾼다."""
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
        result.append("• " + " / ".join(cells))
    return "\n".join(result)


def to_slack(text):
    """GitHub 마크다운의 표, 굵게, 링크를 슬랙 mrkdwn으로 바꾸고 슬랙 제어 문자를 이스케이프한다."""
    text = LINK.sub(lambda m: f"<{m.group(2)}|{m.group(1)}>", escape(tables_to_bullets(text)))
    return BOLD.sub(r"*\1*", text)


def truncate(text, limit):
    """limit에서 자르고 …를 붙인다. 코드 블록 중간에서 잘리면 블록을 닫아 슬랙 서식이 깨지지 않게 한다."""
    if len(text) <= limit:
        return text
    cut = text[: limit - 1].rstrip() + "…"
    if cut.count("```") % 2 == 1:
        cut += "\n```"
    return cut


def build_payload(env):
    number = env.get("PR_NUMBER", "")
    title = escape(env.get("PR_TITLE", ""))
    url = env.get("PR_URL", "")
    body = env.get("PR_BODY", "")
    summary = truncate(to_slack(summary_section(body)), SUMMARY_LIMIT)
    if not summary:
        summary = "PR 본문에 요약이 없습니다. 링크에서 확인해 주세요."
    app = truncate(to_slack(section(body, APP_KEYS)), APP_LIMIT)
    if not app:
        app = "PR에 적혀 있지 않습니다. 작성자에게 확인해 주세요."
    lines = [f"🛠️ *서버 변경* <{url}|#{number} {title}>", summary, f"📱 *앱 변경 필요*\n{app}"]
    links = notion_links(body)
    if links:
        refs = ", ".join(f"<{link}|노션 {index}>" for index, link in enumerate(links, 1))
        lines.append(f"📝 *노션 요청* {refs}")
    lines.append(f"_작성 {env.get('PR_AUTHOR', '')} · 머지되어 개발 서버에 곧 배포됩니다_")
    return {"text": "\n\n".join(lines), "unfurl_links": False, "unfurl_media": False}


def main():
    env = os.environ
    if not should_notify(env):
        print("Slack notification skipped: internal server change (no user-facing label, no app impact)")
        return
    payload = build_payload(env)
    if env.get("DRY_RUN") == "1":
        print(json.dumps(payload, ensure_ascii=False))
        return
    webhook = env.get("SLACK_SERVER_CHANGES_WEBHOOK_URL", "")
    if not webhook:
        print("Slack notification skipped: SLACK_SERVER_CHANGES_WEBHOOK_URL is not set")
        return
    request = urllib.request.Request(webhook, data=json.dumps(payload).encode(), method="POST",
                                     headers={"Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(request, timeout=10) as response:
            print(f"Slack notification sent: HTTP {response.status}")
    except Exception as error:  # 알림 실패는 머지 결과와 무관하다. URL은 출력하지 않는다.
        print(f"Slack notification failed: {type(error).__name__}", file=sys.stderr)


if __name__ == "__main__":
    main()
