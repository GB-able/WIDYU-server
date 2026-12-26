#!/usr/bin/env python3
"""Bitwarden 프로젝트의 값을 받아 docker compose --env-file 형식의 파일을 만든다(LLD-0227).

사용법: fetch-prod-env.py <bws 실행 파일> <새로 만들 파일>
환경변수: BWS_ACCESS_TOKEN(기계 계정 토큰), BWS_PROJECT_ID(운영 프로젝트 UUID)

값은 명령 인자와 오류 문구에 넣지 않는다. 실패하면 파일을 만들지 않고 1로 끝난다.
"""
import json
import os
import re
import subprocess
import sys
import tempfile
import uuid


def quote(value):
    """Compose가 원래 값 그대로 읽는 큰따옴표 표기. 작은따옴표는 역슬래시로 끝나는 값을 읽지 못한다."""
    for raw, escaped in (("\\", "\\\\"), ('"', '\\"'), ("$", "\\$"), ("\n", "\\n"), ("\r", "\\r")):
        value = value.replace(raw, escaped)
    return f'"{value}"'


def render(secrets):
    # bws는 토큰에 조직이 없거나 프로젝트가 비어 있어도 0으로 끝난다.
    if not isinstance(secrets, list) or not secrets:
        raise ValueError("Bitwarden 프로젝트에서 받은 값이 없습니다. 프로젝트 ID와 기계 계정 권한을 확인하세요.")
    values = {}
    for secret in secrets:
        if not isinstance(secret, dict):
            raise ValueError("Bitwarden 응답 형식이 예상과 다릅니다.")
        # 이름 칸에 값을 잘못 넣었을 수 있어 이름 대신 ID를 알린다.
        secret_id = json.dumps(secret.get("id"))
        key, value = secret.get("key"), secret.get("value")
        if not isinstance(key, str) or not re.fullmatch(r"[A-Za-z_][A-Za-z0-9_]*", key):
            raise ValueError(f"환경변수 이름으로 쓸 수 없는 항목입니다. ID: {secret_id}")
        if not isinstance(value, str) or "\0" in value:
            raise ValueError(f"환경 파일에 쓸 수 없는 값입니다. ID: {secret_id}")
        if key in values:
            raise ValueError(f"이름이 겹치는 항목이 있습니다. ID: {secret_id}")
        values[key] = value
    return values


def mask(values):
    """GitHub 로그에서 값을 가린다. 여러 줄 값은 줄마다 등록한다."""
    for value in values:
        for line in value.splitlines():
            # 3글자 이하("6", "80")를 가리면 로그 전체의 같은 숫자가 지워진다.
            if len(line.strip()) > 3:
                print("::add-mask::" + line.replace("%", "%25"), flush=True)


def fetch(bws):
    project_id = str(uuid.UUID(os.environ.get("BWS_PROJECT_ID", "")))
    # bws가 로그인 상태를 홈 디렉터리에 저장하므로 끝나면 지워지는 홈을 준다.
    with tempfile.TemporaryDirectory() as home:
        result = subprocess.run([bws, "secret", "list", project_id, "--output", "json", "--color", "no"],
                                env=os.environ | {"HOME": home}, stdout=subprocess.PIPE, text=True, timeout=120)
    if result.returncode:
        raise ValueError(f"Bitwarden에서 값을 받지 못했습니다(bws 종료 코드 {result.returncode}).")
    try:
        return json.loads(result.stdout)
    except json.JSONDecodeError:
        raise ValueError("Bitwarden 응답을 JSON으로 읽지 못했습니다.") from None


def main(bws, target):
    if not os.environ.get("BWS_ACCESS_TOKEN"):
        raise ValueError("BWS_ACCESS_TOKEN이 비어 있습니다.")
    values = render(fetch(bws))
    if os.environ.get("GITHUB_ACTIONS") == "true":
        mask(values.values())
    content = "".join(f"{key}={quote(value)}\n" for key, value in sorted(values.items()))
    with os.fdopen(os.open(target, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "wb") as file:
        file.write(content.encode())
    print(f"운영 환경 값 {len(values)}개를 받았습니다.")


if __name__ == "__main__":
    if len(sys.argv) != 3:
        sys.exit("사용법: fetch-prod-env.py <bws 실행 파일> <새로 만들 파일>")
    try:
        main(*sys.argv[1:])
    except subprocess.TimeoutExpired:
        sys.exit("Bitwarden 응답이 120초 안에 끝나지 않았습니다.")
    except (ValueError, OSError) as error:
        sys.exit(str(error))
