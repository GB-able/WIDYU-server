"""머지 PR 슬랙 알림 스크립트를 전송 없이(DRY_RUN) 실행해 메시지 모양과 건너뛰기 조건을 확인한다(#1220)."""
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import unittest

SCRIPT = Path(__file__).resolve().parent / "notify-slack-merged-pr.py"
_spec = importlib.util.spec_from_file_location("notify_slack", SCRIPT)
notify_slack = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(notify_slack)

BODY = """## 한눈에 보기
알림 목록에 잘못된 카테고리 칩이 표시되는 문제를 고치고, 알림별 아이콘 정보를 추가했습니다. 자세한 기준은 [LLD-0117](https://github.com/x/y/blob/develop/docs/lld/a.md)에 있습니다.
<!-- 리뷰용 메모 -->

## 변경 동작
- 이 절은 보내지 않습니다.

## 앱 대응
**위듀케어: 수정 필요**
- `category`를 변경된 탭 값 기준으로 처리
- `icon` 필드에 따라 아이콘 표시

**위듀: 수정 불필요**

## API 변경 상세
**① 알림 목록 조회**
`GET /api/v1/fcm` · 응답 `content[]`

**`category`** · 값 변경
변경 전: `ALBUM_UPLOAD`
변경 후: `ALBUM`
저장 카테고리 대신 탭 구분 값을 반환합니다.

**② 알림 센터 조회**
`GET /api/v1/notifications` · 응답 `items[]`

**`icon`** · 신규 필드

## 관련 문서와 이슈
- 노션 요청: https://www.notion.so/widyu/abc123def456 , [회의록](https://widyu.notion.site/meeting-789)
- 같은 링크 다시: https://www.notion.so/widyu/abc123def456

<details><summary>상세</summary>숨김</details>

🤖 Generated with [Claude Code](https://claude.com/claude-code)
"""


def run(**env):
    base = {"PATH": os.environ["PATH"], "DRY_RUN": "1", "PR_NUMBER": "1186",
            "PR_TITLE": "알림 목록 <카테고리> 변경", "PR_URL": "https://github.com/GB-able/WIDYU-server/pull/1186",
            "PR_AUTHOR": "dongkyun0713", "PR_BODY": BODY, "PR_LABELS": "bug"}
    return subprocess.run(["python3", "-I", str(SCRIPT)], env={**base, **env}, capture_output=True, text=True, check=True)


def text_of(**env):
    return json.loads(run(**env).stdout)["text"]


class MessageTest(unittest.TestCase):
    def test_order_is_summary_then_app_work_then_api_detail(self):
        text = text_of()
        order = [text.index(part) for part in
                 ("*서버 변경 알림*", "🛠️", "📱 *앱 대응 사항*", "🔧 *API 변경 상세*", "📝 *노션 요청*", "_작성: dongkyun0713")]
        self.assertEqual(order, sorted(order))

    def test_title_summary_and_app_work_are_slack_formatted(self):
        text = text_of()
        self.assertIn("🛠️ *<https://github.com/GB-able/WIDYU-server/pull/1186|#1186 알림 목록 &lt;카테고리&gt; 변경>*", text)
        self.assertIn("<https://github.com/x/y/blob/develop/docs/lld/a.md|LLD-0117>", text)
        self.assertIn("*위듀케어: 수정 필요*\n• `category`를 변경된 탭 값 기준으로 처리\n• `icon` 필드에 따라 아이콘 표시", text)
        self.assertIn("*위듀: 수정 불필요*", text)
        for hidden in ("이 절은 보내지 않습니다", "리뷰용 메모", "숨김", "Generated with"):
            self.assertNotIn(hidden, text)

    def test_api_detail_keeps_before_and_after_on_separate_lines(self):
        text = text_of()
        self.assertIn("*① 알림 목록 조회*\n`GET /api/v1/fcm` · 응답 `content[]`", text)
        self.assertIn("*`category`* · 값 변경\n변경 전: `ALBUM_UPLOAD`\n변경 후: `ALBUM`", text)
        self.assertNotIn("```", text)

    def test_notion_links_are_deduplicated(self):
        text = text_of()
        self.assertIn("📝 *노션 요청* <https://www.notion.so/widyu/abc123def456|노션 1>, "
                      "<https://widyu.notion.site/meeting-789|노션 2>", text)
        self.assertEqual(text.count("abc123def456"), 1)

    def test_long_api_detail_is_cut_between_apis_with_pr_link(self):
        items = "\n\n".join(f"**{chr(0x2460 + i)} API {i}**\n`GET /api/v1/x{i}`\n\n**`f{i}`** · 신규 필드\n" + "설명 " * 60
                            for i in range(10))
        text = text_of(PR_BODY=f"## 한눈에 보기\n요약입니다.\n\n## 앱 대응\n**위듀: 확인 필요**\n\n## API 변경 상세\n{items}")
        last_kept = max(i for i in range(10) if f"*{chr(0x2460 + i)} API {i}*" in text)
        self.assertIn(f"*`f{last_kept}`* · 신규 필드", text)  # 담은 항목은 내용까지 온전하다
        self.assertIn(f"API {9 - last_kept}개 더 바뀌었습니다.", text)
        self.assertIn("개 더 바뀌었습니다. 상세는 <https://github.com/GB-able/WIDYU-server/pull/1186|PR에서> 확인해 주세요.", text)
        self.assertIn("*위듀: 확인 필요*", text)
        self.assertLess(len(text), 2500)

    def test_long_summary_is_cut_at_sentence_boundary(self):
        summary = "첫 문장입니다. " + "길게 이어지는 설명입니다. " * 40
        text = text_of(PR_BODY=f"## 한눈에 보기\n{summary}\n\n## 앱 대응\n앱 대응 없음.")
        line = text.split("\n")[3]
        self.assertTrue(line.startswith("첫 문장입니다."), line)
        self.assertTrue(line.endswith("다."), line)
        self.assertLessEqual(len(line), 400)

    def test_legacy_pr_with_table_and_old_heading_still_reads(self):
        body = "## 한눈에 보기\n요약\n\n## 앱 영향\n| 필드 | 변경 |\n| --- | --- |\n| `icon` | 새 필드 |"
        text = text_of(PR_BODY=body)
        self.assertIn("📱 *앱 대응 사항*\n• `icon` / 새 필드", text)
        self.assertNotIn("| ---", text)

    def test_missing_app_section_is_shown_explicitly(self):
        text = text_of(PR_BODY="## 배경\n\n첫 문단 설명입니다.")
        self.assertIn("첫 문단 설명입니다.", text)
        self.assertIn("📱 *앱 대응 사항*\n앱 대응 없음.", text)
        self.assertNotIn("API 변경 상세", text)


