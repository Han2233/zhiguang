#!/usr/bin/env python3
"""Issue a login code for one locally seeded demo account, from its backup directory."""

import argparse
import json
import os
import re
import sys
import time
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.request import HTTPRedirectHandler, ProxyHandler, Request, build_opener


# These 18 names and numbers are assigned in this order by seed.py.
KEYS = (
    "lin",
    "zhou",
    "qiu",
    "mo",
    "he",
    "yu",
    "lu",
    "shan",
    "tang",
    "wen",
    "bei",
    "chen",
    "dao",
    "nan",
    "ji",
    "mei",
    "peng",
    "xin",
)
PHONES = {key: f"1000026{number:04d}" for number, key in enumerate(KEYS, start=1)}
BACKEND_LOG = (
    Path.home() / "Documents/warroom/var/stage8-zhiguang-hybrid/backend.stdout.log"
)
SEND_URL = "http://127.0.0.1:8080/api/v1/auth/send-code"
LOGIN_URL = "http://127.0.0.1:5173/login"


class DemoError(Exception):
    pass


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def demo_phone(key):
    try:
        records = json.loads(Path("accounts.json").read_bytes())
    except (OSError, ValueError):
        raise DemoError("请从含 accounts.json 的社区样本备份目录运行。") from None
    record = records.get(key) if isinstance(records, dict) else None
    if (
        not isinstance(record, dict)
        or record.get("phone") != PHONES[key]
        or record.get("email") != f"{key}@community.example.test"
    ):
        raise DemoError("此账号与本批虚构样本名册不符，请检查备份。")
    return record["phone"]


def request_code(phone):
    payload = {"scene": "LOGIN", "identifierType": "PHONE", "identifier": phone}
    req = Request(
        SEND_URL,
        data=json.dumps(payload).encode(),
        headers={"Content-Type": "application/json"},
        method="POST",
    )
    opener = build_opener(ProxyHandler({}), NoRedirect())
    try:
        with opener.open(req, timeout=15) as response:
            sent = json.loads(response.read(8192))
    except HTTPError as exc:
        with exc:
            try:
                body = json.loads(exc.read(8192))
            except ValueError:
                body = {}
        reason = body.get("code") if isinstance(body, dict) else None
        messages = {
            "VERIFICATION_RATE_LIMIT": "刚刚已发送，请稍等一分钟再试。",
            "VERIFICATION_DAILY_LIMIT": "这个体验账号今天的发送次数已用完，可选另一个账号。",
            "IDENTIFIER_NOT_FOUND": "这个体验账号尚未导入本地服务。",
        }
        raise DemoError(
            messages.get(reason, f"本机服务未接受请求（HTTP {exc.code}）。")
        ) from None
    except (OSError, URLError, ValueError):
        raise DemoError("未取得发码确认，请检查本机知光服务后再试。") from None
    if (
        not isinstance(sent, dict)
        or sent.get("identifier") != phone
        or sent.get("scene") != "LOGIN"
    ):
        raise DemoError("本机返回的账号或场景不匹配。")


def issue(key):
    phone = demo_phone(key)
    pattern = re.compile(
        rb"\bLoggingCodeSender\s*:\s*Send verification code scene=LOGIN identifier="
        + phone.encode("ascii")
        + rb" code=([0-9]{6}) expireMinutes=([0-9]+)\s*$"
    )
    try:
        log = BACKEND_LOG.open("rb")
    except OSError:
        raise DemoError("无法读取本机知光开发实例的验证码日志。") from None
    with log:
        log.seek(0, os.SEEK_END)
        request_code(phone)
        deadline = time.monotonic() + 5
        while time.monotonic() < deadline:
            line = log.readline(32768)
            if not line:
                time.sleep(0.1)
                continue
            match = pattern.search(line)
            if match:
                return phone, match[1].decode("ascii"), int(match[2])
    raise DemoError(
        "本机已接受请求，但未找到本次登录的新码。请确认运行实例使用开发日志发码。"
    )


def main():
    parser = argparse.ArgumentParser(
        description="在当前备份目录为测试社区账号领取本机登录验证码。"
    )
    parser.add_argument(
        "key",
        nargs="?",
        choices=KEYS,
        default="lin",
        help="默认 lin；另有新手 xin、读者 bei",
    )
    args = parser.parse_args()
    try:
        phone, code, minutes = issue(args.key)
    except DemoError as exc:
        print(exc, file=sys.stderr)
        return 1
    print(
        f"知光体验账号 {args.key}\n手机号：{phone}\n本次登录验证码：{code}（{minutes} 分钟有效）"
    )
    print(f"打开 {LOGIN_URL}，填入上面的手机号和验证码，直接点击「登录」。")
    return 0


if __name__ == "__main__":
    sys.exit(main())
