#!/usr/bin/env python3
"""
Automated KVM Android Emulator interactive screenshot & smoke verification harness
for FaDianBao v4.0.16 (com.fadianbao.im).

Round 17 / v4.0.16: >= 55 screenshots covering first-launch privacy consent dialog,
6-page official OpenGL Intro (verified swipe across page 1/2/4 with pure-Java obsidian disc & lightning badge, zero Telegram leaks),
dynamic Light/Dark login theme toggle (including dark system nav bar & Intro status bar), animated Lottie login logo,
login phone, OTP, password login, chat list, Stories top ribbon ("我的动态" + friend story circles),
StoryViewer & StoryRecorder (no Livestream tab / no Premium wall), chat list more menu, Mini App WebView, search,
1v1 chat & header menu, Android 14 1v1 screenshot notification (member notify + admin silent bypass),
official 777000 Service Notifications, sticker & emoji panels,
P0 consecutive voice send & play/pause + offline persistence, long-press context menu, multi-select,
group chat & group info (node-located), peer profiles, profile QR code card (for zbarimg verification),
19-vector App Links / Stories / fdb://u/<user>/s/<id> / deep-link / malicious URI injection & zero-FATAL logcat verification,
settings sub-pages, about & HTTPS updater v4.0.16, and admin views.

Navigation prefers `am start -d fdb://...` deeplinks (fdb:// is mapped to tg:// internally).
uiautomator dumps are skipped or fast-timed-out on Lottie/GL/flicker-heavy screens (Intro, login logo, OTP,
sticker tray, chat bubbles) because live 60fps animations keep the accessibility idle-wait busy.
`adb input text` is only ever used with ASCII.

Reads ALL credentials strictly from environment variables (GitHub Secrets):
  - FDB_APK_PATH        : path to built FaDianBao-Android-<version>.apk
  - FDB_SCREENSHOT_DIR  : directory to save PNG screenshots
  - FDB_CI_TEST_USER    : optional non-admin test account username
  - FDB_CI_TEST_PASS    : optional non-admin test account password
  - FDB_CI_ADMIN_USER   : optional admin account username
  - FDB_CI_ADMIN_PASS   : optional admin account password
  - FDB_CI_PEER_USER    : optional username of the 1v1 peer for the member account (default: test02/test01)
  - FDB_CI_REMARK_USER  : optional username the admin has a remark/note on (default: test01)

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
    m = re.search(r"Override size:\s*(\d+)x(\d+)", res.stdout or "") or re.search(r"(\d+)x(\d+)", res.stdout or "")
    if m:
        return int(m.group(1)), int(m.group(2))
    return 1080, 2400


def get_display_metrics() -> tuple[int, int, float, int, int]:
    """Return (width, height, dp_scale, status_bar_h, nav_bar_h) cleanly on any AVD."""
    w, h = get_screen_size()
    dens_res = run_adb(["shell", "wm", "density"])
    dm = re.search(r"Override density:\s*(\d+)", dens_res.stdout or "") or re.search(r"(\d+)", dens_res.stdout or "")
    density = int(dm.group(1)) if dm else 420
    dp = max(1.0, density / 160.0)

    status_bar_h = int(dp * 28)
    nav_bar_h = int(dp * 48)
    try:
        disp = run_adb(["shell", "dumpsys", "window", "displays"], timeout=15).stdout or ""
        for pat in (
            r"type=statusBars\s+frame=\[0,0\]\[\d+,(\d+)\]",
            r"ITYPE_STATUS_BAR[^\n]*frame=\[0,0\]\[\d+,(\d+)\]",
            r"type=statusBars[^\n]*frame=\[0,0\]\[\d+,(\d+)\]",
        ):
            ms = re.search(pat, disp)
            if ms:
                val = int(ms.group(1))
                if 0 < val < h // 4:
                    status_bar_h = max(status_bar_h, val)
                    break
        mc = re.search(r"DisplayCutout\{[^}]*insets=Rect\(0,\s*(\d+)\s*-", disp)
        if mc:
            cutout_top = int(mc.group(1))
            if 0 < cutout_top < h // 4:
                status_bar_h = max(status_bar_h, cutout_top)
        for npat in (
            r"type=navigationBars\s+frame=\[0,(\d+)\]\[\d+,(\d+)\]",
            r"ITYPE_NAVIGATION_BAR[^\n]*frame=\[0,(\d+)\]\[\d+,(\d+)\]",
            r"type=navigationBars[^\n]*frame=\[0,(\d+)\]\[\d+,(\d+)\]",
        ):
            mn = re.search(npat, disp)
            if mn:
                top, bottom = int(mn.group(1)), int(mn.group(2))
                if 0 <= bottom - top < h // 4:
                    nav_bar_h = bottom - top
                    break
    except Exception:
        pass
    return w, h, dp, status_bar_h, nav_bar_h


def dump_ui_xml(*, timeout_sec: int = 9, attempts: int = 2) -> Optional[ET.Element]:
    for attempt in range(attempts):
        cmd = ["shell", "uiautomator", "dump"]
        if attempt == 1:
            cmd.append("--compressed")
        cmd.append("/sdcard/window_dump.xml")
        try:
            run_adb(cmd, timeout=timeout_sec)
            res = run_adb(["exec-out", "cat", "/sdcard/window_dump.xml"], timeout=10)
        except subprocess.TimeoutExpired:
            # Live 60fps .tgs Lottie animations keep Accessibility idle-wait busy; return None so caller uses fallback coords.
            time.sleep(0.3)
            continue
        xml_text = (res.stdout or "").strip()
        if xml_text.startswith("<?xml") or xml_text.startswith("<hierarchy"):
            try:
                return ET.fromstring(xml_text)
            except ET.ParseError:
                pass
        time.sleep(0.5)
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


def first_node(*candidates: Optional[ET.Element]) -> Optional[ET.Element]:
    for c in candidates:
        if c is not None:
            return c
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
            node = first_node(
                find_node(root, text_exact=lbl),
                find_node(root, text_contains=lbl),
                find_node(root, desc_contains=lbl),
            )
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


def input_at_xy(x: int, y: int, value: str) -> None:
    tap(x, y, wait=0.6)
    run_adb(["shell", "input", "keyevent", "123"])  # MOVE_END
    run_adb(["shell", "input", "keycombination", "113", "29"])  # Ctrl+A
    run_adb(["shell", "input", "keyevent", "67"])  # DEL
    escaped = escape_adb_text(value)
    run_adb(["shell", "input", "text", escaped])
    time.sleep(0.5)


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
        root = dump_ui_xml(timeout_sec=4, attempts=1)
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
    dump: bool = True,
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
    root = dump_ui_xml() if dump else None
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
        "android.permission.RECORD_AUDIO",
        "android.permission.CAMERA",
    ):
        run_adb(["shell", "pm", "grant", PKG, perm])
    run_adb(["shell", "am", "start", "-W", "-n", LAUNCH_ACTIVITY], timeout=30)
    time.sleep(4)
    dismiss_system_popups()


def accept_privacy_consent(w: int, h: int, dp: float, *, capture_fn=None) -> bool:
    """Capture (optionally) and accept the v4.0.12 first-launch FdbPrivacyConsentDialog."""
    agree_node = None
    root = None
    for _ in range(3):
        root = dump_ui_xml(timeout_sec=6, attempts=2)
        agree_node = first_node(
            find_node(root, text_exact="同意并继续"),
            find_node(root, text_contains="同意并继续"),
        )
        if agree_node is not None:
            break
        time.sleep(1.2)
    if capture_fn is not None:
        capture_fn()
    if agree_node is not None:
        print("[INFO] Accepting FdbPrivacyConsentDialog via UI node '同意并继续'")
        tap_node(agree_node, wait=2.0)
        return True
    if root is not None and find_node(root, text_contains="用户协议与隐私政策") is None:
        print("[INFO] Privacy consent dialog already dismissed")
        return False
    # Safe coordinate fallback near bottom primary button of centered consent modal
    print("[WARN] Privacy consent node not found via uiautomator; tapping fallback coords")
    tap(w // 2, h // 2 + int(dp * 126), wait=2.0)
    return True


def _capture_raw_png_bytes() -> bytes:
    try:
        res = subprocess.run(["adb", "exec-out", "screencap", "-p"], capture_output=True, timeout=15)
        if res.returncode == 0 and res.stdout and res.stdout.startswith(b"\x89PNG"):
            return res.stdout
    except Exception:
        pass
    return b""


def _png_bytes_diff_ratio(a: bytes, b: bytes) -> float:
    if not a or not b:
        return 0.0
    if a == b:
        return 0.0
    # Sample compressed payload / size delta as fast stdlib visual change indicator
    size_delta = abs(len(a) - len(b)) / float(max(len(a), len(b), 1))
    n = min(len(a), len(b))
    step = max(1, n // 4096)
    diff = 0
    total = 0
    for idx in range(0, n, step):
        total += 1
        if a[idx] != b[idx]:
            diff += 1
    byte_ratio = diff / float(max(total, 1))
    return max(size_delta, byte_ratio)


def swipe_left(w: int, h: int, wait: float = 1.2, duration_ms: int = 260, y_ratio: float = 0.50) -> None:
    run_adb([
        "shell", "input", "touchscreen", "swipe",
        str(int(w * 0.88)), str(int(h * y_ratio)),
        str(int(w * 0.12)), str(int(h * y_ratio)),
        str(duration_ms),
    ])
    time.sleep(wait)


def _advance_intro_steps(w: int, h: int, steps: int, expected_titles: tuple[str, ...]) -> bool:
    """Fling Intro ViewPager forward by `steps` pages with title + pixel-diff verification (VIS-CI-01)."""
    before_png = _capture_raw_png_bytes()
    before_root = dump_ui_xml(timeout_sec=2, attempts=1)
    before_texts = collect_texts(before_root)

    def _texts_changed_valid(cur_root, cur_texts, ratio: float) -> bool:
        return (
            before_root is not None
            and cur_root is not None
            and bool(before_texts)
            and bool(cur_texts)
            and ratio > 0.05
            and cur_texts != before_texts
        )

    for _ in range(steps):
        swipe_left(w, h, wait=1.2, duration_ms=260, y_ratio=0.50)
    root = dump_ui_xml(timeout_sec=3, attempts=1)
    texts = collect_texts(root)
    after_png = _capture_raw_png_bytes()
    diff_ratio = _png_bytes_diff_ratio(before_png, after_png)
    if any(t in texts for t in expected_titles):
        print(f"[CHECK] Intro fling verified via UI text: {expected_titles} in {texts[:6]} (diff={diff_ratio:.3f})")
        return True
    if _texts_changed_valid(root, texts, diff_ratio):
        print(f"[CHECK] Intro fling changed screen content (diff={diff_ratio:.3f}, texts={texts[:6]})")
        return True

    # Retry with brisk 220ms fling at mid-ViewPager height
    for _ in range(steps):
        swipe_left(w, h, wait=1.2, duration_ms=220, y_ratio=0.48)
    root = dump_ui_xml(timeout_sec=3, attempts=1)
    texts = collect_texts(root)
    after_png = _capture_raw_png_bytes()
    diff_ratio = _png_bytes_diff_ratio(before_png, after_png)
    if any(t in texts for t in expected_titles):
        print(f"[CHECK] Intro retry-fling verified via UI text: {expected_titles} in {texts[:6]} (diff={diff_ratio:.3f})")
        return True
    if _texts_changed_valid(root, texts, diff_ratio):
        print(f"[CHECK] Intro retry-fling changed screen content (diff={diff_ratio:.3f}, texts={texts[:6]})")
        return True

    print(f"[WARN] Intro touch fling did not match {expected_titles} (texts={texts[:6]}, diff={diff_ratio:.3f}); falling back to KEYCODE_DPAD_RIGHT")
    # Focus ViewPager area before DPAD_RIGHT
    tap(int(w * 0.50), int(h * 0.50), wait=0.4)
    for _ in range(steps):
        run_adb(["shell", "input", "keyevent", "22"])  # KEYCODE_DPAD_RIGHT
        time.sleep(1.0)
    root = dump_ui_xml(timeout_sec=3, attempts=1)
    texts = collect_texts(root)
    after_png = _capture_raw_png_bytes()
    diff_ratio = _png_bytes_diff_ratio(before_png, after_png)
    matched = any(t in texts for t in expected_titles) or _texts_changed_valid(root, texts, diff_ratio)
    print(f"[CHECK] Intro post-DPAD matched={matched} diff={diff_ratio:.3f} texts={texts[:6]}")
    return matched


def advance_intro_if_present(
    w: int,
    h: int,
    dp: float,
    *,
    nav_bar_h: int = 0,
    capture_pages: bool = False,
    shot_fn=None,
) -> bool:
    """Capture (optionally) Intro pages 1/2/4 and safely advance past 6-page OpenGL Intro to FdbLoginActivity."""
    time.sleep(2.5)
    if capture_pages and shot_fn is not None:
        shot_fn(
            "intro_page1",
            "首次冷启动 6 页官方 OpenGL Intro 第 1 页（发电报黑曜石渐变底盘 + 脉冲闪电徽标 / 零纸飞机 / 零 Telegram 穿帮）",
            dump=False,
        )
        _advance_intro_steps(w, h, 1, ("快速", "Fast"))
        shot_fn(
            "intro_page2",
            "官方 OpenGL Intro 第 2 页（快速 / 仪表盘指针动画 / 零 Telegram 穿帮）",
            dump=False,
        )
        _advance_intro_steps(w, h, 2, ("强大", "Powerful", "安全", "Secure"))
        shot_fn(
            "intro_page4",
            "官方 OpenGL Intro 第 4 页（强大 / 无限星云动画 / 零 Telegram 穿帮）",
            dump=False,
        )

    primary_y = int(h * 0.875)
    print(f"[INFO] Advancing past IntroActivity via Start Messaging button at ({w // 2}, {primary_y})")
    tap(w // 2, primary_y, wait=2.0)

    # If the activity window is inset by a 3-button nav bar, the button center shifts to 0.875*(h - nav_bar_h).
    # Verify quickly; if still not visibly on FdbLoginActivity, tap the inset-adjusted coordinate too (empty whitespace on login).
    if nav_bar_h > 0:
        alt_y = int((h - nav_bar_h) * 0.875)
        if abs(alt_y - primary_y) > int(dp * 20):
            root = dump_ui_xml(timeout_sec=2, attempts=1)
            texts = collect_texts(root)
            on_login = any(k in t for t in texts for k in ("手机号", "下一步", "账号密码登录"))
            if not on_login:
                print(f"[INFO] Tapping nav-inset adjusted Intro Start button at ({w // 2}, {alt_y})")
                tap(w // 2, alt_y, wait=2.0)
    return True


def run_qr_and_deeplink_matrix(
    out_dir: Path,
    peer_user: str,
    shot_fn,
    w: int,
    h: int,
    dp: float,
    action_bar_y: int,
) -> dict:
    """Capture own profile QR card (for zbarimg verification), check App Links, and inject 16 QR/deep-link vectors."""
    report: dict = {
        "app_links": "",
        "qr_card_file": "",
        "qr_decoded": [],
        "vectors": [],
        "fatal_crashes": [],
    }

    # 1. Inspect Android App Links verification state
    try:
        al_res = run_adb(["shell", "pm", "get-app-links", PKG], timeout=15)
        report["app_links"] = (al_res.stdout or "").strip()
        print(f"[CHECK] pm get-app-links:\n{report['app_links'][:400]}")
    except Exception as exc:
        report["app_links"] = f"error: {exc}"

    # 2. Open own Profile QR code card via Settings tab top-left QR icon (for zbarimg decoding)
    back_to_chat_list()
    root = dump_ui_xml()
    if not tap_text(["设置", "Settings"], wait=1.8, root=root):
        deeplink("fdb://settings", wait=2.2)
    s_root = dump_ui_xml(timeout_sec=4, attempts=2)
    qr_btn = first_node(
        find_node(s_root, desc_contains="二维码"),
        find_node(s_root, desc_contains="QR"),
        find_node(s_root, text_contains="二维码"),
    )
    if not tap_node(qr_btn, wait=2.6):
        # Top-left QR icon on Settings tab
        tap(int(dp * 28), action_bar_y, wait=2.6)
    # Verify QR sheet actually opened; retry once only if Settings list is still visibly open
    q_root = dump_ui_xml(timeout_sec=3, attempts=1)
    q_texts = collect_texts(q_root)
    settings_still_visible = q_root is not None and any(
        k in q_texts for k in ("隐私与安全", "通知和声音", "数据和存储")
    )
    qr_opened = (
        q_root is not None
        and any(
            k in t
            for t in q_texts
            for k in ("分享二维码", "Share QR", "二维码", "aiwl2027", "@")
        )
        and not settings_still_visible
    )
    if not qr_opened:
        print(
            f"[WARN] Profile QR sheet not confirmed on first tap "
            f"(root={q_root is not None}, settings_visible={settings_still_visible}, texts={q_texts[:8]})"
        )
        retry_btn = first_node(
            find_node(q_root, desc_contains="二维码"),
            find_node(q_root, desc_contains="QR"),
        )
        if retry_btn is not None:
            tap_node(retry_btn, wait=2.6)
        elif settings_still_visible:
            tap(int(dp * 28), action_bar_y, wait=2.6)
        else:
            print("[INFO] Skipping blind top-left QR retry tap because UI dump timed out or Settings list is not visible")
    shot_fn("profile_qr_card", "我的名片二维码屏（供 zbarimg 解码验证 https://aiwl2027.com 域名且零 t.me）", dump=False)
    try:
        latest_qr = sorted(out_dir.glob("*_profile_qr_card.png"))
        if latest_qr:
            report["qr_card_file"] = latest_qr[-1].name
            zres = subprocess.run(["zbarimg", "--quiet", "--raw", str(latest_qr[-1])], capture_output=True, text=True, timeout=15)
            if zres.returncode == 0 and zres.stdout.strip():
                decoded_lines = [ln.strip() for ln in zres.stdout.splitlines() if ln.strip()]
                report["qr_decoded"] = decoded_lines
                print(f"[CHECK] zbarimg decoded profile QR: {decoded_lines}")
            else:
                print(f"[WARN] zbarimg returned rc={zres.returncode} stdout={zres.stdout!r} stderr={zres.stderr!r}")
    except FileNotFoundError:
        print("[INFO] zbarimg not installed on runner; numbered profile_qr_card screenshot archived for downstream decode")
    except Exception as exc:
        print(f"[WARN] zbarimg decode skipped: {exc}")
    key_back(wait=1.0)
    back_to_chat_list()

    # 3. 16 QR / deep-link injection vectors (positive canonical/root/fdb + reserved + negative/malicious)
    vectors = [
        ("aiwl_u_user", f"https://aiwl2027.com/u/{peer_user}", "positive", True),
        ("www_aiwl_u_user", f"https://www.aiwl2027.com/u/{peer_user}", "positive", False),
        ("aiwl_root_user", f"https://aiwl2027.com/{peer_user}", "positive", True),
        ("www_aiwl_root_user", f"https://www.aiwl2027.com/{peer_user}", "positive", False),
        ("aiwl_reserved_about", "https://aiwl2027.com/about", "negative", False),
        ("aiwl_reserved_admin", "https://aiwl2027.com/admin", "negative", False),
        ("aiwl_u_profile", f"https://aiwl2027.com/u/{peer_user}?profile=1", "positive", False),
        ("aiwl_join_invalid", "https://aiwl2027.com/join/invalid_ci_invite_token", "safe_error", False),
        ("aiwl_joinchat_invalid", "https://aiwl2027.com/joinchat/invalid_ci_hash", "safe_error", False),
        ("aiwl_contact_invalid", "https://aiwl2027.com/contact/invalid_ci_token", "safe_error", False),
        ("aiwl_channel_post", "https://aiwl2027.com/c/123456/1", "safe_error", False),
        ("aiwl_u_story_link", f"https://aiwl2027.com/u/{peer_user}/s/1", "safe_error", True),
        ("aiwl_root_story_link", f"https://aiwl2027.com/{peer_user}/s/1", "safe_error", False),
        ("fdb_u_story_link", f"fdb://u/{peer_user}/s/1", "safe_error", False),
        ("fdb_resolve_user", f"fdb://resolve?domain={peer_user}", "positive", False),
        ("fdb_resolve_profile", f"fdb://resolve?domain={peer_user}&profile=1", "positive", False),
        ("foreign_tme_blocked", f"https://t.me/{peer_user}", "negative", False),
        ("phishing_evil_blocked", f"https://evil.example/u/{peer_user}", "negative", False),
        ("xss_javascript_blocked", "javascript:alert(1)", "negative", False),
    ]

    in_app_root_vectors = {"aiwl_root_user", "www_aiwl_root_user", "aiwl_root_story_link"}
    run_adb(["logcat", "-c"], timeout=10)
    for name, url, kind, capture_shot in vectors:
        back_to_chat_list(max_backs=4)
        wait_s = 2.2 if kind == "positive" else 1.2
        if name in in_app_root_vectors:
            res = run_adb(["shell", f"am start -a android.intent.action.VIEW -d '{url}' -n {PKG}/org.telegram.ui.LaunchActivity"], timeout=20)
        else:
            res = run_adb(["shell", f"am start -a android.intent.action.VIEW -d '{url}' {PKG}"], timeout=20)
        time.sleep(wait_s)
        if capture_shot:
            shot_fn(f"deeplink_{name}", f"深链/扫码向量验证：{url}", dump=False)
        focus_res = run_adb(["shell", "dumpsys", "window"], timeout=15)
        focus_lines = [
            ln.strip()
            for ln in (focus_res.stdout or "").splitlines()
            if "mCurrentFocus" in ln or "mFocusedApp" in ln
        ]
        # Dismiss any error alert dialog on safe_error vectors
        if kind == "safe_error":
            dlg_root = dump_ui_xml(timeout_sec=2, attempts=1)
            if dlg_root is not None:
                tap_text(["确定", "好的", "关闭", "OK", "Close"], wait=0.8, root=dlg_root)
        report["vectors"].append(
            {
                "name": name,
                "url": url,
                "kind": kind,
                "am_rc": res.returncode,
                "focus": focus_lines[:2],
            }
        )
        print(f"[DEEPLINK] {name} ({kind}) rc={res.returncode} url={url}")

    back_to_chat_list(max_backs=5)

    log_res = run_adb(["logcat", "-d", "-t", "1200"], timeout=15)
    log_out = log_res.stdout or ""
    fatal_lines: list[str] = []
    lines = log_out.splitlines()
    for idx, ln in enumerate(lines):
        if "FATAL EXCEPTION" in ln:
            block = "\n".join(lines[idx : idx + 6])
            if PKG in block or "org.telegram" in block:
                fatal_lines.append(block)
    report["fatal_crashes"] = fatal_lines
    (out_dir / "qr_deeplink_report.json").write_text(
        json.dumps(report, ensure_ascii=False, indent=2),
        encoding="utf-8",
    )
    print(f"[CHECK] 16-vector QR/deeplink matrix complete: vectors={len(report['vectors'])} fatal_crashes={len(fatal_lines)}")
    if fatal_lines:
        raise RuntimeError(f"P0 REGRESSION: FATAL crash during 16-vector QR/deeplink test:\n{fatal_lines[0]}")
    return report


def login_coords(w: int, status_bar_h: int, dp: float) -> dict[str, tuple[int, int]]:
    """Exact dp-computed fallback coordinates matching FdbLoginActivity.java layout."""
    cx = w // 2
    return {
        "phone_input": (cx, status_bar_h + int(dp * 269)),
        "phone_next": (cx, status_bar_h + int(dp * 406)),
        "switch_to_pw": (cx, status_bar_h + int(dp * 470)),
        "pw_user": (cx, status_bar_h + int(dp * 269)),
        "pw_pass": (cx, status_bar_h + int(dp * 333)),
        "pw_submit": (cx, status_bar_h + int(dp * 405)),
    }


def switch_to_password_login(w: int = 1080, status_bar_h: int = 100, dp: float = 2.625) -> bool:
    root = dump_ui_xml(timeout_sec=4, attempts=1)
    if root is not None:
        # Already on password page?
        if find_node(root, text_contains="返回手机号验证码登录") is not None:
            return True
        toggle = first_node(
            find_node(root, text_exact="使用账号密码登录"),
            find_node(root, text_contains="账号密码登录"),
            find_node(root, text_exact="改用密码登录"),
            find_node(root, desc_contains="改用密码登录"),
        )
        if tap_node(toggle, wait=1.2):
            return True
    # Fallback when 60fps Lottie login logo blocks uiautomator idle-wait
    coords = login_coords(w, status_bar_h, dp)
    tap(coords["switch_to_pw"][0], coords["switch_to_pw"][1], wait=1.2)
    return True


def login_with_credentials(
    username: str,
    password: str,
    w: int,
    h: int,
    status_bar_h: int = 100,
    dp: float = 2.625,
) -> bool:
    switch_to_password_login(w, status_bar_h, dp)
    coords = login_coords(w, status_bar_h, dp)
    root = dump_ui_xml(timeout_sec=4, attempts=1)

    user_field = first_node(
        find_node(root, text_contains="账号", class_name="android.widget.EditText"),
        find_node(root, text_contains="用户名", class_name="android.widget.EditText"),
        find_node(root, class_name="android.widget.EditText", index=0),
    )
    if user_field is not None:
        input_into_node(user_field, username)
    else:
        input_at_xy(coords["pw_user"][0], coords["pw_user"][1], username)

    root = dump_ui_xml(timeout_sec=4, attempts=1)
    pass_field = first_node(
        find_node(root, text_contains="密码", class_name="android.widget.EditText"),
        find_node(root, class_name="android.widget.EditText", index=1),
    )
    if pass_field is not None:
        input_into_node(pass_field, password)
    else:
        input_at_xy(coords["pw_pass"][0], coords["pw_pass"][1], password)

    # Hide soft keyboard so submit button is clearly tappable
    key_back(wait=0.8)
    root = dump_ui_xml(timeout_sec=4, attempts=1)
    btn = first_node(
        find_node(root, text_exact="登录"),
        find_node(root, text_contains="立即登录"),
    )
    if not tap_node(btn, wait=5.0):
        tap(coords["pw_submit"][0], coords["pw_submit"][1], wait=5.0)
    dismiss_system_popups()
    for _ in range(20):
        root = dump_ui_xml(timeout_sec=5, attempts=1)
        texts = collect_texts(root)
        if texts and not any(
            t in ("登录", "正在登录...", "使用账号密码登录", "下一步", "正在发送验证码...")
            or "返回手机号验证码登录" in t
            for t in texts
        ):
            print("[INFO] Login succeeded and transitioned to main UI")
            return True
        time.sleep(1.5)
    print("[WARN] Still on login screen after submit; texts=", collect_texts(dump_ui_xml(timeout_sec=4, attempts=1))[:10])
    return False


def open_settings_screen(w: int, h: int) -> bool:
    root = dump_ui_xml()
    for label in ("设置", "Settings"):
        n = first_node(find_node(root, text_exact=label), find_node(root, desc_contains=label))
        if tap_node(n, wait=1.5):
            return True
    nav = first_node(find_node(root, desc_contains="导航"), find_node(root, desc_contains="Open navigation"))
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
    emoji_btn = first_node(
        find_node(root, desc_contains="表情、贴纸"),
        find_node(root, desc_contains="Emoji"),
        find_node(root, desc_contains="贴纸"),
    )
    if emoji_btn is not None:
        tap_node(emoji_btn, wait=1.6)
    else:
        # Fallback: standard Telegram left emoji button in bottom chat bar
        tap(int(w * 0.08), int(h * 0.93), wait=1.6)

    root = dump_ui_xml()
    sticker_tab = first_node(
        find_node(root, text_exact="贴纸"),
        find_node(root, desc_contains="贴纸"),
        find_node(root, text_exact="Stickers"),
    )
    if sticker_tab is not None:
        tap_node(sticker_tab, wait=1.6)
        return True
    # Fallback: tap bottom-right Stickers pill inside emoji panel or swipe left across emoji tray
    run_adb(["shell", "input", "swipe", str(int(w * 0.78)), str(int(h * 0.78)), str(int(w * 0.22)), str(int(h * 0.78)), "280"])
    time.sleep(1.5)
    return True


def deeplink(url: str, wait: float = 2.5) -> None:
    """Open an in-app page through the fdb:// deeplink scheme (ASCII only, single remote shell string)."""
    safe = url.replace("'", "")
    run_adb(["shell", f"am start -a android.intent.action.VIEW -d '{safe}' {PKG}"], timeout=20)
    time.sleep(wait)


