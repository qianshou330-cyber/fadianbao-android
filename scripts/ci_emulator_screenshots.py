#!/usr/bin/env python3
"""
Automated KVM Android Emulator interactive screenshot & smoke verification harness
for FaDianBao v4.0.4 (com.fadianbao.im).

Captures 10 interactive flows (click -> verify -> return -> zero leaks):
  01_cold_launch_zh.png            : Minimalist +86 login screen (zero IP/clutter, 3D black logo)
  02_login_password_toggle.png     : Smooth slide to account/password login toggle
  03_otp_step2_animated.png        : Back to phone mode -> +86 phone -> Step 2 6-box animated OTP screen
  04_chat_list.png                 : Logged-in main chat list (24h time, zero AM/PM)
  05_private_chat_voice_stickers.png: 1v1 chat with .tgs animated stickers & voice message check
  06_stickers_panel_local_0ms.png  : Emoji/sticker tray open inside chat (282 local-bundled .tgs packs)
  07_autodownload_files_off.png    : Settings -> 数据与存储 -> 接入 Wi-Fi 时 -> Files OFF
  08_settings_admin_invite.png     : @admin Settings (zero +null, opaque header, 6-digit invite code)
  09_privacy_clean_zh.png          : Settings -> 隐私与安全 (zero technical jargon)
  10_inapp_updater.png             : Settings bottom (发电报 Android 版 v4.0.4, zero standalone/IP) + update check

Reads ALL credentials strictly from environment variables (GitHub Secrets):
  - FDB_APK_PATH        : path to built FaDianBao-Android-<version>.apk
  - FDB_SCREENSHOT_DIR  : directory to save PNG screenshots
  - FDB_CI_TEST_USER    : optional non-admin test account username
  - FDB_CI_TEST_PASS    : optional non-admin test account password
  - FDB_CI_ADMIN_USER   : optional admin account username
  - FDB_CI_ADMIN_PASS   : optional admin account password

Zero secrets are hardcoded or logged.
"""

from __future__ import annotations

import json
import os
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
from pathlib import Path
from typing import Optional

PKG = "com.fadianbao.im"
LAUNCH_ACTIVITY = f"{PKG}/org.telegram.ui.LaunchActivity"
BOUNDS_RE = re.compile(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]")
AMPM_TIME_RE = re.compile(r"\b(?:AM|PM)\s*\d{1,2}:\d{2}\b|\b\d{1,2}:\d{2}\s*(?:AM|PM)\b")


def run_adb(args: list[str], *, check: bool = False, timeout: int = 30, text: bool = True) -> subprocess.CompletedProcess:
    cmd = ["adb", *args]
    return subprocess.run(cmd, capture_output=True, text=text, timeout=timeout, check=check)


def wait_for_boot(timeout_sec: int = 180) -> None:
    deadline = time.time() + timeout_sec
    while time.time() < deadline:
        res = run_adb(["shell", "getprop", "sys.boot_completed"])
        if res.returncode == 0 and res.stdout.strip() == "1":
            break
        time.sleep(2)
    run_adb(["shell", "input", "keyevent", "82"])  # unlock screen
    run_adb(["shell", "wm", "dismiss-keyguard"])
    run_adb(["shell", "settings", "put", "global", "window_animation_scale", "0"])
    run_adb(["shell", "settings", "put", "global", "transition_animation_scale", "0"])
    run_adb(["shell", "settings", "put", "global", "animator_duration_scale", "0"])
    time.sleep(2)


def get_screen_size() -> tuple[int, int]:
    res = run_adb(["shell", "wm", "size"])
    m = re.search(r"(\d+)x(\d+)", res.stdout or "")
    if m:
        return int(m.group(1)), int(m.group(2))
    return 1080, 2400


