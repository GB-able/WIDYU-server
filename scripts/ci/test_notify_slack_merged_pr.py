"""머지 PR 슬랙 알림 스크립트를 전송 없이(DRY_RUN) 실행해 메시지 모양과 건너뛰기 조건을 확인한다(#1220)."""
import json
import os
from pathlib import Path
import subprocess
import unittest

SCRIPT = Path(__file__).resolve().parent / "notify-slack-merged-pr.py"

BODY = """## 한눈에 보기
보호자 홈에 들어갈 때 **어르신에게 위치 확인 알림**을 보내지 않습니다. 자세한 기준은 [LLD-0200](https://github.com/x/y/blob/develop/docs/lld/a.md)에 있습니다.
<!-- 리뷰용 메모 -->

## 변경 동작
- 이 절은 보내지 않습니다.

## 앱 영향
위듀케어 홈 진입 시 **위치 확인 요청 호출**을 지우면 됩니다. 응답 형식은 같습니다.

## 관련 문서와 이슈
- 노션 요청: https://www.notion.so/widyu/abc123def456 , [회의록](https://widyu.notion.site/meeting-789)
- 같은 링크 다시: https://www.notion.so/widyu/abc123def456

<details><summary>상세</summary>숨김</details>
"""


def run(**env):
    base = {"PATH": os.environ["PATH"], "DRY_RUN": "1", "PR_NUMBER": "1164",
            "PR_TITLE": "보호자 홈 진입 <알림> 제거", "PR_URL": "https://github.com/GB-able/WIDYU-server/pull/1164",
            "PR_AUTHOR": "dongkyun0713", "PR_BODY": BODY, "PR_LABELS": "Feature"}
    return subprocess.run(["python3", "-I", str(SCRIPT)], env={**base, **env}, capture_output=True, text=True, check=True)


