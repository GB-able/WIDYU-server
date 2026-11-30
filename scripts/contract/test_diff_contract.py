"""diff_contract.py가 LLD-0198 5.5 표대로 분류하는지 확인한다(AC6)."""
import copy
import os
import sys
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import diff_contract as dc  # noqa: E402

BASE = {
    "envelope": {"eventId": {"presence": "REQUIRED", "stage": "ENQUEUE"}},
    "types": {
        "SAFE_ZONE_EXITED": {
            "recipients": ["GUARDIAN"], "delivery": "PUSH_AND_CENTER", "channel": "widyu_default_channel",
            "appMustHandle": False, "deepLinks": {"GUARDIAN": ["/location?seniorId={seniorId}"]},
            "keys": {
                "seniorId": {"presence": "REQUIRED", "idKind": "MEMBER_ID"},
                "zoneName": {"presence": "OPTIONAL", "idKind": "NONE"},
                "entityId": {"presence": "CONDITIONAL", "idKind": "INCIDENT_REF", "condition": "정상 경로에만"},
            },
        },
    },
}


def changed(edit):
    head = copy.deepcopy(BASE)
    edit(head["types"]["SAFE_ZONE_EXITED"], head)
    return dc.diff(BASE, head)


class DiffContractTest(unittest.TestCase):

    def assertOverall(self, edit, expected):
        rows = changed(edit)
        self.assertEqual(dc.overall(rows), expected, rows)

    def test_알림_타입을_지우거나_이름을_바꾸면_BREAKING(self):
        self.assertOverall(lambda t, h: h["types"].pop("SAFE_ZONE_EXITED"), "BREAKING")

    def test_필수_키를_지우면_BREAKING(self):
        self.assertOverall(lambda t, h: t["keys"].pop("seniorId"), "BREAKING")

    def test_필수_키를_선택_키로_바꾸면_BREAKING(self):
        self.assertOverall(lambda t, h: t["keys"]["seniorId"].update(presence="OPTIONAL"), "BREAKING")

    def test_ID_종류를_바꾸면_BREAKING(self):
        self.assertOverall(lambda t, h: t["keys"]["seniorId"].update(idKind="SENIOR_PROFILE_ID"), "BREAKING")

    def test_받는_앱에서_기존_대상을_빼면_BREAKING(self):
        self.assertOverall(lambda t, h: t.update(recipients=[]), "BREAKING")

    def test_푸시를_알림센터_전용으로_바꾸면_BREAKING(self):
        self.assertOverall(lambda t, h: t.update(delivery="CENTER_ONLY"), "BREAKING")

    def test_딥링크_경로를_바꾸면_REVIEW_REQUIRED(self):
        self.assertOverall(lambda t, h: t["deepLinks"].update(GUARDIAN=["/home"]), "REVIEW_REQUIRED")

    def test_선택_키를_지우면_REVIEW_REQUIRED(self):
        self.assertOverall(lambda t, h: t["keys"].pop("zoneName"), "REVIEW_REQUIRED")

    def test_선택_키를_필수_키로_바꾸면_REVIEW_REQUIRED(self):
        self.assertOverall(lambda t, h: t["keys"]["zoneName"].update(presence="REQUIRED"), "REVIEW_REQUIRED")

    def test_조건부_조건이나_채널을_바꾸면_REVIEW_REQUIRED(self):
        self.assertOverall(lambda t, h: t["keys"]["entityId"].update(presence="OPTIONAL"), "REVIEW_REQUIRED")
        self.assertOverall(lambda t, h: t.update(channel="widyu_safety_channel"), "REVIEW_REQUIRED")

    def test_선택_키나_새_알림_타입을_더하면_ADDITIVE(self):
        self.assertOverall(lambda t, h: t["keys"].update(extra={"presence": "OPTIONAL", "idKind": "NONE"}),
                           "ADDITIVE")
        self.assertOverall(lambda t, h: h["types"].update(NEW_TYPE=copy.deepcopy(t)), "ADDITIVE")

    def test_조건_설명_문구만_바꾸면_UNCHANGED(self):
        self.assertOverall(lambda t, h: t["keys"]["entityId"].update(condition="정상 경로에서만 보낸다"), "UNCHANGED")

    def test_바뀐_것이_없으면_UNCHANGED(self):
        self.assertEqual(dc.diff(BASE, copy.deepcopy(BASE)), [])
        self.assertEqual(dc.overall([]), "UNCHANGED")


if __name__ == "__main__":
    unittest.main()