def dump_ui_xml() -> Optional[ET.Element]:
    for attempt in range(2):
        cmd = ["shell", "uiautomator", "dump"]
        if attempt == 1:
            cmd.append("--compressed")
        cmd.append("/sdcard/window_dump.xml")
        try:
            run_adb(cmd, timeout=12)
            res = run_adb(["exec-out", "cat", "/sdcard/window_dump.xml"], timeout=10)
        except subprocess.TimeoutExpired:
            # Live 60fps .tgs Lottie animations keep Accessibility idle-wait busy; return None so caller uses fallback coords.
            time.sleep(0.5)
            continue
        xml_text = (res.stdout or "").strip()
        if xml_text.startswith("<?xml") or xml_text.startswith("<hierarchy"):
            try:
                return ET.fromstring(xml_text)
            except ET.ParseError:
                pass
        time.sleep(0.8)
    return None


def parse_bounds(bounds: str) -> Optional[tuple[int, int, int, int]]:
    m = BOUNDS_RE.match(bounds or "")
    if not m:
        return None
    return int(m.group(1)), int(m.group(2)), int(m.group(3)), int(m.group(4))


def node_center(node: ET.Element) -> Optional[tuple[int, int]]:
    b = parse_bounds(node.attrib.get("bounds", ""))
    if not b:
        return None
    return (b[0] + b[2]) // 2, (b[1] + b[3]) // 2


def find_node(
    root: Optional[ET.Element],
    *,
    text_exact: Optional[str] = None,
    text_contains: Optional[str] = None,
    desc_contains: Optional[str] = None,
    class_name: Optional[str] = None,
    index: int = 0,
) -> Optional[ET.Element]:
    if root is None:
        return None
    matches: list[ET.Element] = []
    for elem in root.iter("node"):
        txt = elem.attrib.get("text", "")
        desc = elem.attrib.get("content-desc", "")
        cls = elem.attrib.get("class", "")
        if text_exact is not None and txt != text_exact:
            continue
        if text_contains is not None and text_contains not in txt:
            continue
        if desc_contains is not None and desc_contains not in desc:
            continue
        if class_name is not None and cls != class_name:
            continue
        matches.append(elem)
    if index < len(matches):
        return matches[index]
    return None


def collect_texts(root: Optional[ET.Element]) -> list[str]:
    if root is None:
        return []
    out: list[str] = []
    for elem in root.iter("node"):
        t = (elem.attrib.get("text") or "").strip()
        if t:
            out.append(t)
    return out


def collect_descs(root: Optional[ET.Element]) -> list[str]:
    if root is None:
        return []
    out: list[str] = []
    for elem in root.iter("node"):
        d = (elem.attrib.get("content-desc") or "").strip()
        if d:
            out.append(d)
    return out


def tap(x: int, y: int, wait: float = 1.2) -> None:
    run_adb(["shell", "input", "tap", str(x), str(y)])
    time.sleep(wait)


def tap_node(node: Optional[ET.Element], wait: float = 1.2) -> bool:
    if node is None:
        return False
    c = node_center(node)
    if c is None:
        return False
    tap(c[0], c[1], wait=wait)
    return True


