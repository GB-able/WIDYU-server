"""머지 PR 슬랙 알림 스크립트를 전송 없이(DRY_RUN) 실행해 메시지 모양과 건너뛰기 조건을 확인한다(#1220)."""
import contextlib
import importlib.util
import io
import json
import os
from pathlib import Path
import subprocess
import unittest
from unittest import mock
import urllib.error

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
- Closes #1158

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
                 ("*서버 변경 알림*", "🛠️", "📱 *앱 대응 사항*", "🔧 *API 변경 상세*", "_작성: dongkyun0713")]
        self.assertEqual(order, sorted(order))
        self.assertNotIn("Closes #1158", text)  # 「관련 문서와 이슈」 절은 보내지 않는다

    def test_title_summary_and_app_work_are_slack_formatted(self):
        text = text_of()
        self.assertIn("🛠️ *알림 목록 &lt;카테고리&gt; 변경*", text)
        self.assertNotIn("pull/1186", text)  # PR 링크는 쓰지 않는다
        self.assertNotIn("#1186", text)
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

    def test_long_api_detail_is_cut_between_apis(self):
        items = "\n\n".join(f"**{chr(0x2460 + i)} API {i}**\n`GET /api/v1/x{i}`\n\n**`f{i}`** · 신규 필드\n" + "설명 " * 60
                            for i in range(10))
        text = text_of(PR_BODY=f"## 한눈에 보기\n요약입니다.\n\n## 앱 대응\n**위듀: 확인 필요**\n\n## API 변경 상세\n{items}")
        last_kept = max(i for i in range(10) if f"*{chr(0x2460 + i)} API {i}*" in text)
        self.assertIn(f"*`f{last_kept}`* · 신규 필드", text)  # 담은 항목은 내용까지 온전하다
        self.assertIn(f"_API {9 - last_kept}개가 더 바뀌었습니다. 길어서 생략했습니다._", text)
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

    def test_rest_pr_maps_to_single_pr_fields(self):
        values = notify_slack.pr_env(self.pr(7, "c7"))
        self.assertEqual(values["PR_NUMBER"], "7")
        self.assertEqual(values["PR_AUTHOR"], "dev")
        self.assertEqual(values["PR_LABELS"], "bug,Devops")


def rest_pr(number, body, labels=("bug",)):
    return {"number": number, "merge_commit_sha": f"c{number}", "merged_at": f"2026-12-01T0{number % 10}:00:00Z",
            "title": f"PR {number}", "html_url": f"https://github.com/o/r/pull/{number}", "user": {"login": "dev"},
            "body": body, "labels": [{"name": name} for name in labels]}


ACTION_BODY = "## 한눈에 보기\n필드를 더했습니다. 상세 설명입니다.\n\n## 앱 대응\n**위듀케어: 수정 필요**\n- 표시\n\n**위듀: 수정 불필요**"
NO_ACTION_BODY = "## 한눈에 보기\n홈 진입 알림을 끕니다. 지도 알림은 그대로입니다.\n\n## 앱 대응\n앱 대응 없음."


def printed(function, *args):
    out = io.StringIO()
    with contextlib.redirect_stdout(out):
        function(*args)
    return out.getvalue()


class ActionTest(unittest.TestCase):
    def test_action_apps_follow_status_marks(self):
        apps = notify_slack.action_apps
        self.assertEqual(apps({"PR_BODY": ACTION_BODY}), ["위듀케어"])
        self.assertEqual(apps({"PR_BODY": "## 앱 대응\n**위듀: 확인 필요**\n**위듀케어: 수정 불필요**"}), ["위듀"])
        self.assertEqual(apps({"PR_BODY": NO_ACTION_BODY}), [])
        self.assertEqual(apps({"PR_BODY": "## 한눈에 보기\n요약"}), [])
        self.assertEqual(apps({"PR_BODY": "## 앱 영향\n- 새 필드를 표시합니다."}), ["위듀", "위듀케어"])  # 예전 형식

    def test_mentions_use_slack_user_and_group_ids_and_are_optional(self):
        env = {"SLACK_MENTION_WIDYU_CARE": "U123, S456", "SLACK_MENTION_WIDYU": "U123"}
        self.assertEqual(notify_slack.mention_of(["위듀케어", "위듀"], env), "<@U123> <!subteam^S456>")
        self.assertEqual(notify_slack.mention_of(["위듀케어"], {}), "")
        text = text_of(PR_BODY=ACTION_BODY, SLACK_MENTION_WIDYU_CARE="U999")
        self.assertTrue(text.startswith("*서버 변경 알림* · <@U999> 앱 대응이 필요합니다"), text[:80])

    def test_deploy_sends_only_prs_that_need_app_work(self):
        prs = [rest_pr(1, ACTION_BODY), rest_pr(2, NO_ACTION_BODY), rest_pr(3, NO_ACTION_BODY, ("Devops",))]
        out = printed(notify_slack.notify_deploy, prs, {"DRY_RUN": "1"})
        payloads = [json.loads(line) for line in out.splitlines() if line.startswith("{")]
        self.assertEqual(len(payloads), 1)
        self.assertIn("*PR 1*", payloads[0]["text"])
        self.assertIn("Deferred to digest or skipped: #2", out)


