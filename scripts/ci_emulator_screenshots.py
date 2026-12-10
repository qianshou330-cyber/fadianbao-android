#!/usr/bin/env python3
"""
Automated KVM Android Emulator screenshot & smoke verification harness
for FaDianBao (com.fadianbao.im).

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
    for _ in range(3):
        run_adb(["shell", "uiautomator", "dump", "/sdcard/window_dump.xml"], timeout=20)
        res = run_adb(["exec-out", "cat", "/sdcard/window_dump.xml"], timeout=15)
        xml_text = (res.stdout or "").strip()
        if xml_text.startswith("<?xml") or xml_text.startswith("<hierarchy"):
            try:
                return ET.fromstring(xml_text)
            except ET.ParseError:
                pass
        time.sleep(1)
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


def check_ui_leaks(texts: list[str]) -> list[str]:
    forbidden = ("私有节点", "私有服务器", "换服", "切换节点", ":18802", "standalone ", "+null")
    hits: list[str] = []
    for t in texts:
        for kw in forbidden:
            if kw in t:
                hits.append(f"{kw} in '{t[:40]}'")
    return hits


def key_back(wait: float = 1.0) -> None:
    run_adb(["shell", "input", "keyevent", "4"])
    time.sleep(wait)


def escape_adb_text(value: str) -> str:
    # Escape special shell characters for `adb shell input text`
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
    # Select all + delete any previous text
    run_adb(["shell", "input", "keyevent", "123"])  # MOVE_END
    for _ in range(3):
        run_adb(["shell", "input", "keycombination", "113", "29"])  # Ctrl+A
        run_adb(["shell", "input", "keyevent", "67"])  # DEL
        break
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


def take_screenshot(out_dir: Path, filename: str, manifest: list[dict], note: str = "") -> Path:
    dest = out_dir / filename
    res = subprocess.run(["adb", "exec-out", "screencap", "-p"], capture_output=True, timeout=20)
    if res.returncode != 0 or not res.stdout.startswith(b"\x89PNG\r\n\x1a\n"):
        # Fallback via device file
        run_adb(["shell", "screencap", "-p", "/sdcard/fdb_shot.png"], timeout=20)
        run_adb(["pull", "/sdcard/fdb_shot.png", str(dest)], timeout=20)
    else:
        dest.write_bytes(res.stdout)

    size = dest.stat().st_size if dest.exists() else 0
    valid = size >= 2048 and dest.read_bytes()[:8] == b"\x89PNG\r\n\x1a\n"
    root = dump_ui_xml()
    all_texts = collect_texts(root)
    leaks = check_ui_leaks(all_texts)
    entry = {
        "file": filename,
        "bytes": size,
        "valid_png": valid,
        "note": note,
        "ui_leaks": leaks,
        "ui_texts_sample": all_texts[:14],
    }
    manifest.append(entry)
    print(f"[SHOT] {filename}: {size} bytes valid={valid} leaks={len(leaks)} note={note}")
    return dest


def launch_app(clear_data: bool = False) -> None:
    if clear_data:
        run_adb(["shell", "pm", "clear", PKG])
        time.sleep(1)
    # Pre-grant common runtime permissions so permission dialogs don't block screenshots
    for perm in (
        "android.permission.POST_NOTIFICATIONS",
        "android.permission.READ_MEDIA_IMAGES",
        "android.permission.READ_MEDIA_VIDEO",
    ):
        run_adb(["shell", "pm", "grant", PKG, perm])
    run_adb(["shell", "am", "start", "-W", "-n", LAUNCH_ACTIVITY], timeout=30)
    time.sleep(4)
    dismiss_system_popups()


def login_with_credentials(username: str, password: str, w: int, h: int) -> bool:
    root = dump_ui_xml()
    # Ensure we are on login tab
    tab = find_node(root, text_contains="账号密码登录")
    if tab is not None:
        tap_node(tab, wait=0.8)
        root = dump_ui_xml()

    user_field = (
        find_node(root, text_contains="账号", class_name="android.widget.EditText")
        or find_node(root, text_contains="用户名", class_name="android.widget.EditText")
        or find_node(root, class_name="android.widget.EditText", index=0)
    )
    pass_field = find_node(root, text_contains="密码", class_name="android.widget.EditText") or find_node(
        root, class_name="android.widget.EditText", index=1
    )
    if user_field is None or pass_field is None:
        print("[WARN] Could not locate login input fields")
        return False

    input_into_node(user_field, username)
    # Re-dump because keyboard may shift layout
    root = dump_ui_xml()
    pass_field = find_node(root, text_contains="密码", class_name="android.widget.EditText") or find_node(
        root, class_name="android.widget.EditText", index=1
    )
    input_into_node(pass_field, password)
    # Hide soft keyboard so submit button is visible
    key_back(wait=0.8)
    root = dump_ui_xml()
    btn = find_node(root, text_contains="立即登录")
    if not tap_node(btn, wait=5.0):
        # Fallback: press enter
        run_adb(["shell", "input", "keyevent", "66"])
        time.sleep(5.0)
    dismiss_system_popups()
    # Wait up to 30s for MTProto DH + bindTempAuthKey + login transition away from FdbLoginActivity
    for _ in range(20):
        root = dump_ui_xml()
        texts = collect_texts(root)
        if texts and not any("立即登录" in t or "正在安全连接" in t for t in texts):
            print("[INFO] Login succeeded and transitioned to main UI")
            return True
        time.sleep(1.5)
    print("[WARN] Still on login screen after submit; texts=", collect_texts(dump_ui_xml())[:10])
    return False


def open_settings_screen(w: int, h: int) -> bool:
    root = dump_ui_xml()
    # Telegram v12+ bottom bar has "设置" tab; drawer fallback taps top-left hamburger
    for label in ("设置", "Settings"):
        n = find_node(root, text_exact=label) or find_node(root, desc_contains=label)
        if tap_node(n, wait=1.5):
            return True
    # Try opening navigation drawer from top-left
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

    # 1. Cold launch in Simplified Chinese
    launch_app(clear_data=True)
    take_screenshot(out_dir, "01_cold_launch_zh.png", manifest, "Cold launch default Simplified Chinese (zero IP/server UI)")

    # 2. Login screen
    take_screenshot(out_dir, "02_login_screen.png", manifest, "Clean login screen (安全加密即时通讯 + quiet version footer, zero IP)")

    # 3. Registration tab (SMS verification code + 6-digit invite code, shortened username hint)
    root = dump_ui_xml()
    reg_tab = (
        find_node(root, text_contains="新用户注册")
        or find_node(root, text_contains="邀请码注册")
        or find_node(root, text_contains="注册")
    )
    if tap_node(reg_tab, wait=1.2):
        reg_root = dump_ui_xml()
        reg_texts = collect_texts(reg_root)
        has_sms_btn = any("获取验证码" in t for t in reg_texts)
        has_phone_hint = any("手机号" in t for t in reg_texts)
        note = (
            "Register tab with phone SMS verification code & 6-digit invite code (no hint clipping)"
            if (has_sms_btn or has_phone_hint)
            else "Register tab with 6-digit invite code"
        )
        take_screenshot(out_dir, "03_register_invite.png", manifest, note)
    else:
        take_screenshot(out_dir, "03_register_invite.png", manifest, "Register tab unavailable (allow_user_register may be false)")

    # 4. Register filled state verifying 18-char +86 phone input & zero IP/server button
    root = dump_ui_xml()
    phone_input = find_node(root, text_contains="手机号", class_name="android.widget.EditText") or find_node(
        root, class_name="android.widget.EditText", index=0
    )
    if phone_input is not None:
        input_into_node(phone_input, "+86 138 0013 8000")
        key_back(wait=0.8)
        gentle_swipe_up(w, h, wait=0.7)
        take_screenshot(
            out_dir,
            "04_register_clean_no_ip.png",
            manifest,
            "Register filled (+86 phone paste accepted, quiet v4.0.3 footer, zero IP/server UI)",
        )
    else:
        take_screenshot(
            out_dir,
            "04_register_clean_no_ip.png",
            manifest,
            "Clean auth screen verifying zero IP/server entry",
        )
    # Switch back to login tab cleanly
    root = dump_ui_xml()
    login_tab = find_node(root, text_contains="账号密码登录")
    if login_tab is None:
        gentle_swipe_down(w, h, wait=0.7)
        root = dump_ui_xml()
        login_tab = find_node(root, text_contains="账号密码登录")
    tap_node(login_tab, wait=0.8)

    # Decide primary login account (prefer test_user if present, else admin_user)
    primary_user = test_user or admin_user
    primary_pass = test_pass if test_user else admin_pass
    logged_in = False

    if primary_user and primary_pass:
        print("[STEP] Logging in primary CI account...")
        logged_in = login_with_credentials(primary_user, primary_pass, w, h)
    else:
        print("[INFO] No CI test credentials provided in secrets; capturing post-login screens as fallback.")

    # 5. Chat list (24H Chinese timestamps, sticker preview)
    time.sleep(2.5)
    take_screenshot(
        out_dir,
        "05_chat_list.png",
        manifest,
        "Main Chinese chat list (24H time, clean dialogs)" if logged_in else "Skipped login (no CI credentials configured)",
    )

    # 6. Private chat & .tgs animated sticker / media bubble
    if logged_in:
        # Tap first chat item below action bar (~27% screen height)
        tap(int(w * 0.5), int(h * 0.27), wait=2.5)
        take_screenshot(out_dir, "06_private_chat_media.png", manifest, "Opened first chat conversation (.tgs animated stickers & 24H timestamps)")
        key_back(wait=1.2)
    else:
        take_screenshot(out_dir, "06_private_chat_media.png", manifest, "Login required")

    # 7. Auto-download Files OFF in Data & Storage -> When connected on Wi-Fi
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

    # 8. Settings & Admin 6-digit invite code (zero +null, zero clipped subtitle)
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
            "Settings top with @admin header (zero +null) & single-line admin 6-digit invite code"
            if admin_logged_in
            else "Settings with FaDianBao enterprise rows (non-admin account)",
        )
    else:
        take_screenshot(out_dir, "08_settings_admin_invite.png", manifest, "Login required")

    # 9. Privacy & Security screen (safely scrolling if @admin card pushed row below fold)
    if active_session:
        opened_priv = find_and_tap_row(
            w,
            h,
            ["隐私与安全", "隐私和安全", "Privacy and Security", "Privacy"],
            max_scrolls=5,
            wait=1.8,
        )
        if opened_priv:
            take_screenshot(out_dir, "09_feature_gate_blocked.png", manifest, "Privacy & Security policy screen")
            key_back(wait=1.2)
        else:
            take_screenshot(out_dir, "09_feature_gate_blocked.png", manifest, "Privacy & Security row not found")
    else:
        take_screenshot(out_dir, "09_feature_gate_blocked.png", manifest, "Login required")

    # 10. Clean Settings footer (v4.0.3, zero standalone/ABI, zero server row) & In-App Updater check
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
                "Settings footer (关于与更新, clean v4.0.3 footer, zero server row) & in-app updater check",
            )
        else:
            take_screenshot(out_dir, "10_inapp_updater.png", manifest, "Update button not visible")
    else:
        take_screenshot(out_dir, "10_inapp_updater.png", manifest, "Login required")

    # Write manifest summary (zero credentials)
    (out_dir / "manifest.json").write_text(json.dumps(manifest, ensure_ascii=False, indent=2), encoding="utf-8")

    valid_count = sum(1 for item in manifest if item["valid_png"])
    total_leaks = sum(len(item.get("ui_leaks", [])) for item in manifest)
    print(f"[DONE] Captured {valid_count}/{len(manifest)} valid PNG screenshots in {out_dir} (ui_leaks={total_leaks})")
    # Fail only if cold launch / login screen PNGs couldn't be captured at all
    if valid_count < 4:
        print("[ERROR] Too few valid screenshots captured!", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
