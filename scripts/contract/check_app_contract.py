#!/usr/bin/env python3
"""서버 알림 계약(docs/contracts/fcm-contract.json)을 두 앱 코드와 비교한다(LLD-0198 5.4).

  python3 scripts/contract/check_app_contract.py --widyu <위듀 앱 경로> --care <위듀케어 앱 경로> [--json]

비교 단위는 받는 앱 x 알림 종류다. 그 앱이 받지 않는 알림과 알림센터 전용 알림은 비교하지 않는다.
결과는 OK, VIOLATION, UNKNOWN(분석 불가), SKIPPED(앱 저장소를 읽지 못함)로 나눈다. 앱 비교는 막지 않는
검사라 종료 코드는 항상 0이다. 타입 인식 수준까지만 보며, 핸들러가 실제로 화면을 여는지는 보장하지 않는다.
"""
import argparse
import json
import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
CONTRACT = os.path.join(ROOT, "docs", "contracts", "fcm-contract.json")
ENVELOPE_PLACEHOLDER = re.compile(r"\{\w+}")

# 앱마다 딥링크를 라우트로 바꾸는 규칙. 위듀케어는 /post?postId= 를 /post/<id>로 연다(push_manager.dart tapLocation).
APPS = {
    "SENIOR": {"name": "widyu", "transforms": []},
    "GUARDIAN": {"name": "care", "transforms": [(re.compile(r"^/post\?postId=([^&]+).*$"), r"/post/\1")]},
}


def read_app(path):
    """앱의 NotificationType 값, 라우트, 채널 문자열을 읽는다. 못 읽으면 None."""
    lib = os.path.join(path or "", "lib")
    if not path or not os.path.isdir(lib):
        return None
    enum_values, routes, sources = set(), set(), []
    for base in ("lib", "android", "ios"):
        for dirpath, _, files in os.walk(os.path.join(path, base)):
            for f in files:
                if f.endswith((".dart", ".kt", ".java", ".swift", ".xml", ".plist")):
                    try:
                        sources.append((f, open(os.path.join(dirpath, f), encoding="utf-8").read()))
                    except (OSError, UnicodeDecodeError):
                        continue
    found_enum = found_route = False
    for name, text in sources:
        if "enum NotificationType" in text:
            found_enum = True
            enum_values |= set(re.findall(r"\('([A-Z][A-Z0-9_]+)'\)", text))
        if "enum AppRoute" in text:
            found_route = True
            parent = ""
            # ponytail: 앞에 '/'가 없는 라우트는 바로 앞 절대 라우트의 자식으로 본다(위듀케어 goal > medicine).
            # 라우터 설정을 읽지는 않는다. 자식 선언 순서가 바뀌면 UNKNOWN이 아니라 오판할 수 있다.
            for route in re.findall(r"\w+\('([^'$]+)'", text):
                if route.startswith("/"):
                    parent = route.rstrip("/")
                    routes.add(route)
                else:
                    routes.add(parent + "/" + route)
    if not (found_enum and found_route):
        return None
    return {"enum": enum_values, "routes": routes, "text": "\n".join(t for _, t in sources)}


def route_ok(link, routes, transforms):
    for pattern, repl in transforms:
        link = pattern.sub(repl, link)
    path = ENVELOPE_PLACEHOLDER.sub("1", link.split("?")[0]).rstrip("/") or "/"
    for route in routes:
        regex = "^" + re.sub(r":\w+", r"[^/]+", route.rstrip("/") or "/") + "$"
        if re.match(regex, path):
            return True
    return False


def check(contract, apps):
    """앱별 결과 행 목록. 행: (status, app, type, check, detail)."""
    rows = []
    for recipient, spec in APPS.items():
        app = apps.get(recipient)
        name = spec["name"]
        received = {t: c for t, c in contract["types"].items()
                    if recipient in c["recipients"] and c["delivery"] != "CENTER_ONLY"}
        if app is None:
            rows.append(("SKIPPED", name, "*", "app", "앱 저장소를 읽지 못함(lib, NotificationType, AppRoute)"))
            continue
        # 알림센터 전용이나 다른 앱 대상 타입을 앱 enum에 둔 것은 푸시 계약 위반이 아니다(AC11). 서버에 없는 이름만 본다.
        for value in sorted(app["enum"] - set(contract["types"])):
            rows.append(("VIOLATION", name, value, "enum", "앱 enum에 있지만 서버에 없는 알림 타입"))
        for type_name, c in sorted(received.items()):
            if c["appMustHandle"]:
                status = "OK" if type_name in app["enum"] else "VIOLATION"
                rows.append((status, name, type_name, "must-handle", "앱이 반드시 알아야 하는 타입(위급 화면, 동기화)"))
            for link in c["deepLinks"].get(recipient, []):
                status = "OK" if route_ok(link, app["routes"], spec["transforms"]) else "VIOLATION"
                rows.append((status, name, type_name, "deeplink", link))
            if c["channel"]:
                status = "OK" if c["channel"] in app["text"] else "VIOLATION"
                rows.append((status, name, type_name, "channel", c["channel"]))
            if c["keys"]:
                # 알림 종류별 분기에서 읽는 키를 추적하지 않는다. 다른 알림의 키로 판단하지 않고 분석 불가로 둔다.
                rows.append(("UNKNOWN", name, type_name, "keys", "알림 종류별 키 읽기 추적 미구현"))
    return rows


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--contract", default=CONTRACT)
    ap.add_argument("--widyu")
    ap.add_argument("--care")
    ap.add_argument("--json", action="store_true")
    ap.add_argument("--all", action="store_true", help="OK 행도 출력")
    a = ap.parse_args(argv)
    contract = json.load(open(a.contract, encoding="utf-8"))
    rows = check(contract, {"SENIOR": read_app(a.widyu), "GUARDIAN": read_app(a.care)})
    if a.json:
        print(json.dumps([dict(zip(("status", "app", "type", "check", "detail"), r)) for r in rows],
                         ensure_ascii=False, indent=1))
        return 0
    for row in rows:
        if a.all or row[0] != "OK":
            print("\t".join(row))
    counts = {s: sum(1 for r in rows if r[0] == s) for s in ("OK", "VIOLATION", "UNKNOWN", "SKIPPED")}
    print("요약 " + " ".join(f"{k}={v}" for k, v in counts.items()), file=sys.stderr)
    return 0


if __name__ == "__main__":
    sys.exit(main())
