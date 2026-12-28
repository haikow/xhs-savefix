#!/usr/bin/env python3
"""一键装修「红🍠种地」电报话题群并绑定 GitHub Actions 自动发版（深度复刻 痒了么🐔中地 侧边栏话题架构）。"""

from __future__ import annotations

import argparse
import json
import os
import pathlib
import subprocess
import sys
import urllib.parse
import urllib.request

DEFAULT_TITLE = "红🍠种地"
DEFAULT_DESC = (
    "小红书 LSPosed 增强模块 XHS SaveFix 官方交流群\n"
    "· 解除禁存 + 去水印 + CDN原图直下 + 长按批量/实况无水印保存\n"
    "· 开源: https://github.com/haikow/xhs-savefix"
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


def tg_send_photo(token: str, chat_id: str, thread_id: str, photo_path: pathlib.Path, caption: str, proxy: str = "") -> dict:
    cmd = ["curl", "-sS", "--connect-timeout", "20", "-X", "POST", f"https://api.telegram.org/bot{token}/sendPhoto"]
    if proxy:
        cmd.extend(["-x", proxy])
    cmd.extend(["-F", f"chat_id={chat_id}"])
    if thread_id:
        cmd.extend(["-F", f"message_thread_id={thread_id}"])
    cmd.extend(["-F", "parse_mode=HTML", "-F", f"caption={caption}", "-F", f"photo=@{photo_path}"])
    res = subprocess.run(cmd, capture_output=True, text=True, check=True)
    raw = json.loads(res.stdout)
    if not raw.get("ok"):
        raise RuntimeError(f"sendPhoto failed: {raw}")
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
    raise RuntimeError("未能从 Bot 消息中自动识别超级群 chat_id，请传 --chat-id @群用户名 或 -100xxxx")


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
    ap.add_argument("--token", default="", help="Telegram Bot Token")
    ap.add_argument("--chat-id", default="", help="目标群 @username 或 -100xxxxxxxxxx")
    ap.add_argument("--title", default=DEFAULT_TITLE, help="群名称")
    ap.add_argument("--proxy", default=os.environ.get("TG_PROXY", ""), help="可选代理")
    ap.add_argument("--repo", default="haikow/xhs-savefix", help="同步 Secrets 的 GitHub 仓库")
    ap.add_argument("--no-gh-secrets", action="store_true")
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
        raise RuntimeError("未找到 Bot Token")

    me = tg_call(token, "getMe", {}, args.proxy)
    print(f"Bot 验证成功: @{me.get('username')} (id={me.get('id')})")

    target = args.chat_id.strip() or discover_supergroup_chat_id(token, args.proxy)
    chat_info = tg_call(token, "getChat", {"chat_id": target}, args.proxy)
    chat_id = str(chat_info["id"])
    is_forum = bool(chat_info.get("is_forum"))
    pub_username = chat_info.get("username") or ""
    print(f"目标群信息: id={chat_id}, title={chat_info.get('title')!r}, is_forum={is_forum}, username=@{pub_username}")

    # 1. 更新群名为「红🍠种地」及群简介
    tg_call(token, "setChatTitle", {"chat_id": chat_id, "title": args.title}, args.proxy)
    print(f"✓ 群名称已设置为: {args.title}")

    try:
        tg_call(token, "setChatDescription", {"chat_id": chat_id, "description": DEFAULT_DESC}, args.proxy)
        print("✓ 群简介已设置")
    except Exception as e:
        print(f"WARN: 设置群简介跳过 ({e})")

    # 2. 参考「痒了么🐔中地」创建经典话题分区
    release_thread_id = ""
    bug_thread_id = ""
    reward_thread_id = ""
    if is_forum:
        # 把默认 General 主话题改为 🗣️（日常吹水主话题，与痒了么一致）
        try:
            tg_call(token, "editGeneralForumTopic", {"chat_id": chat_id, "name": "🗣️"}, args.proxy)
            print("✓ 主话题已命名为「🗣️」（日常交流）")
        except Exception as e:
            print(f"WARN: 重命名主话题跳过 ({e})")

        # 话题 1：🐛 Bug反馈（开放群友提 Bug / 求新版混淆适配）
        t_bug = tg_call(
            token,
            "createForumTopic",
            {"chat_id": chat_id, "name": "Bug反馈", "icon_color": 16478047},
            args.proxy,
        )
        bug_thread_id = str(t_bug["message_thread_id"])
        print(f"✓ 已创建话题「Bug反馈」: thread_id={bug_thread_id}")

        # 话题 2：📢 更新看这（发完包后自动 closeForumTopic 锁只读防刷屏，与痒了么同款！）
        t_rel = tg_call(
            token,
            "createForumTopic",
            {"chat_id": chat_id, "name": "更新看这", "icon_color": 16766590},
            args.proxy,
        )
        release_thread_id = str(t_rel["message_thread_id"])
        print(f"✓ 已创建话题「更新看这」: thread_id={release_thread_id}")

        # 话题 3：💸 赏（发微信赞赏码后自动 closeForumTopic 锁只读，与痒了么同款！）
        t_rew = tg_call(
            token,
            "createForumTopic",
            {"chat_id": chat_id, "name": "赏", "icon_color": 13338331},
            args.proxy,
        )
        reward_thread_id = str(t_rew["message_thread_id"])
        print(f"✓ 已创建话题「赏」: thread_id={reward_thread_id}")

    # 3. 在「Bug反馈」话题发送食用指南与反馈规范并置顶
    guide_html = (
        f"🍠 <b>欢迎来到 {args.title}（XHS SaveFix 官方群）</b>\n\n"
        "<b>1. 模块食用三步走</b>\n"
        "① 去左侧「<b>更新看这</b>」话题下载最新 APK 安装（同签名可直接覆盖）\n"
        "② 在 LSPosed 中启用 <b>XHS SaveFix</b>，作用域勾选小红书 <code>com.xingin.xhs</code>\n"
        "③ <b>强制停止小红书后重新打开</b>生效（小红书「设置」页右下角点 <code>SaveFix ⚙</code> 可切换原图直下/原生压缩三模式）\n\n"
        "<b>2. 反馈问题必带信息</b>\n"
        "· 小红书版本号（如 9.56.0）+ 机型/系统版本 + LSPosed 模块日志截图（搜 <code>xhs-savefix</code>）\n\n"
        "<b>3. 开源仓库</b>\n"
        "· GitHub：https://github.com/haikow/xhs-savefix （欢迎 Star &amp; PR）"
    )
    guide_params = {"chat_id": chat_id, "parse_mode": "HTML", "disable_web_page_preview": "true", "text": guide_html}
    if bug_thread_id:
        guide_params["message_thread_id"] = bug_thread_id
    g_msg = tg_call(token, "sendMessage", guide_params, args.proxy)
    try:
        tg_call(
            token,
            "pinChatMessage",
            {"chat_id": chat_id, "message_id": g_msg["message_id"], "disable_notification": "true"},
            args.proxy,
        )
    except Exception:
        pass
    print("✓ 食用指南与反馈规范已发送并置顶")

    # 4. 在「赏」话题发送赞赏码并关闭话题防刷屏（复刻痒了么「赏」话题）
    reward_img = proj / "images/reward.png"
    if reward_thread_id and reward_img.is_file():
        reward_cap = (
            "如果这个小工具帮到了你，欢迎自愿请作者喝杯咖啡 ☕，非常感谢！\n"
            "（赞赏纯属自愿认可过往开源付出，不附带任何定制承诺）"
        )
        tg_send_photo(token, chat_id, reward_thread_id, reward_img, reward_cap, args.proxy)
        try:
            tg_call(token, "closeForumTopic", {"chat_id": chat_id, "message_thread_id": reward_thread_id}, args.proxy)
        except Exception:
            pass
        print("✓ 「赏」话题赞赏码已上传并设为只读锁定")

    # 5. 保存本机配置（600 权限）与 GitHub Actions Secrets
    for path, val in (
        (pathlib.Path.home() / ".xhssavefix_tg_token", token),
        (pathlib.Path.home() / ".xhssavefix_tg_chat", chat_id),
        (pathlib.Path.home() / ".xhssavefix_tg_thread", release_thread_id),
    ):
        path.write_text(val + "\n", encoding="utf-8")
        os.chmod(path, 0o600)
    print("✓ 本机 ~/.xhssavefix_tg_* 配置已写入 (600)")

    if not args.no_gh_secrets:
        set_gh_secret(args.repo, "TG_BOT_TOKEN", token)
        set_gh_secret(args.repo, "TG_CHAT_ID", chat_id)
        if release_thread_id:
            set_gh_secret(args.repo, "TG_THREAD_ID", release_thread_id)

    # 6. 推送最新正式版 APK 到「更新看这」话题、置顶并关闭话题防刷屏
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
        print(f"✓ 最新版 v{vn} APK 与发布公告已推送至「更新看这」置顶并锁定只读！")

    if pub_username:
        print(f"\n🎉 「{args.title}」建群与装修全部完成！公开群链接: https://t.me/{pub_username}")
    else:
        print(f"\n🎉 「{args.title}」建群与装修全部完成！chat_id={chat_id}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
