#!/usr/bin/env python3
"""두 알림 계약 파일을 비교해 이미 설치된 앱에 줄 수 있는 위험을 분류한다(LLD-0198 5.5).

  git show origin/develop:docs/contracts/fcm-contract.json > /tmp/base.json
  python3 scripts/contract/diff_contract.py /tmp/base.json docs/contracts/fcm-contract.json [--json]

실제 호환성을 보장하는 검사기가 아니라 잠재적 하위 호환성 위험을 분류하는 도구다. 예를 들어 딥링크가
바뀌어도 옛 앱이 두 경로를 다 받으면 문제가 없을 수 있다. 분류는 BREAKING, REVIEW_REQUIRED, ADDITIVE,
UNCHANGED이고, 막지 않는 검사라 종료 코드는 항상 0이다. BREAKING이면 PR 본문에 옛 앱 영향을 적는다.
"""
import argparse
import json
import sys

ORDER = ["UNCHANGED", "ADDITIVE", "REVIEW_REQUIRED", "BREAKING"]


def diff_keys(type_name, base, head, label):
    """키 규칙 비교. 반환: (분류, 타입, 설명) 목록."""
    rows = []
    for key in sorted(set(base) | set(head)):
        b, h = base.get(key), head.get(key)
        where = f"{label} {key}"
        if b is None:
            rows.append(("ADDITIVE", type_name, f"{where} 추가({h['presence']})"))
            continue
        if h is None:
            cls = "BREAKING" if b["presence"] == "REQUIRED" else "REVIEW_REQUIRED"
            rows.append((cls, type_name, f"{where} 삭제({b['presence']})"))
            continue
        if b["presence"] != h["presence"]:
            if b["presence"] == "REQUIRED":
                cls = "BREAKING"           # 필수였던 키를 앱이 믿고 읽는다
            else:
                cls = "REVIEW_REQUIRED"    # 선택 -> 필수(서버 생산자 계약 변경), 조건부 조건 변경
            rows.append((cls, type_name, f"{where} {b['presence']} -> {h['presence']}"))
        if b.get("idKind") != h.get("idKind"):
            rows.append(("BREAKING", type_name, f"{where} ID 종류 {b.get('idKind')} -> {h.get('idKind')}"))
        if b.get("only") != h.get("only"):
            rows.append(("REVIEW_REQUIRED", type_name, f"{where} 받는 앱 한정 {b.get('only')} -> {h.get('only')}"))
        if b.get("condition") != h.get("condition") and b["presence"] == h["presence"]:
            # ponytail: 조건 설명의 뜻이 바뀌었는지 문구로는 알 수 없다. presence가 같으면 문구 변경으로 본다.
            rows.append(("UNCHANGED", type_name, f"{where} 조건 설명 문구 변경"))
    return rows


def diff(base, head):
    rows = []
    rows += diff_keys("*envelope", base.get("envelope", {}), head.get("envelope", {}), "공통 키")
    bt, ht = base["types"], head["types"]
    for name in sorted(set(bt) - set(ht)):
        rows.append(("BREAKING", name, "알림 타입 삭제 또는 이름 변경"))
    for name in sorted(set(ht) - set(bt)):
        rows.append(("ADDITIVE", name, "새 알림 타입"))
    for name in sorted(set(bt) & set(ht)):
        b, h = bt[name], ht[name]
        for r in sorted(set(b["recipients"]) - set(h["recipients"])):
            rows.append(("BREAKING", name, f"받는 앱에서 {r} 제거"))
        for r in sorted(set(h["recipients"]) - set(b["recipients"])):
            rows.append(("ADDITIVE", name, f"받는 앱에 {r} 추가"))
        if b["delivery"] != h["delivery"]:
            cls = "REVIEW_REQUIRED"
            if h["delivery"] == "CENTER_ONLY":
                cls = "BREAKING"           # 푸시를 기다리던 앱이 더는 받지 못한다
            rows.append((cls, name, f"전달 방식 {b['delivery']} -> {h['delivery']}"))
        for recipient in sorted(set(b.get("deepLinks", {})) & set(h.get("deepLinks", {}))):
            if b["deepLinks"][recipient] != h["deepLinks"][recipient]:
                rows.append(("REVIEW_REQUIRED", name,
                             f"{recipient} 딥링크 {b['deepLinks'][recipient]} -> {h['deepLinks'][recipient]}"))
        if b.get("channel") != h.get("channel"):
            rows.append(("REVIEW_REQUIRED", name, f"채널 {b.get('channel')} -> {h.get('channel')}"))
        if not b.get("appMustHandle") and h.get("appMustHandle"):
            rows.append(("REVIEW_REQUIRED", name, "앱 처리 필수로 바뀜"))
        rows += diff_keys(name, b.get("keys", {}), h.get("keys", {}), "키")
    return rows


def overall(rows):
    if not rows:
        return "UNCHANGED"
    return max((r[0] for r in rows), key=ORDER.index)


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("base")
    ap.add_argument("head")
    ap.add_argument("--json", action="store_true")
    a = ap.parse_args(argv)
    rows = diff(json.load(open(a.base, encoding="utf-8")), json.load(open(a.head, encoding="utf-8")))
    if a.json:
        print(json.dumps({"overall": overall(rows),
                          "changes": [dict(zip(("class", "type", "detail"), r)) for r in rows]},
                         ensure_ascii=False, indent=1))
        return 0
    for row in sorted(rows, key=lambda r: -ORDER.index(r[0])):
        print("\t".join(row))
    print(f"종합 {overall(rows)}", file=sys.stderr)
    return 0


if __name__ == "__main__":
    sys.exit(main())
