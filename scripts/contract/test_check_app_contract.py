"""check_app_contract.py 단위 테스트(LLD-0198 AC11, AC12, AC14)."""
import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import check_app_contract as cac  # noqa: E402


def contract_type(recipients, delivery="PUSH_AND_CENTER", must=False, links=None, channel="widyu_default_channel",
                  keys=None):
    return {"recipients": recipients, "delivery": delivery, "appMustHandle": must,
            "deepLinks": links or {}, "channel": channel, "keys": keys or {}}


CONTRACT = {"types": {
    "SAFE_ZONE_EXITED": contract_type(["GUARDIAN"], links={"GUARDIAN": ["/location?seniorId={seniorId}"]},
                                      keys={"seniorId": {}}),
    "HEART_RATE_EMERGENCY": contract_type(["GUARDIAN"], must=True, channel="widyu_safety_channel"),
    "ALBUM_LIKED": contract_type(["SENIOR", "GUARDIAN"], links={
        "SENIOR": ["/album/post?postId={entityId}"], "GUARDIAN": ["/post?postId={entityId}"]}),
    "FOLLOWUP_SURVEY_REQUESTED": contract_type(["SENIOR"], links={"SENIOR": ["/survey"]}),
    "MEDICATION_PROOF_MISSING": contract_type(["GUARDIAN"], links={"GUARDIAN": ["/goal/medicine?seniorId={seniorId}"]}),
    "POINT_EARNED": contract_type(["SENIOR"], delivery="CENTER_ONLY", links={"SENIOR": ["/my/point"]}),
}}


def make_app(root, enum_values, routes, extra=""):
    lib = os.path.join(root, "lib")
    os.makedirs(lib)
    with open(os.path.join(lib, "notification_type.dart"), "w") as f:
        f.write("enum NotificationType {\n" + ",\n".join(f"  x{i}('{v}')" for i, v in enumerate(enum_values))
                + ";\n}\n")
    with open(os.path.join(lib, "app_route.dart"), "w") as f:
        f.write("enum AppRoute {\n" + ",\n".join(f"  r{i}('{r}')" for i, r in enumerate(routes)) + ";\n}\n")
    with open(os.path.join(lib, "channels.dart"), "w") as f:
        f.write("const a = 'widyu_default_channel'; const b = 'widyu_safety_channel';\n" + extra)
    return root


class CheckAppContractTest(unittest.TestCase):

    def run_check(self, senior=None, guardian=None):
        return cac.check(CONTRACT, {"SENIOR": senior, "GUARDIAN": guardian})

    def apps(self, tmp):
        senior = cac.read_app(make_app(os.path.join(tmp, "widyu"), ["ALBUM_LIKED"], ["/album", "/album/post"]))
        guardian = cac.read_app(make_app(os.path.join(tmp, "care"), ["HEART_RATE_EMERGENCY"],
                                         ["/location", "/post/:albumId", "/goal", "medicine"]))
        return senior, guardian

    def test_받는_앱이_아닌_알림과_알림센터_전용_알림은_비교하지_않는다(self):
        with tempfile.TemporaryDirectory() as tmp:
            _, guardian = self.apps(tmp)
            senior = cac.read_app(make_app(os.path.join(tmp, "widyu2"),
                                           ["ALBUM_LIKED", "POINT_EARNED", "SAFE_ZONE_EXITED"], ["/album", "/album/post"]))
            rows = self.run_check(senior, guardian)
        self.assertNotIn("VIOLATION", {r[0] for r in rows if r[1] == "widyu" and r[3] == "enum"})
        senior_types = {r[2] for r in rows if r[1] == "widyu"}
        self.assertNotIn("POINT_EARNED", senior_types)
        self.assertNotIn("SAFE_ZONE_EXITED", senior_types)

    def test_라우트가_없는_딥링크는_위반이고_앱별_변환과_자식_라우트를_따른다(self):
        with tempfile.TemporaryDirectory() as tmp:
            rows = self.run_check(*self.apps(tmp))
        deeplink = {(r[1], r[2]): r[0] for r in rows if r[3] == "deeplink"}
        self.assertEqual(deeplink[("widyu", "FOLLOWUP_SURVEY_REQUESTED")], "VIOLATION")
        self.assertEqual(deeplink[("widyu", "ALBUM_LIKED")], "OK")
        self.assertEqual(deeplink[("care", "ALBUM_LIKED")], "OK")
        self.assertEqual(deeplink[("care", "MEDICATION_PROOF_MISSING")], "OK")

    def test_앱이_반드시_알아야_하는_타입을_모르거나_서버가_안_보내는_타입을_기다리면_위반이다(self):
        with tempfile.TemporaryDirectory() as tmp:
            guardian = cac.read_app(make_app(os.path.join(tmp, "care"), ["GOAL_ACHIEVED_OLD"], ["/location"]))
            rows = self.run_check(None, guardian)
        found = {(r[2], r[3]): r[0] for r in rows if r[1] == "care"}
        self.assertEqual(found[("HEART_RATE_EMERGENCY", "must-handle")], "VIOLATION")
        self.assertEqual(found[("GOAL_ACHIEVED_OLD", "enum")], "VIOLATION")

    def test_키는_다른_알림의_키로_판단하지_않고_분석_불가로_둔다(self):
        with tempfile.TemporaryDirectory() as tmp:
            rows = self.run_check(*self.apps(tmp))
        keys = [r for r in rows if r[3] == "keys"]
        self.assertTrue(keys)
        self.assertTrue(all(r[0] == "UNKNOWN" for r in keys))

    def test_앱을_읽지_못하면_정상이나_분석_불가와_구분해_건너뜀으로_표시한다(self):
        with tempfile.TemporaryDirectory() as tmp:
            _, guardian = self.apps(tmp)
            rows = self.run_check(cac.read_app(os.path.join(tmp, "없는-경로")), guardian)
        senior = [r for r in rows if r[1] == "widyu"]
        self.assertEqual([r[0] for r in senior], ["SKIPPED"])
        self.assertIn("OK", {r[0] for r in rows if r[1] == "care"})


if __name__ == "__main__":
    unittest.main()