class NotifySlackMergedPrTest(unittest.TestCase):
    def test_message_has_number_title_link_author_and_only_summary_section(self):
        text = json.loads(run().stdout)["text"]
        self.assertIn("<https://github.com/GB-able/WIDYU-server/pull/1164|#1164 보호자 홈 진입 &lt;알림&gt; 제거>", text)
        self.assertIn("*어르신에게 위치 확인 알림*을 보내지 않습니다", text)
        self.assertIn("<https://github.com/x/y/blob/develop/docs/lld/a.md|LLD-0200>", text)
        self.assertIn("작성 dongkyun0713", text)
        self.assertNotIn("이 절은 보내지 않습니다", text)
        self.assertNotIn("리뷰용 메모", text)

    def test_app_impact_section_and_notion_links_are_included(self):
        text = json.loads(run().stdout)["text"]
        self.assertIn("📱 *앱 변경 필요*\n위듀케어 홈 진입 시 *위치 확인 요청 호출*을 지우면 됩니다.", text)
        self.assertIn("📝 *노션 요청* <https://www.notion.so/widyu/abc123def456|노션 1>, "
                      "<https://widyu.notion.site/meeting-789|노션 2>", text)
        self.assertEqual(text.count("abc123def456"), 1)  # 본문에 두 번 있어도 노션 줄에 한 번만

    def test_missing_app_impact_is_shown_and_no_notion_line_without_links(self):
        text = json.loads(run(PR_BODY="## 한눈에 보기\n요약입니다.").stdout)["text"]
        self.assertIn("📱 *앱 변경 필요*\nPR에 적혀 있지 않습니다", text)
        self.assertNotIn("노션 요청", text)
        legacy = json.loads(run(PR_BODY="## 한눈에 보기\n요약\n\n## 클라이언트 영향\n없습니다.").stdout)["text"]
        self.assertIn("📱 *앱 변경 필요*\n없습니다.", legacy)
        signed = json.loads(run(PR_BODY="## 앱 영향\n없습니다.\n\n🤖 Generated with [Claude Code](https://claude.com)").stdout)
        self.assertNotIn("Generated with", signed["text"])

    def test_markdown_table_becomes_bullets_without_header(self):
        body = ("## 한눈에 보기\n요약\n\n## 앱 영향\n| 필드 | 변경 |\n| --- | --- |\n"
                "| `icon` | 새 필드 |\n| `category` | 탭 값 |")
        text = json.loads(run(PR_BODY=body).stdout)["text"]
        self.assertIn("• `icon` / 새 필드\n• `category` / 탭 값", text)
        self.assertNotIn("| ---", text)
        self.assertNotIn("필드 / 변경", text)

    def test_api_diff_code_block_passes_through_and_stays_closed_when_cut(self):
        block = ("```\nGET /api/v1/fcm  알림 목록\n  응답 content[]\n"
                 "  ~ category  ALBUM_UPLOAD → ALBUM   저장 카테고리 대신 탭 값\n"
                 "  + icon      string, 항상 있음       ALBUM | LOCATION\n```\n위듀케어: 기본 아이콘을 띄웁니다.")
        text = json.loads(run(PR_BODY="## 한눈에 보기\n요약\n\n## 앱 영향\n" + block).stdout)["text"]
        self.assertIn("```\nGET /api/v1/fcm  알림 목록\n  응답 content[]\n  ~ category  ALBUM_UPLOAD → ALBUM", text)
        self.assertIn("  + icon      string, 항상 있음       ALBUM | LOCATION\n```\n위듀케어:", text)
        long_block = "```\n" + "  + field     string\n" * 200 + "```"
        cut = json.loads(run(PR_BODY="## 한눈에 보기\n요약\n\n## 앱 영향\n" + long_block).stdout)["text"]
        self.assertEqual(cut.count("```") % 2, 0)
        self.assertIn("…\n```", cut)

    def test_body_without_summary_section_falls_back_to_first_paragraph(self):
        text = json.loads(run(PR_BODY="## 배경\n\n첫 문단 설명입니다.\n\n## 검증\n- 통과").stdout)["text"]
        self.assertIn("첫 문단 설명입니다.", text)

    def test_empty_body_and_long_summary_are_handled(self):
        self.assertIn("요약이 없습니다", json.loads(run(PR_BODY="").stdout)["text"])
        long_text = json.loads(run(PR_BODY="## 한눈에 보기\n" + "가" * 2000).stdout)["text"]
        self.assertIn("가" * 800 + "", long_text)
        self.assertIn("…", long_text)
        self.assertLess(len(long_text), 1300)

    def test_internal_change_without_app_work_is_not_sent(self):
        internal = "## 한눈에 보기\n알림 규칙을 더합니다.\n\n## 앱 영향\n앱 변경은 필요 없습니다."
        for labels in ("Devops", "Refactor,Test", "", "bug,Devops"):
            with self.subTest(labels=labels):
                result = run(PR_LABELS=labels, PR_BODY=internal)
                self.assertIn("skipped: internal server change", result.stdout)
        self.assertIn("skipped", run(PR_LABELS="Docs", PR_BODY="## 한눈에 보기\n문서만 고칩니다.").stdout)

    def test_user_facing_label_or_app_work_is_sent(self):
        internal = "## 한눈에 보기\n동작을 바꿉니다.\n\n## 앱 영향\n앱 변경은 필요 없습니다."
        self.assertIn("서버 변경", json.loads(run(PR_LABELS="bug", PR_BODY=internal).stdout)["text"])
        app_work = "## 한눈에 보기\n필드를 더합니다.\n\n## 앱 영향\n위듀케어: 새 필드를 표시합니다."
        self.assertIn("새 필드를 표시합니다", json.loads(run(PR_LABELS="Refactor", PR_BODY=app_work).stdout)["text"])

    def test_missing_webhook_skips_without_failing(self):
        result = run(DRY_RUN="0")
        self.assertIn("skipped", result.stdout)


if __name__ == "__main__":
    unittest.main()