class FilterTest(unittest.TestCase):
    def test_internal_change_without_app_work_is_not_sent(self):
        internal = "## 한눈에 보기\n알림 규칙을 더합니다.\n\n## 앱 대응\n앱 대응 없음."
        for labels in ("Devops", "Refactor,Test", "", "bug,Devops"):
            with self.subTest(labels=labels):
                self.assertIn("skipped for #1186: internal server change", run(PR_LABELS=labels, PR_BODY=internal).stdout)
        legacy = "## 한눈에 보기\n요약\n\n## 앱 영향\n앱 변경은 필요 없습니다."
        self.assertIn("skipped", run(PR_LABELS="Setting", PR_BODY=legacy).stdout)

    def test_user_facing_label_or_app_work_is_sent(self):
        no_app = "## 한눈에 보기\n동작을 바꿉니다.\n\n## 앱 대응\n앱 대응 없음. 서버 동작만 바뀝니다."
        self.assertIn("앱 대응 없음. 서버 동작만 바뀝니다.", text_of(PR_LABELS="Feature", PR_BODY=no_app))
        app_work = "## 한눈에 보기\n필드를 더합니다.\n\n## 앱 대응\n**위듀케어: 수정 필요**\n- 새 필드 표시"
        self.assertIn("• 새 필드 표시", text_of(PR_LABELS="Refactor", PR_BODY=app_work))

    def test_missing_webhook_skips_without_failing(self):
        self.assertIn("skipped", run(DRY_RUN="0").stdout)


class DeployScopeTest(unittest.TestCase):
    def pr(self, number, merge_sha, merged_at="2026-12-01T07:00:00Z"):
        return {"number": number, "merge_commit_sha": merge_sha, "merged_at": merged_at, "title": f"t{number}",
                "html_url": f"https://github.com/o/r/pull/{number}", "user": {"login": "dev"}, "body": "b",
                "labels": [{"name": "bug"}, {"name": "Devops"}]}

    def test_only_prs_merged_by_deployed_commits_in_merge_order(self):
        prs = [self.pr(3, "c3", "2026-12-01T07:30:00Z"), self.pr(2, "c2", "2026-12-01T07:10:00Z"),
               self.pr(1, "old", "2026-11-30T00:00:00Z"), {**self.pr(4, "c4"), "merged_at": None}]
        picked = notify_slack.prs_in_deploy(["c2", "x", "c3", "c4"], prs)
        self.assertEqual([pr["number"] for pr in picked], [2, 3])  # 이전 배포분(1), 머지 안 한 PR(4)은 빠진다

    def test_closing_issue_numbers_are_found_once_in_order(self):
        body = "- Closes #1158\n- fixes #12, Resolved #1158\n- 관련 #99"
        self.assertEqual(notify_slack.closing_issues(body), [1158, 12])

    def test_notion_link_in_linked_issue_is_attached_and_deduplicated(self):
        issue = "기획 요청: https://www.notion.so/widyu/req-1 와 https://www.notion.so/widyu/abc123def456"
        text = text_of(LINKED_ISSUE_BODIES=issue)
        self.assertIn("<https://www.notion.so/widyu/abc123def456|노션 1>", text)
        self.assertIn("<https://www.notion.so/widyu/req-1|노션 3>", text)
        self.assertEqual(text.count("abc123def456"), 1)

    def test_rest_pr_maps_to_single_pr_fields(self):
        values = notify_slack.pr_env(self.pr(7, "c7"))
        self.assertEqual(values["PR_NUMBER"], "7")
        self.assertEqual(values["PR_AUTHOR"], "dev")
        self.assertEqual(values["PR_LABELS"], "bug,Devops")


if __name__ == "__main__":
    unittest.main()