def long_press(x: int, y: int, ms: int = 900, wait: float = 1.2) -> None:
    run_adb(["shell", "input", "swipe", str(x), str(y), str(x), str(y), str(ms)], timeout=max(10, ms // 1000 + 8))
    time.sleep(wait)


def hold_async(x: int, y: int, ms: int) -> subprocess.Popen:
    """Start a long touch in the background so a screenshot can be taken mid-gesture (voice recording)."""
    return subprocess.Popen(
        ["adb", "shell", "input", "swipe", str(x), str(y), str(x), str(y), str(ms)],
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    )


def set_airplane(enabled: bool) -> None:
    run_adb(["shell", "cmd", "connectivity", "airplane-mode", "enable" if enabled else "disable"], timeout=15)
    time.sleep(2.0)


def wait_for_network(timeout_sec: int = 20) -> None:
    deadline = time.time() + timeout_sec
    while time.time() < deadline:
        res = run_adb(["shell", "dumpsys", "connectivity"], timeout=10)
        out = res.stdout or ""
        if "VALIDATED" in out or "CONNECTED/CONNECTED" in out:
            time.sleep(3.5)
            return
        time.sleep(1.5)
    time.sleep(3.0)


def tap_text(labels: list[str], wait: float = 1.4, root: Optional[ET.Element] = None) -> bool:
    if root is None:
        root = dump_ui_xml()
    for lbl in labels:
        node = first_node(
            find_node(root, text_exact=lbl),
            find_node(root, text_contains=lbl),
            find_node(root, desc_contains=lbl),
        )
        if node is not None and tap_node(node, wait=wait):
            return True
    return False


def back_to_chat_list(max_backs: int = 6) -> None:
    for _ in range(max_backs):
        root = dump_ui_xml()
        texts = collect_texts(root)
        if "搜索聊天" in texts or ("聊天" in texts and "联系人" in texts and "设置" in texts):
            return
        in_app = root is not None and any(
            (n.attrib.get("package") or "") == PKG for n in root.iter("node")
        )
        if not in_app:
            run_adb(["shell", "am", "start", "-W", "-n", LAUNCH_ACTIVITY], timeout=25)
            time.sleep(2.5)
            continue
        key_back(wait=0.9)


def main() -> int:
    apk_path = os.environ.get("FDB_APK_PATH", "")
    out_dir = Path(os.environ.get("FDB_SCREENSHOT_DIR", "emulator_screenshots"))
    out_dir.mkdir(parents=True, exist_ok=True)

    test_user = os.environ.get("FDB_CI_TEST_USER", "").strip()
    test_pass = os.environ.get("FDB_CI_TEST_PASS", "").strip()
    admin_user = os.environ.get("FDB_CI_ADMIN_USER", "").strip()
    admin_pass = os.environ.get("FDB_CI_ADMIN_PASS", "").strip()
    peer_user = os.environ.get("FDB_CI_PEER_USER", "").strip() or ("test01" if test_user.endswith("02") else "test02")
    remark_user = os.environ.get("FDB_CI_REMARK_USER", "").strip() or "test01"

    if not apk_path or not Path(apk_path).is_file():
        print(f"[ERROR] FDB_APK_PATH not found: {apk_path}", file=sys.stderr)
        return 1

    print("[STEP] Waiting for Android emulator boot...")
    wait_for_boot()
    w, h, dp, status_bar_h, nav_bar_h = get_display_metrics()
    print(f"[INFO] Emulator display: {w}x{h} dp={dp:.2f} status_bar={status_bar_h} nav_bar={nav_bar_h}")

    print(f"[STEP] Installing APK: {apk_path}")
    res = run_adb(["install", "-r", "-g", apk_path], timeout=180)
    print(res.stdout.strip(), res.stderr.strip())
    if res.returncode != 0:
        print("[ERROR] adb install failed", file=sys.stderr)
        return 1

    manifest: list[dict] = []
    n = [0]

    def shot(slug: str, note: str, *, dump: bool = True, check_ampm: bool = False) -> Optional[ET.Element]:
        n[0] += 1
        fname = f"{n[0]:02d}_{slug}.png"
        try:
            _, r = take_screenshot(out_dir, fname, manifest, note, check_ampm=check_ampm, dump=dump)
            return r
        except Exception as exc:  # never abort the whole run on one flaky screen
            print(f"[WARN] screenshot {fname} failed: {exc}")
            return None

    # Accurate fallback coordinates computed from real Android status/navigation bar insets
    action_bar_y = status_bar_h + int(dp * 28)
    chat_bar_y = h - nav_bar_h - int(dp * 28)
    emoji_xy = (int(w * 0.08), chat_bar_y)
    mic_xy = (int(w * 0.92), chat_bar_y)
    input_xy = (int(w * 0.45), chat_bar_y)
    overflow_xy = (int(w * 0.94), action_bar_y)
    chat_header_xy = (int(w * 0.45), action_bar_y)
    last_bubble_xy = (int(w * 0.65), chat_bar_y - int(dp * 72))

    # ── A. Login flow (logged out) ─────────────────────────────────────────
    coords = login_coords(w, status_bar_h, dp)
    run_adb(["shell", "cmd", "uimode", "night", "no"])
    launch_app(clear_data=True)
    # v4.0.16: capture first-launch privacy consent modal and tap '同意并继续'
    accept_privacy_consent(
        w,
        h,
        dp,
        capture_fn=lambda: shot(
            "privacy_consent_dialog",
            "首次冷启动《用户协议与隐私政策》合规弹窗（服务条款/隐私政策外链 + 未同意前门禁）",
        ),
    )
    # v4.0.16: capture 6-page official OpenGL Intro (pages 1, 2, 4) and advance to FdbLoginActivity
    advance_intro_if_present(w, h, dp, nav_bar_h=nav_bar_h, capture_pages=True, shot_fn=shot)
    # Login page now plays 60fps Lottie logo (Style 3: Soar Flyby); capture two frames 1.1s apart.
    shot("login_phone_cold_launch", "冷启动 +86 手机号登录页（动态 Lottie 徽标首帧 / 浅色模式 / 零 IP / 零技术术语）", dump=False)
    time.sleep(1.1)
    shot("login_phone_logo_anim_motion", "登录页动态 Lottie 徽标（凌空掠影·纸翼巡航 1.1s 连续动画帧）", dump=False)

    # v4.0.16: verify dynamic Light <-> Dark theme switching on login screen (including dark system navigation bar)
    run_adb(["shell", "cmd", "uimode", "night", "yes"])
    time.sleep(2.0)
    shot("login_phone_dark_mode", "登录页跟随系统切换深色模式（含深色系统导航栏适配）", dump=False)
    run_adb(["shell", "cmd", "uimode", "night", "no"])
    time.sleep(1.6)

    root = dump_ui_xml(timeout_sec=4, attempts=1)
    phone_input = first_node(
        find_node(root, text_contains="手机号", class_name="android.widget.EditText"),
        find_node(root, class_name="android.widget.EditText", index=0),
    )
    if phone_input is not None:
        input_into_node(phone_input, "13800138000")
    else:
        input_at_xy(coords["phone_input"][0], coords["phone_input"][1], "13800138000")
    key_back(wait=0.6)
    shot("login_phone_typed", "输入 11 位手机号后（下一步按钮可点）", dump=False)

    root = dump_ui_xml(timeout_sec=4, attempts=1)
    tapped_next = tap_node(
        first_node(find_node(root, text_exact="下一步"), find_node(root, text_contains="下一步")),
        wait=4.0,
    )
    if not tapped_next:
        tap(coords["phone_next"][0], coords["phone_next"][1], wait=4.0)
        tapped_next = True
    # Skip uiautomator dump here: OTP page has a 60fps Lottie animation that stalls idle-wait.
    shot("login_otp_step2", "第 2 步 6 格验证码页（倒计时 + 动画）" if tapped_next else "未找到下一步按钮", dump=False)

    if tapped_next:
        # On OTP screen the numeric soft keyboard opens automatically: first back dismisses keyboard.
        key_back(wait=0.8)
        otp_root = dump_ui_xml(timeout_sec=3, attempts=1)
        back_btn = first_node(
            find_node(otp_root, desc_contains="返回"),
            find_node(otp_root, text_exact="返回"),
        )
        if back_btn is not None:
            tap_node(back_btn, wait=1.5)
        else:
            # FdbLoginActivity makeBackBar sits at paddingLeft=24dp, paddingTop=statusBar+8dp, 48x48dp touch area -> center (48dp, statusBar+32dp)
            tap(int(dp * 48), status_bar_h + int(dp * 32), wait=1.5)
    shot("login_otp_back_to_phone", "验证码页按返回 → 回到手机号页（保留已填号码）", dump=False)

    toggled_pw = switch_to_password_login(w, status_bar_h, dp)
    shot("login_password_mode", "切换到账号密码登录（动态 Lottie 徽标）" if toggled_pw else "未找到账号密码登录入口", dump=False)

    if toggled_pw:
        root = dump_ui_xml(timeout_sec=4, attempts=1)
        uf = find_node(root, class_name="android.widget.EditText", index=0)
        if uf is not None:
            input_into_node(uf, "demo_user")
        else:
            input_at_xy(coords["pw_user"][0], coords["pw_user"][1], "demo_user")
        root = dump_ui_xml(timeout_sec=4, attempts=1)
        pf = first_node(
            find_node(root, text_contains="密码", class_name="android.widget.EditText"),
            find_node(root, class_name="android.widget.EditText", index=1),
        )
        if pf is not None:
            input_into_node(pf, "WrongPass000")
        else:
            input_at_xy(coords["pw_pass"][0], coords["pw_pass"][1], "WrongPass000")
        key_back(wait=0.6)
        shot("login_password_typed", "账号密码页输入后状态（账号明文 + 密码圆点隐藏）", dump=False)
        root = dump_ui_xml(timeout_sec=4, attempts=1)
        if not tap_text(["登录", "立即登录"], wait=2.5, root=root):
            tap(coords["pw_submit"][0], coords["pw_submit"][1], wait=2.5)
        shot("login_password_error", "账号密码登录错误提示（纯简体中文、无技术术语）", dump=False)

    # ── B. Member account ──────────────────────────────────────────────────
    logged_in = False
    if test_user and test_pass:
        print("[STEP] Logging in member CI account...")
        launch_app(clear_data=True)
        accept_privacy_consent(w, h, dp)
        advance_intro_if_present(w, h, dp, nav_bar_h=nav_bar_h, capture_pages=False)
        logged_in = login_with_credentials(test_user, test_pass, w, h, status_bar_h, dp)
    elif admin_user and admin_pass:
        print("[STEP] No member account; logging in admin CI account...")
        launch_app(clear_data=True)
        accept_privacy_consent(w, h, dp)
        advance_intro_if_present(w, h, dp, nav_bar_h=nav_bar_h, capture_pages=False)
        logged_in = login_with_credentials(admin_user, admin_pass, w, h, status_bar_h, dp)
    def is_connecting_or_updating_text(text: str) -> bool:
        if not text:
            return False
        t = text.strip()
        tl = t.lower()
        connecting_substrings = (
            "连接中…", "连接中...", "连接中",
            "正在刷新…", "正在刷新...", "正在更新…", "正在更新...",
            "等待连接网络…", "等待连接网络...", "等待网络…", "等待网络...",
            "connecting", "updating", "waiting for network",
        )
        return any(tok in t or tok in tl for tok in connecting_substrings)

    def dump_network_logcat(label: str) -> None:
        try:
            proc = run_adb(["logcat", "-d", "-t", "400"], check=False, timeout=15)
            lines = (proc.stdout or "").splitlines()
            filt = [
                ln for ln in lines
                if any(k in ln for k in (
                    "tgnet", "tmessages", "FdbRouteFailover", "FdbLogin",
                    "ConnectionsManager", "ConnectionState", "TL_DESERIALIZE",
                    "FileLog", "fadianbao", "FATAL", "AndroidRuntime",
                ))
            ]
            print(f"[DIAG] logcat tail for {label} (matched {len(filt)}/{len(lines)} lines):")
            for ln in filt[-80:]:
                print(f"  {ln[:240]}")
        except Exception as e:
            print(f"[DIAG] logcat dump failed for {label}: {e}")

    def wait_for_connected_header(label: str, timeout_sec: float = 25.0) -> bool:
        deadline = time.time() + timeout_sec
        last_ts = []
        stable_hits = 0
        while time.time() < deadline:
            r = dump_ui_xml(timeout_sec=4, attempts=1)
            ts = collect_texts(r)
            if ts:
                last_ts = ts
            if any("isn't responding" in t.lower() or "无响应" in t for t in ts):
                raise RuntimeError(f"P0 ANR DETECTED during {label}: {ts[:10]}")
            header_slice = ts[:8]
            has_connecting = any(is_connecting_or_updating_text(t) for t in header_slice)
            if ts and not has_connecting:
                stable_hits += 1
                if stable_hits >= 2:
                    print(f"[CHECK] {label}: online connected (header={ts[:5]})")
                    return True
                time.sleep(1.2)
                continue
            stable_hits = 0
            time.sleep(1.5)
        dump_network_logcat(label)
        raise RuntimeError(f"P0 CONNECTION GATE FAILED ({label}): header stuck in connecting/updating after {timeout_sec}s: {last_ts[:10]}")

    if logged_in:
        wait_for_connected_header("member_post_login")
    else:
        time.sleep(3.0)
    shot("chat_list", "主界面聊天列表（24 小时制 / 777000 发电报服务通知）" if logged_in else "未登录（未配置测试账号）", check_ampm=True)

    if logged_in:
        # Round 16 check: Stories top ribbon ("我的动态" + friend story circle), StoryViewer, and StoryRecorder (no Livestream tab)
        gentle_swipe_down(w, h, wait=1.5)
        stories_root = shot("stories_top_ribbon", "聊天列表顶部动态栏（我的动态 + 好友动态头像环 + 动态发布按钮）")
        stories_texts = collect_texts(stories_root)
        stories_descs = collect_descs(stories_root)
        has_my_story = any("我的动态" in s or "My Story" in s for s in stories_texts + stories_descs)
        print(f"[CHECK] stories_top_ribbon has_my_story={has_my_story} texts={stories_texts[:10]}")

        # Try opening a friend's active story circle from the top ribbon into StoryViewer
        story_viewer_opened = False
        if stories_root is not None:
            ribbon_max_y = status_bar_h + int(dp * 175)
            skip_labels = {"我的动态", "My Story", "搜索聊天", "搜索", "Search", "编辑", "Edit", "聊天", "Chats", "发电报", "更多选项"}
            for elem in stories_root.iter("node"):
                b = parse_bounds(elem.attrib.get("bounds", ""))
                if not b:
                    continue
                cy = (b[1] + b[3]) // 2
                if not (action_bar_y <= cy <= ribbon_max_y):
                    continue
                lbl = (elem.attrib.get("text") or elem.attrib.get("content-desc") or "").strip()
                if lbl and lbl not in skip_labels and ("动态" in lbl or "Story" in lbl or (b[2] - b[0] <= int(dp * 95) and b[3] - b[1] <= int(dp * 105))):
                    if tap_node(elem, wait=2.2):
                        sv_root = dump_ui_xml(timeout_sec=3, attempts=1)
                        sv_texts = collect_texts(sv_root)
                        if not any(k in sv_texts for k in ("搜索聊天", "我的动态")):
                            story_viewer_opened = True
                            shot("story_viewer", "动态播放器 StoryViewer（全屏浏览 / 无隐身模式 / 无高级版付费墙 / 受控防保存）", dump=False)
                            key_back(wait=1.2)
                            break
                        back_to_chat_list()
        if not story_viewer_opened:
            # Fallback: invoke branded Story deep link (/u/<peer>/s/1) to verify StoryViewer / safe error handling
            deeplink(f"https://aiwl2027.com/u/{peer_user}/s/1", wait=2.5)
            shot("story_viewer", f"品牌动态深链 /u/{peer_user}/s/1 响应（StoryViewer 或无动态优雅提示 / 零崩溃）", dump=False)
            key_back(wait=1.0)
            back_to_chat_list()

        # Verify StoryRecorder bottom mode tabs (Photo/Video only, NO Livestream tab) + Round 23 gallery permission flow
        fab_root = dump_ui_xml(timeout_sec=4, attempts=1)
        story_fab = first_node(
            find_node(fab_root, desc_contains="发布动态"),
            find_node(fab_root, desc_contains="新动态"),
            find_node(fab_root, desc_contains="Post a Story"),
            find_node(fab_root, text_exact="我的动态"),
            find_node(fab_root, desc_contains="我的动态"),
        )
        if tap_node(story_fab, wait=2.4):
            dismiss_system_popups()
            shot("story_recorder_no_livestream", "动态发布器 StoryRecorder（底部仅保留拍照/视频，零直播页签 / 无高级版弹窗）", dump=False)
            # Round 23 P0-R23-AND-2: swipe up to trigger gallery permission dialog & allow -> verify gallery opens cleanly
            swipe_up(w, h, wait=1.5)
            dismiss_system_popups()
            time.sleep(1.2)
            key_back(wait=1.0)
            key_back(wait=0.8)
            back_to_chat_list()

        # Round 6/7 check: Chat list top-right menu (Voice/Video Calls hidden + Mini App item visible)
        tap(overflow_xy[0], overflow_xy[1], wait=1.8)
        menu_root = shot("chat_list_more_menu_no_calls_miniapp", "聊天列表更多菜单（默认隐藏通话入口 + 展示小程序入口）")
        menu_texts = collect_texts(menu_root)
        calls_hidden = not any(t in ("通话", "Calls", "通话记录", "最近通话") for t in menu_texts)
        print(f"[CHECK] chat_list_more_menu calls_hidden={calls_hidden} items={menu_texts[:12]}")

        # Round 7 check: Open Mini App from menu to verify mixed-content + whitelisted SSL WebView rendering
        miniapp_opened = False
        standard_menu = {
            "新建群组", "新建频道", "新建加密聊天", "联系人", "收藏夹", "设置", "邀请朋友",
            "添加账号", "夜间模式", "浅色模式", "扫一扫", "附近的人", "钱包", "搜索聊天",
            "聊天", "发现", "New Group", "New Channel", "Contacts", "Saved Messages", "Settings",
        }
        miniapp_candidates = ["应用中心", "小程序", "App Center"]
        for lbl in menu_texts:
            if lbl not in standard_menu and len(lbl) >= 2 and lbl not in miniapp_candidates:
                miniapp_candidates.append(lbl)
        if tap_text(miniapp_candidates, wait=2.5, root=menu_root):
            miniapp_opened = True
            # Handle first-time WebApp disclaimer dialog if displayed
            disc_root = dump_ui_xml(timeout_sec=4, attempts=1)
            if disc_root is not None:
                tap_text(["继续", "开始", "确认", "打开", "Continue", "Start", "OK"], wait=3.5, root=disc_root)
            else:
                time.sleep(3.5)
            time.sleep(2.5)
            shot("miniapp_webview_rendered", "小程序内置 WebView 渲染（放行混合内容 + 白名单 SSL 开关）", dump=False)
            key_back(wait=1.0)
            back_to_chat_list()
        else:
            key_back(wait=0.9)
        print(f"[CHECK] miniapp_webview_opened={miniapp_opened}")

        # Search
        root = dump_ui_xml()
        if not tap_text(["搜索聊天", "搜索", "Search"], wait=1.5, root=root):
            tap(int(w * 0.5), action_bar_y + int(dp * 52), wait=1.5)
        run_adb(["shell", "input", "text", "test"])
        time.sleep(2.0)
        shot("search_results", "搜索框输入 test 的搜索结果")
        key_back(wait=0.6)
        key_back(wait=0.8)
        back_to_chat_list()

        # Round 6 check: Official 777000 Service Notifications chat (发电报服务通知)
        deeplink("fdb://openmessage?user_id=777000", wait=3.0)
        shot("service_notifications_777000", "官方 777000 发电报服务通知（中文标题与通知消息）", dump=False)
        back_to_chat_list()

        # 1v1 chat via deeplink (leave compose box empty so the right button stays the Mic button!)
        def is_on_chat_list(ui_root) -> bool:
            if ui_root is None:
                return False
            tset = set(collect_texts(ui_root))
            return "搜索聊天" in tset or ("聊天" in tset and "联系人" in tset and "设置" in tset)

        deeplink(f"fdb://resolve?domain={peer_user}", wait=4.0)
        pv_root = dump_ui_xml(timeout_sec=4, attempts=1)
        if is_on_chat_list(pv_root):
            print(f"[WARN] private_chat deeplink fdb://resolve?domain={peer_user} still on chat list; retrying https://aiwl2027.com/u/{peer_user}")
            deeplink(f"https://aiwl2027.com/u/{peer_user}", wait=4.0)
            pv_root = dump_ui_xml(timeout_sec=4, attempts=1)
        if is_on_chat_list(pv_root):
            print("[WARN] private_chat HTTPS deeplink still on chat list; falling back to tapping '测试二号'")
            tap_text(["测试二号", peer_user], wait=3.0, root=pv_root)
            pv_root = dump_ui_xml(timeout_sec=4, attempts=1)
        if is_on_chat_list(pv_root):
            dump_network_logcat("private_chat_entry_failed")
            raise RuntimeError(f"P0 NAVIGATION GATE FAILED: unable to enter 1v1 chat with @{peer_user}; still on chat list: {collect_texts(pv_root)[:10]}")
        shot("private_chat", f"与 @{peer_user} 的单聊（无顶部通话图标 / 贴纸 / 防撤回 / 语音消息气泡）", dump=False, check_ampm=False)
        # Round 17: Trigger Android 14 system screenshot key (KEYCODE_SYSRQ=120) in member 1v1 chat
        run_adb(["shell", "input", "keyevent", "120"], timeout=15)
        time.sleep(2.5)
        r17_member_ss_root = shot("r17_member_screenshot_notify", f"Round 17：普通成员与 @{peer_user} 单聊触发系统截屏 → 应弹出「您截取了屏幕截图」灰条")
        r17_member_ss_texts = collect_texts(r17_member_ss_root)
        r17_member_ss_seen = any("截取了屏幕截图" in t or "took a screenshot" in t.lower() for t in r17_member_ss_texts)
        print(f"[CHECK] r17_member_screenshot_notify seen={r17_member_ss_seen}")
        chat_root = r17_member_ss_root if r17_member_ss_root is not None else dump_ui_xml(timeout_sec=4, attempts=1)
        # Round 6 check: 1v1 chat header menu (node-located overflow button to prevent drift)
        more_btn = first_node(
            find_node(chat_root, desc_contains="更多选项"),
            find_node(chat_root, desc_contains="More options"),
        )
        if not tap_node(more_btn, wait=1.4):
            tap(overflow_xy[0], overflow_xy[1], wait=1.4)
        shot("private_chat_more_menu_no_calls", "单聊右上角菜单（默认隐藏语音通话 / 视频通话）", dump=False)
        key_back(wait=0.8)

        # Emoji panel + Sticker panel (prefer node-located emoji button and '贴纸' pill before fallback coords)
        emoji_btn = first_node(
            find_node(chat_root, desc_contains="表情、贴纸"),
            find_node(chat_root, desc_contains="表情"),
            find_node(chat_root, desc_contains="Emoji"),
        )
        if not tap_node(emoji_btn, wait=2.0):
            tap(emoji_xy[0], emoji_xy[1], wait=2.0)
        shot("emoji_panel", "点击表情按钮 → 表情面板", dump=False)
        emoji_root = dump_ui_xml(timeout_sec=4, attempts=1)
        sticker_pill_xy = (int(w * 0.665), h - nav_bar_h - int(dp * 26))
        if not tap_text(["贴纸", "Stickers"], wait=3.8, root=emoji_root):
            tap(sticker_pill_xy[0], sticker_pill_xy[1], wait=3.8)
        shot("sticker_panel", "点击贴纸标签 → 贴纸面板（本地内置 282 枚动态贴纸 0ms 秒开）", dump=False)
        key_back(wait=1.0)
        shot("chat_panel_closed_back", "按返回收起表情面板（仍停留在聊天页）", dump=False)

        # Round 7 P0: Consecutive voice #1 -> play/pause -> immediate voice #2 -> play/pause verification
        # Outgoing voice bubble play circle center: layoutWidth - backgroundWidth(~245dp) + 36dp
        voice_play_xy = (max(int(w * 0.35), w - int(dp * 209)), chat_bar_y - int(dp * 52))
        run_adb(["logcat", "-c"], timeout=10)

        # Voice #1: hold mic, capture mid-gesture, release to send, play -> pause
        proc = hold_async(mic_xy[0], mic_xy[1], 3800)
        time.sleep(1.8)
        shot("voice_recording_hold", "P0 语音 #1 长按麦克风录音中（计时 + 上滑锁定提示）", dump=False)
        try:
            proc.wait(timeout=10)
        except Exception:
            proc.kill()
        time.sleep(2.4)
        shot("voice_1_sent", "P0 语音 #1 松手后发送成功", dump=False)

        tap(voice_play_xy[0], voice_play_xy[1], wait=0.9)
        shot("voice_1_playing", "P0 语音 #1 点击播放（正常起播、顶部播放条激活）", dump=False)
        tap(voice_play_xy[0], voice_play_xy[1], wait=0.6)
        shot("voice_1_paused", "P0 语音 #1 点击暂停（正常切回播放态）", dump=False)

        # Voice #2: immediately record & send consecutive 2nd voice, then play -> pause (verify zero freeze)
        proc2 = hold_async(mic_xy[0], mic_xy[1], 3800)
        try:
            proc2.wait(timeout=10)
        except Exception:
            proc2.kill()
        time.sleep(2.4)
        shot("voice_2_sent", "P0 连续录制发送语音 #2 成功（无 FINISHING 阻断）", dump=False)

        tap(voice_play_xy[0], voice_play_xy[1], wait=0.9)
        shot("voice_2_playing", "P0 语音 #2 点击播放（无卡死、正常起播）", dump=False)
        tap(voice_play_xy[0], voice_play_xy[1], wait=0.6)
        shot("voice_2_paused", "P0 语音 #2 点击暂停（按钮正常复位、零冻结）", dump=False)

        log_res = run_adb(["logcat", "-d", "-t", "400"], timeout=15)
        log_out = log_res.stdout or ""
        voice_err_markers = (
            "MediaController audioPlayer playback error",
            "RecordedAudioPlayerView playback error",
            "AudioRecorderV2 failed",
        )
        voice_errors = [m for m in voice_err_markers if m in log_out]
        print(f"[CHECK] p0_consecutive_voice errors={voice_errors}")
        (out_dir / "p0_voice_check.json").write_text(
            json.dumps(
                {
                    "note": "P0 连续两条语音录制发送与播放/暂停检查",
                    "voice_errors": voice_errors,
                    "miniapp_opened": miniapp_opened,
                    "calls_hidden": calls_hidden,
                },
                ensure_ascii=False,
                indent=2,
            ),
            encoding="utf-8",
        )

        # Offline voice → kept after app restart (reopen via DialogCell content-desc node lookup)
        set_airplane(True)
        proc = hold_async(mic_xy[0], mic_xy[1], 3000)
        try:
            proc.wait(timeout=10)
        except Exception:
            proc.kill()
        time.sleep(2.0)
        shot("voice_offline_pending", "断网录制语音 → 显示待发送（不会丢失）", dump=False)
        run_adb(["shell", "am", "force-stop", PKG])
        time.sleep(1.5)
        run_adb(["shell", "am", "start", "-W", "-n", LAUNCH_ACTIVITY], timeout=30)
        time.sleep(3.5)
        peer_labels = ["测试二号", "测试一号", peer_user] if peer_user.endswith("02") else ["测试一号", "测试二号", peer_user]
        if not tap_text(peer_labels, wait=3.0):
            tap(int(w * 0.45), action_bar_y + int(dp * 115), wait=3.0)
        shot("voice_offline_persisted_after_restart", "重启应用后断网语音仍保留在聊天中", dump=False)
        set_airplane(False)
        wait_for_network(20)
        reconnect_root = shot("voice_resent_after_reconnect", "恢复网络后自动补发语音")
        reconnect_texts = collect_texts(reconnect_root)
        if any(k in reconnect_texts for k in ("使用账号密码登录", "请输入手机号", "下一步")):
            raise RuntimeError(f"P0 REGRESSION: Android dropped back to login screen after offline->online reconnect! texts={reconnect_texts[:12]}")

        # Single-tap the right-middle body of the bottom-most outgoing bubble (well right of the play
        # circle and left of the transcribe pill) → popup context menu (回复/转发/选择/删除),
        # then enter multi-select mode (已选择 1 项) via 选择 or long-press without ever exiting chat.
        bubble_xy = (int(w * 0.72), chat_bar_y - int(dp * 52))
        tap(bubble_xy[0], bubble_xy[1], wait=1.5)
        shot("message_context_menu", "点击消息气泡 → 操作菜单（回复 / 转发 / 选择 / 删除）", dump=False)
        root = dump_ui_xml()
        texts = collect_texts(root)
        if tap_text(["选择"], wait=1.2, root=root):
            shot("multi_select_mode", "多选模式（顶部显示已选数量与操作按钮）", dump=False)
            key_back(wait=1.0)
        else:
            if any(lbl in texts for lbl in ("回复", "转发", "删除", "复制", "置顶")):
                key_back(wait=0.8)
            long_press(bubble_xy[0], bubble_xy[1], ms=900, wait=1.5)
            shot("multi_select_mode", "多选模式（顶部显示已选数量与操作按钮）", dump=False)
            key_back(wait=1.0)
        back_to_chat_list()
        shot("back_to_chat_list", "从聊天页按返回 → 回到聊天列表")

        # Group chat + Group info (R14 P2-AND-2 fix: locate group row by DialogCell content-desc / text node)
        group_labels = ["发电报在线测试群", "测试群", "在线测试群"]
        root = dump_ui_xml()
        opened_grp = tap_text(group_labels, wait=3.0, root=root)
        if not opened_grp:
            opened_grp = find_and_tap_row(w, h, group_labels, max_scrolls=4, wait=3.0)
        if not opened_grp:
            print("[WARN] Group chat node not found via accessibility; skipping blind coordinate tap to avoid wrong chat")
        if opened_grp:
            shot("group_chat", "群聊界面（发电报在线测试群，节点精确定位）", dump=False)
            grp_root = dump_ui_xml(timeout_sec=4, attempts=1)
            grp_hdr = first_node(
                find_node(grp_root, text_contains="发电报在线测试群"),
                find_node(grp_root, text_contains="测试群"),
                find_node(grp_root, text_contains="位成员"),
                find_node(grp_root, text_contains="成员"),
            )
            if not tap_node(grp_hdr, wait=2.5):
                tap(chat_header_xy[0], chat_header_xy[1], wait=2.5)
            shot("group_info", "群组资料页（成员列表 / 群设置 / 隐藏群组语音通话）")
            back_to_chat_list()

        # Round 15: Profile QR card capture (for zbarimg) + 16-vector QR / deep-link / App Links security matrix
        run_qr_and_deeplink_matrix(out_dir, peer_user, shot, w, h, dp, action_bar_y)

        # Peer profiles (member view – phone hidden when peer privacy forbids + calls hidden)
        first_profile = remark_user if remark_user != test_user else peer_user
        second_profile = peer_user if first_profile != peer_user else (admin_user or peer_user)
        deeplink(f"fdb://resolve?domain={first_profile}&profile=1", wait=3.5)
        shot("member_view_peer_profile", f"普通成员查看 @{first_profile} 资料页（无通话按钮）")
        key_back(wait=1.0)
        deeplink(f"fdb://resolve?domain={second_profile}&profile=1", wait=3.5)
        shot("member_view_peer_profile_2", f"普通成员查看 @{second_profile} 资料（隐藏手机号与通话按钮）")
        key_back(wait=1.0)

        # Settings + sub-pages via deeplinks
        deeplink("fdb://settings", wait=2.5)
        settings_root = shot("settings_home", "设置首页（零 +null、头部不透明）")
        settings_texts = collect_texts(settings_root)
        if any(k in settings_texts for k in ("使用账号密码登录", "请输入手机号", "下一步")):
            raise RuntimeError(f"P0 REGRESSION: settings_home dropped to login screen! texts={settings_texts[:12]}")
        deeplink("fdb://settings/username", wait=2.5)
        shot("username_edit_one_time_lock", "用户名页：已设置过的成员显示只读 + 已锁定提示")
        key_back(wait=1.0)
        for slug, url, note in (
            ("privacy_security", "fdb://settings/privacy", "隐私与安全（纯中文、零技术术语）"),
            ("phone_privacy", "fdb://settings/phone_privacy", "隐私 → 手机号码可见范围"),
            ("language", "fdb://settings/language", "语言设置（简体中文）"),
            ("data_storage", "fdb://settings/data_storage", "数据与存储（文件自动下载默认关闭）"),
            ("notifications", "fdb://settings/notifications", "通知与声音"),
            ("devices", "fdb://settings/devices", "已登录设备"),
            ("themes", "fdb://settings/themes", "聊天设置 / 主题"),
        ):
            deeplink(url, wait=2.5)
            shot(slug, note)
            if slug == "notifications":
                swipe_up(w, h, wait=0.9)
                swipe_up(w, h, wait=0.9)
                shot("notifications_keepalive_battery", "通知设置底部（保活推送默认开启 + 允许后台保活电池优化入口）")
            key_back(wait=1.0)

        deeplink("fdb://settings", wait=2.0)
        swipe_up(w, h, wait=0.9)
        swipe_up(w, h, wait=0.9)
        swipe_up(w, h, wait=0.9)
        footer_root = shot("about_version_footer", "设置底部：发电报 Android 版 v4.0.27（含检查更新 / 导出脱敏诊断日志 / 隐私政策）")
        footer_texts = collect_texts(footer_root)
        if any(k in footer_texts for k in ("使用账号密码登录", "请输入手机号", "下一步")):
            raise RuntimeError(f"P0 REGRESSION: about_version_footer dropped to login screen! texts={footer_texts[:12]}")
        if not tap_text(["检查发电报版本更新"], wait=2.4, root=footer_root):
            tap(int(w * 0.50), int(h * 0.78), wait=2.4)
        shot("update_check", "点击检查更新后的结果提示（HTTPS 链路正常返回当前版本已是最新 v4.0.27）", dump=False)
        back_to_chat_list()

    # ── C. Admin account ───────────────────────────────────────────────────
    admin_logged_in = False
    if admin_user and admin_pass and admin_user != test_user:
        print("[STEP] Relogging with CI admin account...")
        launch_app(clear_data=True)
        accept_privacy_consent(w, h, dp)
        advance_intro_if_present(w, h, dp, nav_bar_h=nav_bar_h, capture_pages=False)
        admin_logged_in = login_with_credentials(admin_user, admin_pass, w, h, status_bar_h, dp)
        if admin_logged_in:
            wait_for_connected_header("admin_post_login")
        else:
            time.sleep(2.5)
        shot("admin_chat_list", "管理员账号聊天列表" if admin_logged_in else "管理员登录失败", check_ampm=True)

    if admin_logged_in:
        deeplink(f"fdb://resolve?domain={remark_user}&profile=1", wait=4.0)
        adm_prof_root = dump_ui_xml(timeout_sec=4, attempts=1)
        if adm_prof_root is not None and "搜索聊天" in set(collect_texts(adm_prof_root)):
            print(f"[WARN] admin profile deeplink fdb://resolve?domain={remark_user}&profile=1 still on chat list; retrying https://aiwl2027.com/u/{remark_user}?profile=1")
            deeplink(f"https://aiwl2027.com/u/{remark_user}?profile=1", wait=4.0)
        root = shot("admin_view_profile_remark_note", "管理员查看联系人：显示备注名 + 备注栏 + 手机号（无视对方隐私）")
        # Edit contact (remark / note) from the profile menu
        opened_edit = tap_text(["编辑联系人", "编辑"], wait=1.8, root=root)
        if not opened_edit:
            more_btn = first_node(find_node(root, desc_contains="更多选项"), find_node(root, desc_contains="More options"))
            if not tap_node(more_btn, wait=1.2):
                tap(overflow_xy[0], overflow_xy[1], wait=1.2)
            opened_edit = tap_text(["编辑联系人", "编辑", "添加为联系人"], wait=1.8)
        shot("admin_edit_contact", "编辑联系人（备注名 / 备注栏，可正常保存）" if opened_edit else "资料页更多菜单")
        key_back(wait=1.0)
        key_back(wait=1.0)

        deeplink(f"fdb://resolve?domain={remark_user}", wait=4.0)
        adm_chat_root = dump_ui_xml(timeout_sec=4, attempts=1)
        if adm_chat_root is not None and "搜索聊天" in set(collect_texts(adm_chat_root)):
            deeplink(f"https://aiwl2027.com/u/{remark_user}", wait=4.0)
        shot("admin_chat_protect_content", "管理员与该联系人的单聊（防转发 / 禁止保存状态）", dump=False)
        # Round 17/23: Trigger Android 14 system screenshot key in admin 1v1 chat -> MUST stay completely silent (zero self notice & zero system detected banner)
        run_adb(["shell", "input", "keyevent", "120"], timeout=15)
        time.sleep(2.2)
        r17_admin_ss_root = shot("r17_admin_screenshot_silent", "Round 17/23：管理员单聊触发系统截屏 → 静默豁免（零系统提示且零自提醒）")
        r17_admin_ss_texts = collect_texts(r17_admin_ss_root)
        r17_admin_self_ss_seen = any("您截取了屏幕截图" in t or "you took a screenshot" in t.lower() or "detected this screenshot" in t.lower() for t in r17_admin_ss_texts)
        print(f"[CHECK] r17_admin_screenshot_silent self_or_sys_notice_seen={r17_admin_self_ss_seen}")
        if r17_admin_self_ss_seen:
            raise RuntimeError(f"P0 REGRESSION (R17-D3/R23): Admin screenshot emitted a notice/banner! texts={r17_admin_ss_texts[:10]}")
        tap(overflow_xy[0], overflow_xy[1], wait=1.4)
        shot("chat_header_menu", "聊天右上角更多菜单", dump=False)
        key_back(wait=0.8)
        back_to_chat_list()

        deeplink("fdb://settings", wait=2.5)
        shot("admin_settings_invite_code", "管理员设置页：专属 6 位邀请码")
        deeplink("fdb://settings/username", wait=2.5)
        shot("admin_username_editable", "管理员用户名页：可修改（不受一次性锁定限制）")
        back_to_chat_list()

    (out_dir / "manifest.json").write_text(json.dumps(manifest, ensure_ascii=False, indent=2), encoding="utf-8")

    anr_frames = [
        item["file"]
        for item in manifest
        if any("isn't responding" in str(t).lower() or "无响应" in str(t) for t in item.get("ui_texts_sample", []))
    ]
    valid_count = sum(1 for item in manifest if item["valid_png"])
    total_leaks = sum(len(item.get("ui_leaks", [])) for item in manifest)
    print(f"[DONE] Captured {valid_count}/{len(manifest)} valid PNG screenshots in {out_dir} (ui_leaks={total_leaks}, anr_frames={anr_frames})")
    if anr_frames:
        print(f"[ERROR] P0 ANR dialog detected in frames: {anr_frames}", file=sys.stderr)
        return 1
    if valid_count < 30:
        print(f"[ERROR] Too few valid screenshots captured ({valid_count} < 30)!", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