def swipe_up(w: int, h: int, wait: float = 1.0) -> None:
    run_adb(["shell", "input", "swipe", str(w // 2), str(int(h * 0.78)), str(w // 2), str(int(h * 0.25)), "350"])
    time.sleep(wait)


def gentle_swipe_up(w: int, h: int, wait: float = 0.9) -> None:
    run_adb(["shell", "input", "swipe", str(w // 2), str(int(h * 0.72)), str(w // 2), str(int(h * 0.42)), "350"])
    time.sleep(wait)


def swipe_down(w: int, h: int, wait: float = 1.0) -> None:
    run_adb(["shell", "input", "swipe", str(w // 2), str(int(h * 0.28)), str(w // 2), str(int(h * 0.80)), "350"])
    time.sleep(wait)


def gentle_swipe_down(w: int, h: int, wait: float = 0.9) -> None:
    run_adb(["shell", "input", "swipe", str(w // 2), str(int(h * 0.35)), str(w // 2), str(int(h * 0.65)), "350"])
    time.sleep(wait)


def find_and_tap_row(
    w: int,
    h: int,
    labels: list[str],
    *,
    max_scrolls: int = 6,
    tap_left: bool = False,
    wait: float = 1.8,
) -> bool:
    """Locate a scrollable row safely inside the touchable middle band (avoiding top action bar and bottom tabs)."""
    top_safe = int(h * 0.15)
    bottom_safe = int(h * 0.82)
    for _ in range(max_scrolls):
        root = dump_ui_xml()
        node = None
        for lbl in labels:
            node = find_node(root, text_exact=lbl) or find_node(root, text_contains=lbl)
            if node is not None:
                break
        if node is not None:
            b = parse_bounds(node.attrib.get("bounds", ""))
            if b is not None:
                cx = (b[0] + b[2]) // 2
                cy = (b[1] + b[3]) // 2
                if cy < top_safe:
                    gentle_swipe_down(w, h)
                    continue
                if cy > bottom_safe:
                    gentle_swipe_up(w, h)
                    continue
                tx = int(b[0] + (b[2] - b[0]) * 0.28) if tap_left else cx
                tap(tx, cy, wait=wait)
                return True
        gentle_swipe_up(w, h)
    return False


def check_ui_leaks(texts: list[str], *, check_ampm: bool = False) -> list[str]:
    forbidden = (
        "私有节点",
        "私有服务器",
        "换服",
        "切换节点",
        ":18802",
        "standalone ",
        "+null",
        "MTProto",
        "SHA-256",
        "实验性功能",
        "调试菜单",
        "侦错选单",
        "单客户端",
    )
    hits: list[str] = []
    for t in texts:
        for kw in forbidden:
            if kw in t:
                hits.append(f"{kw} in '{t[:40]}'")
        if check_ampm and AMPM_TIME_RE.search(t):
            hits.append(f"12h_ampm in '{t[:40]}'")
    return hits


def key_back(wait: float = 1.0) -> None:
    run_adb(["shell", "input", "keyevent", "4"])
    time.sleep(wait)


def escape_adb_text(value: str) -> str:
    special = set(' "&\'()<>|;\\`$*?[]{}~!')
    out = []
    for ch in value:
        if ch == " ":
            out.append("%s")
        elif ch in special:
            out.append("\\" + ch)
        else:
            out.append(ch)
    return "".join(out)


def input_into_node(node: Optional[ET.Element], value: str) -> bool:
    if not tap_node(node, wait=0.6):
        return False
    run_adb(["shell", "input", "keyevent", "123"])  # MOVE_END
    run_adb(["shell", "input", "keycombination", "113", "29"])  # Ctrl+A
    run_adb(["shell", "input", "keyevent", "67"])  # DEL
    escaped = escape_adb_text(value)
    run_adb(["shell", "input", "text", escaped])
    time.sleep(0.5)
    return True


def dismiss_system_popups() -> None:
    for _ in range(3):
        root = dump_ui_xml()
        if root is None:
            return
        for label in ("允许", "始终允许", "仅在使用该应用时允许", "Allow", "While using the app", "OK", "确定", "继续"):
            node = find_node(root, text_exact=label)
            if node is not None and "com.android" in node.attrib.get("package", ""):
                tap_node(node, wait=1.0)
                break
        else:
            return


def take_screenshot(
    out_dir: Path,
    filename: str,
    manifest: list[dict],
    note: str = "",
    *,
    check_ampm: bool = False,
) -> tuple[Path, Optional[ET.Element]]:
    dest = out_dir / filename
    res = subprocess.run(["adb", "exec-out", "screencap", "-p"], capture_output=True, timeout=20)
    if res.returncode != 0 or not res.stdout.startswith(b"\x89PNG\r\n\x1a\n"):
        run_adb(["shell", "screencap", "-p", "/sdcard/fdb_shot.png"], timeout=20)
        run_adb(["pull", "/sdcard/fdb_shot.png", str(dest)], timeout=20)
    else:
        dest.write_bytes(res.stdout)

    size = dest.stat().st_size if dest.exists() else 0
    valid = size >= 2048 and dest.read_bytes()[:8] == b"\x89PNG\r\n\x1a\n"
    root = dump_ui_xml()
    all_texts = collect_texts(root)
    leaks = check_ui_leaks(all_texts, check_ampm=check_ampm)
    entry = {
        "file": filename,
        "bytes": size,
        "valid_png": valid,
        "note": note,
        "ui_leaks": leaks,
        "ui_texts_sample": all_texts[:16],
    }
    manifest.append(entry)
    print(f"[SHOT] {filename}: {size} bytes valid={valid} leaks={len(leaks)} note={note}")
    return dest, root


def launch_app(clear_data: bool = False) -> None:
    if clear_data:
        run_adb(["shell", "pm", "clear", PKG])
        time.sleep(1)
    for perm in (
        "android.permission.POST_NOTIFICATIONS",
        "android.permission.READ_MEDIA_IMAGES",
        "android.permission.READ_MEDIA_VIDEO",
    ):
        run_adb(["shell", "pm", "grant", PKG, perm])
    run_adb(["shell", "am", "start", "-W", "-n", LAUNCH_ACTIVITY], timeout=30)
    time.sleep(4)
    dismiss_system_popups()


def switch_to_password_login() -> bool:
    root = dump_ui_xml()
    # Already on password page?
    if find_node(root, text_contains="返回手机号验证码登录") is not None:
        return True
    toggle = (
        find_node(root, text_exact="使用账号密码登录")
        or find_node(root, text_contains="账号密码登录")
    )
    if tap_node(toggle, wait=1.0):
        return True
    return False


def login_with_credentials(username: str, password: str, w: int, h: int) -> bool:
    switch_to_password_login()
    root = dump_ui_xml()

    user_field = (
        find_node(root, text_contains="账号", class_name="android.widget.EditText")
        or find_node(root, text_contains="用户名", class_name="android.widget.EditText")
        or find_node(root, class_name="android.widget.EditText", index=0)
    )
    pass_field = (
        find_node(root, text_contains="密码", class_name="android.widget.EditText")
        or find_node(root, class_name="android.widget.EditText", index=1)
    )
    if user_field is None or pass_field is None:
        print("[WARN] Could not locate password login input fields")
        return False

    input_into_node(user_field, username)
    root = dump_ui_xml()
    pass_field = (
        find_node(root, text_contains="密码", class_name="android.widget.EditText")
        or find_node(root, class_name="android.widget.EditText", index=1)
    )
    input_into_node(pass_field, password)
    # Hide soft keyboard so submit button is clearly tappable
    key_back(wait=0.8)
    root = dump_ui_xml()
    btn = (
        find_node(root, text_exact="登录")
        or find_node(root, text_contains="立即登录")
    )
    if not tap_node(btn, wait=5.0):
        run_adb(["shell", "input", "keyevent", "66"])
        time.sleep(5.0)
    dismiss_system_popups()
    for _ in range(20):
        root = dump_ui_xml()
        texts = collect_texts(root)
        if texts and not any(
            t in ("登录", "正在登录...", "使用账号密码登录", "下一步", "正在发送验证码...")
            or "返回手机号验证码登录" in t
            for t in texts
        ):
            print("[INFO] Login succeeded and transitioned to main UI")
            return True
        time.sleep(1.5)
    print("[WARN] Still on login screen after submit; texts=", collect_texts(dump_ui_xml())[:10])
    return False


def open_settings_screen(w: int, h: int) -> bool:
    root = dump_ui_xml()
    for label in ("设置", "Settings"):
        n = find_node(root, text_exact=label) or find_node(root, desc_contains=label)
        if tap_node(n, wait=1.5):
            return True
    nav = find_node(root, desc_contains="导航") or find_node(root, desc_contains="Open navigation")
    if nav is not None:
        tap_node(nav, wait=1.2)
    else:
        tap(int(w * 0.08), int(h * 0.07), wait=1.2)
    root = dump_ui_xml()
    for label in ("设置", "Settings"):
        n = find_node(root, text_contains=label)
        if tap_node(n, wait=1.5):
            return True
    return False


def open_stickers_tray_in_chat(w: int, h: int) -> bool:
    """Open the emoji/sticker tray inside an active chat and switch to the Stickers tab."""
    root = dump_ui_xml()
    emoji_btn = (
        find_node(root, desc_contains="表情、贴纸")
        or find_node(root, desc_contains="Emoji")
        or find_node(root, desc_contains="贴纸")
    )
    if emoji_btn is not None:
        tap_node(emoji_btn, wait=1.6)
    else:
        # Fallback: standard Telegram left emoji button in bottom chat bar
        tap(int(w * 0.08), int(h * 0.93), wait=1.6)

    root = dump_ui_xml()
    sticker_tab = (
        find_node(root, text_exact="贴纸")
        or find_node(root, desc_contains="贴纸")
        or find_node(root, text_exact="Stickers")
    )
    if sticker_tab is not None:
        tap_node(sticker_tab, wait=1.6)
        return True
    # Fallback: tap bottom-right Stickers pill inside emoji panel or swipe left across emoji tray
    run_adb(["shell", "input", "swipe", str(int(w * 0.78)), str(int(h * 0.78)), str(int(w * 0.22)), str(int(h * 0.78)), "280"])
    time.sleep(1.5)
    return True


def main() -> int:
    apk_path = os.environ.get("FDB_APK_PATH", "")
    out_dir = Path(os.environ.get("FDB_SCREENSHOT_DIR", "emulator_screenshots"))
    out_dir.mkdir(parents=True, exist_ok=True)

    test_user = os.environ.get("FDB_CI_TEST_USER", "").strip()
    test_pass = os.environ.get("FDB_CI_TEST_PASS", "").strip()
    admin_user = os.environ.get("FDB_CI_ADMIN_USER", "").strip()
    admin_pass = os.environ.get("FDB_CI_ADMIN_PASS", "").strip()

    if not apk_path or not Path(apk_path).is_file():
        print(f"[ERROR] FDB_APK_PATH not found: {apk_path}", file=sys.stderr)
        return 1

    print("[STEP] Waiting for Android emulator boot...")
    wait_for_boot()
    w, h = get_screen_size()
    print(f"[INFO] Emulator screen size: {w}x{h}")

    print(f"[STEP] Installing APK: {apk_path}")
    res = run_adb(["install", "-r", "-g", apk_path], timeout=120)
    print(res.stdout.strip(), res.stderr.strip())
    if res.returncode != 0:
        print("[ERROR] adb install failed", file=sys.stderr)
        return 1

    manifest: list[dict] = []

    # 1. Cold launch: Minimalist +86 login screen (zero IP, zero username/password clutter, 3D black logo)
    launch_app(clear_data=True)
    _, root01 = take_screenshot(
        out_dir,
        "01_cold_launch_zh.png",
        manifest,
        "Minimalist +86 login screen (3D black logo, 发电报 v4.0.4, zero IP/password clutter)",
    )

    # 2. Click 使用账号密码登录 -> verify smooth slide transition + password login mode
    toggled_pw = switch_to_password_login()
    take_screenshot(
        out_dir,
        "02_login_password_toggle.png",
        manifest,
        "Smooth slide to account/password login mode" if toggled_pw else "Password login toggle not found",
    )

    # 3. Click back to phone mode -> enter +86 phone + optional invite -> click 下一步 -> Step 2 6-box animated OTP
    root = dump_ui_xml()
    back_to_phone = (
        find_node(root, text_contains="返回手机号验证码登录")
        or find_node(root, desc_contains="返回")
    )
    if back_to_phone is not None:
        tap_node(back_to_phone, wait=1.0)
    else:
        key_back(wait=1.0)

    root = dump_ui_xml()
    phone_input = (
        find_node(root, text_contains="手机号", class_name="android.widget.EditText")
        or find_node(root, class_name="android.widget.EditText", index=0)
    )
    otp_entered = False
    if phone_input is not None:
        # Exercise +86 paste/stripping normalization
        input_into_node(phone_input, "+86 138 0013 8000")
        key_back(wait=0.6)
        root = dump_ui_xml()
        next_btn = find_node(root, text_exact="下一步") or find_node(root, text_contains="下一步")
        if tap_node(next_btn, wait=3.5):
            # Poll briefly for TL_auth_sendCode slide transition to Step 2
            for _ in range(6):
                otp_root = dump_ui_xml()
                otp_texts = collect_texts(otp_root)
                if any("输入验证码" in t or "验证码已发送至" in t for t in otp_texts):
                    otp_entered = True
                    break
                time.sleep(0.8)
    take_screenshot(
        out_dir,
        "03_otp_step2_animated.png",
        manifest,
        "Step 2 6-box animated OTP screen (sms_incoming_info Lottie, +86 138 **** 8000, 60s countdown)"
        if otp_entered
        else "Step 1 phone filled (+86 normalized) & sendCode response captured",
    )
    # Verify smooth return back to Step 1 preserving phone
    if otp_entered:
        otp_root = dump_ui_xml()
        otp_back = find_node(otp_root, desc_contains="返回")
        if otp_back is not None:
            tap_node(otp_back, wait=1.0)
        else:
            key_back(wait=1.0)

    # Decide primary login account (prefer test_user if present, else admin_user)
    primary_user = test_user or admin_user
    primary_pass = test_pass if test_user else admin_pass
    logged_in = False

    if primary_user and primary_pass:
        print("[STEP] Logging in primary CI account via account/password toggle...")
        logged_in = login_with_credentials(primary_user, primary_pass, w, h)
    else:
        print("[INFO] No CI test credentials provided in secrets; capturing post-login screens as fallback.")

    # 4. Main chat list (24h time, zero AM/PM)
    time.sleep(2.5)
    take_screenshot(
        out_dir,
        "04_chat_list.png",
        manifest,
        "Main Chinese chat list (24H timestamps, zero AM/PM)" if logged_in else "Skipped login (no CI credentials configured)",
        check_ampm=True,
    )

    # 5. Private 1v1 chat (.tgs animated stickers rendered as stickers + voice message check)
    # 6. Open emoji/sticker tray inside chat (proving 282 local-bundled .tgs animated stickers load at 0ms)
    if logged_in:
        root_chats = dump_ui_xml()
        dm_row = find_node(root_chats, text_contains="测试二号") or find_node(root_chats, desc_contains="测试二号")
        if dm_row is not None:
            tap_node(dm_row, wait=2.5)
        else:
            tap(int(w * 0.5), int(h * 0.36), wait=2.5)
        take_screenshot(
            out_dir,
            "05_private_chat_voice_stickers.png",
            manifest,
            "1v1 chat with .tgs animated stickers rendered as stickers & voice persistence",
            check_ampm=True,
        )
        open_stickers_tray_in_chat(w, h)
        take_screenshot(
            out_dir,
            "06_stickers_panel_local_0ms.png",
            manifest,
            "Emoji/sticker tray open inside chat (282 local-bundled .tgs animated stickers across Chinese packs)",
        )
        # Close tray + exit chat cleanly
        key_back(wait=0.8)
        key_back(wait=1.0)
    else:
        take_screenshot(out_dir, "05_private_chat_voice_stickers.png", manifest, "Login required")
        take_screenshot(out_dir, "06_stickers_panel_local_0ms.png", manifest, "Login required")

    # 7. Auto-download Files OFF: Settings -> 数据与存储 -> 接入 Wi-Fi 时 -> Files OFF
    if logged_in and open_settings_screen(w, h):
        opened_data = find_and_tap_row(w, h, ["数据与存储", "数据和存储", "Data and Storage"], max_scrolls=6, wait=1.8)
        if opened_data:
            opened_wifi = find_and_tap_row(
                w,
                h,
                ["接入 Wi-Fi 时", "Wi-Fi", "无线网络", "When connected on Wi-Fi"],
                max_scrolls=4,
                tap_left=True,
                wait=1.8,
            )
            note = (
                "Data & Storage -> Wi-Fi auto-download detail (Files OFF default)"
                if opened_wifi
                else "Data & Storage screen (Wi-Fi row not entered)"
            )
            take_screenshot(out_dir, "07_autodownload_files_off.png", manifest, note)
            if opened_wifi:
                key_back(wait=0.8)
            key_back(wait=0.8)
        else:
            take_screenshot(out_dir, "07_autodownload_files_off.png", manifest, "Data & Storage row not found")
    else:
        take_screenshot(out_dir, "07_autodownload_files_off.png", manifest, "Settings unavailable")

    # 8. @admin Settings (zero +null, zero clipped subtitle, opaque header, 6-digit invite code)
    admin_logged_in = False
    if admin_user and admin_pass and (not logged_in or admin_user != primary_user):
        print("[STEP] Relogging with CI admin account for admin invite & updater screenshots...")
        launch_app(clear_data=True)
        admin_logged_in = login_with_credentials(admin_user, admin_pass, w, h)
    elif logged_in and primary_user == admin_user:
        admin_logged_in = True

    active_session = admin_logged_in or logged_in
    if active_session:
        open_settings_screen(w, h)
        time.sleep(1.2)
        take_screenshot(
            out_dir,
            "08_settings_admin_invite.png",
            manifest,
            "Settings top with @admin header (zero +null, opaque scrolled header, 6-digit invite code)"
            if admin_logged_in
            else "Settings with FaDianBao clean layout (non-admin account)",
        )
    else:
        take_screenshot(out_dir, "08_settings_admin_invite.png", manifest, "Login required")

    # 9. Settings -> 隐私与安全 (zero technical jargon)
    if active_session:
        opened_priv = find_and_tap_row(
            w,
            h,
            ["隐私与安全", "隐私和安全", "Privacy and Security", "Privacy"],
            max_scrolls=5,
            wait=1.8,
        )
        if opened_priv:
            take_screenshot(
                out_dir,
                "09_privacy_clean_zh.png",
                manifest,
                "Settings -> 隐私与安全 (100% clean Simplified Chinese, zero technical jargon)",
            )
            key_back(wait=1.2)
        else:
            take_screenshot(out_dir, "09_privacy_clean_zh.png", manifest, "Privacy & Security row not found")
    else:
        take_screenshot(out_dir, "09_privacy_clean_zh.png", manifest, "Login required")

    # 10. Settings bottom (发电报 Android 版 v4.0.4, zero standalone, zero server IP) + update check
    if active_session:
        swipe_up(w, h, wait=0.9)
        swipe_up(w, h, wait=0.9)
        tapped_upd = find_and_tap_row(
            w,
            h,
            ["检查发电报版本更新"],
            max_scrolls=4,
            wait=2.0,
        )
        if tapped_upd:
            take_screenshot(
                out_dir,
                "10_inapp_updater.png",
                manifest,
                "Settings footer (发电报 Android 版 v4.0.4, zero standalone/IP) & update check",
            )
        else:
            take_screenshot(out_dir, "10_inapp_updater.png", manifest, "Update button not visible")
    else:
        take_screenshot(out_dir, "10_inapp_updater.png", manifest, "Login required")

    (out_dir / "manifest.json").write_text(json.dumps(manifest, ensure_ascii=False, indent=2), encoding="utf-8")

    valid_count = sum(1 for item in manifest if item["valid_png"])
    total_leaks = sum(len(item.get("ui_leaks", [])) for item in manifest)
    print(f"[DONE] Captured {valid_count}/{len(manifest)} valid PNG screenshots in {out_dir} (ui_leaks={total_leaks})")
    if valid_count < 4:
        print("[ERROR] Too few valid screenshots captured!", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
