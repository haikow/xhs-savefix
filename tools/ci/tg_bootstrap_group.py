#!/usr/bin/env python3
"""一键初始化「红了么🍠中地 · XHS SaveFix」电报话题群并绑定 GitHub Actions 自动发版（参考 痒了么🐔中地 / t.me/fucklark）。

前置只需在手机 Telegram 花 15 秒做一步（Telegram 官方限制 Bot 不能凭空建群）：
  1. 新建群组 -> 群设置中开启「话题 (Topics)」->（可选）群类型设为公开并填链接如 t.me/xhssavefix
  2. 将你的 Bot 拉进群并设为管理员（勾选：管理群组信息、管理话题 Manage Topics、置顶消息 Pin Messages）
  3. 在群里随便发一句 `init`（方便 Bot 自动识别群 chat_id）

然后运行本脚本：
  python3 tools/ci/tg_bootstrap_group.py --token "<BOT_TOKEN>" [--chat-id -100xxx] [--proxy socks5h://127.0.0.1:7897]

脚本将全自动完成：
  - 自动探测新群 chat_id（若未传 --chat-id）
  - 自动设置群名称：「红了么🍠中地 · XHS SaveFix」与群简介（含开源地址与功能说明）
  - 自动创建 3 个标准话题分区：「📢 版本发布」、「🐛 Bug 反馈与适配」、「💡 功能许愿」
  - 自动发送群规与食用指南并置顶
  - 自动将当前最新版 APK + 更新公告推送到「📢 版本发布」话题并置顶
  - 自动把 TG_BOT_TOKEN / TG_CHAT_ID / TG_THREAD_ID 写入本机配置（chmod 600）与 GitHub Actions Secrets
"""

from __future__ import annotations

import argparse
import json
import os
import pathlib
import subprocess
import sys
import urllib.parse
import urllib.request

DEFAULT_TITLE = "红了么🍠中地 · XHS SaveFix"
DEFAULT_DESC = (
    "小红书 LSPosed 增强模块 XHS SaveFix 官方交流与发布群\n"
    "· 解除禁存 + 去水印 + CDN原图直下 + 长按批量/实况无水印保存\n"
    "· GitHub: https://github.com/haikow/xhs-savefix"
)


def tg_call(token: str, method: str, params: dict, proxy: str = "") -> dict:
    url = f"https://api.telegram.org/bot{token}/{method}"
    data = urllib.parse.urlencode(params).encode("utf-8")
    handlers = []
    if proxy:
        handlers.append(urllib.request.ProxyHandler({"http": proxy, "https": proxy}))
    opener = urllib.request.build_opener(*handlers)
    req = urllib.request.Request(url, data=data, method="POST")
    with opener.open(req, timeout=25) as resp:
        raw = json.loads(resp.read().decode("utf-8"))
    if not raw.get("ok"):
        raise RuntimeError(f"Telegram API {method} failed: {raw}")
    return raw["result"]


def discover_supergroup_chat_id(token: str, proxy: str) -> str:
    ups = tg_call(token, "getUpdates", {"limit": 50}, proxy)
    for u in reversed(ups):
        for key in ("message", "my_chat_member", "channel_post"):
            obj = u.get(key) or {}
            chat = obj.get("chat") or {}
            cid = str(chat.get("id") or "")
            ctype = chat.get("type") or ""
            if ctype == "supergroup" and cid.startswith("-100"):
                print(f"自动识别到超级群: {chat.get('title')} (chat_id={cid})")
                return cid
    raise RuntimeError(
        "未能从 Bot 最近消息中识别到超级群 chat_id；请确认已开启群「话题(Topics)」、把 Bot 设为管理员并在群内发一条消息，或显式传 --chat-id -100xxxx"
    )