class MarkdownBlockTest(unittest.TestCase):
    def test_body_is_a_markdown_block_with_headings_and_no_pr_link(self):
        payload = json.loads(run().stdout)
        markdown = payload["blocks"][-1]
        self.assertEqual(markdown["type"], "markdown")
        md = markdown["text"]
        order = [md.index(part) for part in
                 ("## 🛠️ 알림 목록 <카테고리> 변경", "### 🖥️ 서버 변경", "### 📱 앱 대응", "### 🔧 API 변경 상세", "_작성: dongkyun0713")]
        self.assertEqual(order, sorted(order))
        self.assertIn("**위듀케어: 수정 필요**\n- `category`를 변경된 탭 값 기준으로 처리", md)
        self.assertIn("변경 전: `ALBUM_UPLOAD`\n변경 후: `ALBUM`", md)
        self.assertNotIn("pull/1186", md)
        for hidden in ("이 절은 보내지 않습니다", "리뷰용 메모", "Closes #1158", "Generated with"):
            self.assertNotIn(hidden, md)

    def test_table_becomes_list_in_markdown_block(self):
        body = "## 한눈에 보기\n요약\n\n## 앱 영향\n| 필드 | 변경 |\n| --- | --- |\n| `icon` | 새 필드 |"
        md = json.loads(run(PR_BODY=body).stdout)["blocks"][-1]["text"]
        self.assertIn("### 📱 앱 대응\n\n- `icon` / 새 필드", md)
        self.assertNotIn("| ---", md)

    def test_mention_is_a_separate_block_outside_markdown(self):
        payload = json.loads(run(PR_BODY=ACTION_BODY, SLACK_MENTION_WIDYU_CARE="U999").stdout)
        self.assertEqual(payload["blocks"][0], {"type": "section", "text": {"type": "mrkdwn", "text": "<@U999> 앱 대응이 필요합니다"}})
        self.assertNotIn("<@", payload["blocks"][1]["text"])

    def test_rejected_blocks_are_resent_as_text_but_server_errors_are_not(self):
        payload = {"text": "t", "blocks": [{"type": "markdown", "text": "m"}]}
        rejected = urllib.error.HTTPError("https://hooks", 400, "invalid_blocks", None, None)
        with mock.patch.object(notify_slack, "post", side_effect=[rejected, 200]) as post:
            printed(notify_slack.send, payload, "https://hooks")
        self.assertEqual(post.call_count, 2)
        self.assertNotIn("blocks", post.call_args_list[1].args[0])
        self.assertEqual(post.call_args_list[1].args[0]["text"], "t")
        down = urllib.error.HTTPError("https://hooks", 503, "unavailable", None, None)
        with mock.patch.object(notify_slack, "post", side_effect=[down]) as post:
            printed(notify_slack.send, payload, "https://hooks")
        self.assertEqual(post.call_count, 1)


class DigestTest(unittest.TestCase):
    def test_digest_lists_user_facing_prs_without_app_work_one_line_each(self):
        prs = [rest_pr(1, ACTION_BODY), rest_pr(2, NO_ACTION_BODY), rest_pr(3, NO_ACTION_BODY, ("Devops",)),
               rest_pr(4, "## 한눈에 보기\n위치 카드 시간을 고칩니다.", ("Feature",))]
        out = printed(notify_slack.notify_digest, prs, {"DRY_RUN": "1"})
        payload = json.loads(next(line for line in out.splitlines() if line.startswith("{")))
        text, markdown = payload["text"], payload["blocks"][-1]["text"]
        self.assertTrue(text.startswith("*서버 변경 요약* · 개발 서버 배포 2건"))
        self.assertIn("• *PR 2*\n   홈 진입 알림을 끕니다.", text)
        self.assertTrue(markdown.startswith("## 📋 서버 변경 요약 · 배포 2건"))
        self.assertIn("- **PR 2**  \n  홈 진입 알림을 끕니다.", markdown)
        self.assertNotIn("지도 알림은 그대로입니다", text)  # 요약은 첫 문장만
        self.assertIn("*PR 4*", text)
        self.assertNotIn("*PR 1*", text)  # 앱 대응 필요는 배포 때 이미 보냈다
        self.assertNotIn("*PR 3*", text)  # 내부 변경
        self.assertNotIn("github.com/o/r/pull", text + markdown)

    def test_empty_digest_is_not_sent(self):
        out = printed(notify_slack.notify_digest, [rest_pr(3, NO_ACTION_BODY, ("Devops",))], {"DRY_RUN": "1"})
        self.assertNotIn("{", out)

    def test_bounds_run_from_deploy_live_at_previous_digest_to_latest_deploy(self):
        runs = [{"head_sha": "d3", "updated_at": "2026-12-02T08:00:00Z"},
                {"head_sha": "d2", "updated_at": "2026-12-01T20:00:00Z"},
                {"head_sha": "d1", "updated_at": "2026-12-01T10:00:00Z"}]
        bounds = notify_slack.digest_bounds
        self.assertEqual(bounds(runs, "2026-12-01T23:59:00Z"), ("d2", "d3"))
        self.assertEqual(bounds(runs, "2026-12-02T09:00:00Z"), ("d3", "d3"))  # 그 뒤 배포 없음 → 보낼 것 없음
        self.assertEqual(bounds(runs, "2026-11-30T00:00:00Z"), (None, "d3"))
        self.assertEqual(bounds([], "2026-12-01T00:00:00Z"), (None, None))


if __name__ == "__main__":
    unittest.main()