def set_gh_secret(repo: str, name: str, value: str) -> None:
    res = subprocess.run(
        ["gh", "secret", "set", name, "--repo", repo],
        input=value,
        text=True,
        capture_output=True,
        check=False,
    )
    if res.returncode == 0:
        print(f"✓ GitHub Secret 已同步: {name}")
    else:
        sys.stderr.write(f"WARN: 设置 GitHub Secret {name} 失败: {res.stderr.strip()}\n")


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--token", default="", help="Telegram Bot Token（默认读取 ~/.xhssavefix_tg_token 或 ~/.fucklark_tg_token）")
    ap.add_argument("--chat-id", default="", help="目标超级群 chat_id（如 -100xxxxxxxxxx；留空自动识别）")
    ap.add_argument("--title", default=DEFAULT_TITLE, help="群名称")
    ap.add_argument("--proxy", default=os.environ.get("TG_PROXY", ""), help="可选代理，如 socks5h://127.0.0.1:7897")
    ap.add_argument("--repo", default="haikow/xhs-savefix", help="同步配置 Secrets 的 GitHub 仓库")
    ap.add_argument("--no-gh-secrets", action="store_true", help="不同步写入 GitHub Actions Secrets")
    args = ap.parse_args()

    proj = pathlib.Path(__file__).resolve().parents[2]
    token = args.token.strip()
    if not token:
        for p in (pathlib.Path.home() / ".xhssavefix_tg_token", pathlib.Path.home() / ".fucklark_tg_token"):
            if p.is_file():
                token = p.read_text(encoding="utf-8").strip()
                if token:
                    break
    if not token:
        raise RuntimeError("请通过 --token <BOT_TOKEN> 提供机器人 Token，或先写入 ~/.xhssavefix_tg_token")

    me = tg_call(token, "getMe", {}, args.proxy)
    print(f"Bot 验证成功: @{me.get('username')} (id={me.get('id')})")

    chat_id = args.chat_id.strip() or discover_supergroup_chat_id(token, args.proxy)
    chat_info = tg_call(token, "getChat", {"chat_id": chat_id}, args.proxy)
    is_forum = bool(chat_info.get("is_forum"))
    print(f"目标群当前信息: title={chat_info.get('title')!r}, is_forum={is_forum}, username={chat_info.get('username')!r}")

    # 1. 设置群标题与简介
    try:
        tg_call(token, "setChatTitle", {"chat_id": chat_id, "title": args.title}, args.proxy)
        print(f"✓ 群名称已更新为: {args.title}")
    except Exception as e:
        print(f"WARN: 更新群名称跳过 ({e})")

    try:
        tg_call(token, "setChatDescription", {"chat_id": chat_id, "description": DEFAULT_DESC}, args.proxy)
        print("✓ 群简介已更新")
    except Exception as e:
        print(f"WARN: 更新群简介跳过 ({e})")

    # 2. 创建标准话题分区（若群已开启 Topics）
    release_thread_id = ""
    bug_thread_id = ""
    if is_forum:
        t_rel = tg_call(token, "createForumTopic", {"chat_id": chat_id, "name": "📢 版本发布"}, args.proxy)
        release_thread_id = str(t_rel["message_thread_id"])
        print(f"✓ 已创建话题「📢 版本发布」: thread_id={release_thread_id}")

        t_bug = tg_call(token, "createForumTopic", {"chat_id": chat_id, "name": "🐛 Bug 反馈与适配"}, args.proxy)
        bug_thread_id = str(t_bug["message_thread_id"])
        print(f"✓ 已创建话题「🐛 Bug 反馈与适配」: thread_id={bug_thread_id}")

        t_wish = tg_call(token, "createForumTopic", {"chat_id": chat_id, "name": "💡 功能许愿"}, args.proxy)
        print(f"✓ 已创建话题「💡 功能许愿」: thread_id={t_wish['message_thread_id']}")
    else:
        print("Notice: 当前群尚未开启「话题 (Topics)」开关，将以普通超级群模式发送置顶公告（建议在群设置开启话题后重跑）")

    # 3. 发送群规与快速上手指南并置顶
    rules_html = (
        f"🍠 <b>欢迎来到 {args.title}</b>\n\n"
        "<b>1. 模块食用三步走</b>\n"
        "① 在「📢 版本发布」话题下载最新 APK 安装（同签名可直接覆盖）\n"
        "② 打开 LSPosed 启用 <b>XHS SaveFix</b>，作用域勾选小红书 <code>com.xingin.xhs</code>\n"
        "③ <b>强制停止小红书后重新打开</b>即可生效（设置页右下角点 <code>SaveFix ⚙</code> 可切换原图/压缩模式与检查更新）\n\n"
        "<b>2. 反馈 Bug 必带三要素</b>\n"
        "· 小红书版本号（如 9.56.0）+ 手机系统/机型 + LSPosed 模块日志截图（筛选 <code>xhs-savefix</code>）\n\n"
        "<b>3. 开源与安全声明</b>\n"
        "· 仓库地址：https://github.com/haikow/xhs-savefix\n"
        "· 本模块纯本地解除 UI/保存限制，仅供个人学习交流，严禁用于侵权或商业用途。"
    )
    rules_params = {"chat_id": chat_id, "parse_mode": "HTML", "disable_web_page_preview": "true", "text": rules_html}
    if bug_thread_id:
        rules_params["message_thread_id"] = bug_thread_id
    rules_msg = tg_call(token, "sendMessage", rules_params, args.proxy)
    try:
        tg_call(
            token,
            "pinChatMessage",
            {"chat_id": chat_id, "message_id": rules_msg["message_id"], "disable_notification": "true"},
            args.proxy,
        )
    except Exception:
        pass
    print("✓ 群规与食用指南已发送并置顶")

    # 4. 保存本机配置（600 权限）
    for path, val in (
        (pathlib.Path.home() / ".xhssavefix_tg_token", token),
        (pathlib.Path.home() / ".xhssavefix_tg_chat", chat_id),
        (pathlib.Path.home() / ".xhssavefix_tg_thread", release_thread_id),
    ):
        path.write_text(val + "\n", encoding="utf-8")
        os.chmod(path, 0o600)
    print("✓ 本机 ~/.xhssavefix_tg_* 配置已写入 (600)")

    # 5. 同步 GitHub Actions Secrets
    if not args.no_gh_secrets:
        set_gh_secret(args.repo, "TG_BOT_TOKEN", token)
        set_gh_secret(args.repo, "TG_CHAT_ID", chat_id)
        if release_thread_id:
            set_gh_secret(args.repo, "TG_THREAD_ID", release_thread_id)

    # 6. 自动推送当前最新版 APK 到「📢 版本发布」话题并置顶
    ver = json.loads((proj / "version.json").read_text(encoding="utf-8"))
    vn = ver["versionName"]
    vc = ver["versionCode"]
    tag = f"{vc}-{vn}"
    apk_path = proj / f"dist/xhs-savefix-{vn}.apk"
    if apk_path.is_file():
        notes_html = subprocess.run(
            ["bash", str(proj / "tools/ci/gen_tg_notes.sh"), tag],
            capture_output=True,
            text=True,
            check=True,
        ).stdout
        tmp_html = pathlib.Path("/tmp/xhs_tg_boot_notes.html")
        tmp_html.write_text(notes_html, encoding="utf-8")
        env = os.environ.copy()
        env["TG_BOT_TOKEN"] = token
        env["TG_CHAT_ID"] = chat_id
        env["TG_THREAD_ID"] = release_thread_id
        if args.proxy:
            env["TG_PROXY"] = args.proxy
        subprocess.run(
            ["bash", str(proj / "tools/ci/tg_publish.sh"), str(apk_path), str(tmp_html)],
            env=env,
            check=True,
        )
        tmp_html.unlink(missing_ok=True)
        print(f"✓ 最新版 v{vn} APK 与发布公告已推送至群内并置顶！")

    pub_username = chat_info.get("username")
    if pub_username:
        print(f"\n🎉 电报群初始化全部完成！公开群链接: https://t.me/{pub_username}")
    else:
        print("\n🎉 电报群初始化全部完成！（可在群设置 -> 群组类型 设为公开并绑定 t.me/xhssavefix 链接）")
    return 0


if __name__ == "__main__":
    sys.exit(main())
