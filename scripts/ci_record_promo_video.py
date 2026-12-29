#!/usr/bin/env python3
"""
Commercial 120s Promo Video Cloud Capture Director for FaDianBao Android v4.0.30.

Records 9 clean, high-bitrate native H.264 video clips (ch02..ch10) on Android 14 KVM
with full 1.0x native system animations, Android Demo Mode (09:41 full Wi-Fi/5G/battery),
clean demo accounts only (ZERO passwords on camera, ZERO PII/IP/Telegram leaks).
"""

from __future__ import annotations

import json
import os
import signal
import subprocess
import sys
import time
from pathlib import Path
from typing import Optional

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import ci_emulator_screenshots as emu


def run_adb(args: list[str], *, timeout: int = 30) -> subprocess.CompletedProcess:
    return emu.run_adb(args, timeout=timeout)


def enable_promo_animations_and_demo_mode() -> None:
    """Restore full 1.0x native Android animations and activate spotless 09:41 Demo Mode status bar."""
    for prop in ("window_animation_scale", "transition_animation_scale", "animator_duration_scale"):
        run_adb(["shell", "settings", "put", "global", prop, "1.0"])
    # Prevent screen sleep & keep bright
    run_adb(["shell", "settings", "put", "system", "screen_off_timeout", "1800000"])
    run_adb(["shell", "svc", "power", "stayon", "true"])
    # Clean Android SystemUI Demo Mode (09:41, 100% battery, full Wi-Fi & 5G, zero notifications)
    run_adb(["shell", "settings", "put", "global", "sysui_demo_allowed", "1"])
    for cmd in (
        ["shell", "am", "broadcast", "-a", "com.android.systemui.demo", "-e", "command", "enter"],
        ["shell", "am", "broadcast", "-a", "com.android.systemui.demo", "-e", "command", "clock", "-e", "hhmm", "0941"],
        ["shell", "am", "broadcast", "-a", "com.android.systemui.demo", "-e", "command", "battery", "-e", "level", "100", "-e", "plugged", "false"],
        [
            "shell", "am", "broadcast", "-a", "com.android.systemui.demo",
            "-e", "command", "network", "-e", "wifi", "show", "-e", "level", "4",
            "-e", "mobile", "show", "-e", "datatype", "5g", "-e", "level", "4",
        ],
        ["shell", "am", "broadcast", "-a", "com.android.systemui.demo", "-e", "command", "notifications", "-e", "visible", "false"],
        ["shell", "am", "broadcast", "-a", "com.android.systemui.demo", "-e", "command", "status", "-e", "alarm", "hide", "-e", "mute", "hide"],
    ):
        run_adb(cmd)
    time.sleep(1.0)


def ffprobe_info(path: Path) -> dict:
    try:
        res = subprocess.run(
            [
                "ffprobe", "-v", "error", "-select_streams", "v:0",
                "-show_entries", "stream=width,height,r_frame_rate,avg_frame_rate,nb_frames,duration",
                "-show_entries", "format=duration,size",
                "-of", "json", str(path),
            ],
            capture_output=True, text=True, timeout=20,
        )
        if res.returncode == 0 and res.stdout.strip():
            return json.loads(res.stdout)
    except Exception as exc:
        print(f"[WARN] ffprobe failed for {path.name}: {exc}")
    return {}


def probe_best_screenrecord_size(w: int, h: int, out_dir: Path) -> Optional[str]:
    """Pick optimal 9:20 resolution for high-FPS smooth software KVM screenrecord (phone viewport is 414x920)."""
    ordered = ["540x1200", "720x1600", f"{w}x{h}"]
    for size_str in ordered:
        remote = "/sdcard/_fdb_probe.mp4"
        local = out_dir / "_fdb_probe.mp4"
        run_adb(["shell", "rm", "-f", remote])
        local.unlink(missing_ok=True)
        print(f"[PROBE] Testing adb screenrecord --size {size_str} ...")
        proc = subprocess.Popen(
            ["adb", "shell", "screenrecord", "--size", size_str, "--bit-rate", "8000000", "--time-limit", "3", remote],
            stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True,
        )
        time.sleep(1.2)
        run_adb(["shell", "input", "swipe", str(w // 2), str(int(h * 0.52)), str(w // 2), str(int(h * 0.48)), "300"])
        try:
            out, err = proc.communicate(timeout=10)
        except subprocess.TimeoutExpired:
            run_adb(["shell", "pkill", "-2", "screenrecord"])
            out, err = proc.communicate(timeout=5)
        run_adb(["pull", remote, str(local)], timeout=30)
        run_adb(["shell", "rm", "-f", remote])
        if local.is_file() and local.stat().st_size > 15000:
            info = ffprobe_info(local)
            streams = info.get("streams") or []
            if streams and int(streams[0].get("width", 0)) > 0:
                print(f"[PROBE] PASS size={size_str} bytes={local.stat().st_size} stream={streams[0]}")
                local.unlink(missing_ok=True)
                return size_str
        print(f"[PROBE] SKIP size={size_str} rc={proc.returncode} out={out.strip()[:120]} err={err.strip()[:120]}")
        local.unlink(missing_ok=True)
    return None


class ScreenRecorder:
    """Graceful SIGINT-terminated Android screenrecord context manager."""

    def __init__(self, name: str, out_dir: Path, rec_size: str, bitrate: int = 8000000, max_sec: int = 180):
        self.name = name
        self.out_dir = out_dir
        self.rec_size = rec_size
        self.bitrate = bitrate
        self.max_sec = max_sec
        self.remote = f"/sdcard/{name}.mp4"
        self.local = out_dir / f"{name}.mp4"
        self.proc: Optional[subprocess.Popen] = None
        self.t0 = 0.0

    def __enter__(self) -> "ScreenRecorder":
        run_adb(["shell", "pkill", "-2", "screenrecord"])
        time.sleep(0.3)
        run_adb(["shell", "rm", "-f", self.remote])
        cmd = [
            "adb", "shell", "screenrecord",
            "--size", self.rec_size,
            "--bit-rate", str(self.bitrate),
            "--time-limit", str(self.max_sec),
            self.remote,
        ]
        print(f"\n[REC START] {self.name} ({self.rec_size} @ {self.bitrate // 1_000_000}Mbps)")
        self.t0 = time.monotonic()
        self.proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
        time.sleep(0.75)
        return self

    def __exit__(self, exc_type, exc, tb) -> None:
        time.sleep(0.5)
        # Always send SIGINT inside device so MP4 moov atom finalizes cleanly
        run_adb(["shell", "pkill", "-2", "screenrecord"])
        out_txt = err_txt = ""
        if self.proc is not None:
            try:
                out_txt, err_txt = self.proc.communicate(timeout=10)
            except subprocess.TimeoutExpired:
                run_adb(["shell", "pkill", "-9", "screenrecord"])
                try:
                    self.proc.kill()
                    out_txt, err_txt = self.proc.communicate(timeout=3)
                except Exception:
                    pass
        time.sleep(1.5)
        run_adb(["pull", self.remote, str(self.local)], timeout=60)
        run_adb(["shell", "rm", "-f", self.remote])
        elapsed = time.monotonic() - self.t0
        sz = self.local.stat().st_size if self.local.is_file() else 0
        info = ffprobe_info(self.local) if sz > 0 else {}
        dur = float((info.get("format") or {}).get("duration", 0) or 0)
        st = (info.get("streams") or [{}])[0]
        print(
            f"[REC DONE]  {self.name}.mp4 wall={elapsed:.1f}s dur={dur:.2f}s "
            f"bytes={sz} res={st.get('width')}x{st.get('height')} fps={st.get('avg_frame_rate')}"
        )
        if sz == 0 and (out_txt.strip() or err_txt.strip()):
            print(f"[REC ERR]   {self.name}: out={out_txt.strip()[:200]} err={err_txt.strip()[:200]}")


def smooth_swipe(x1: int, y1: int, x2: int, y2: int, duration_ms: int = 520, wait: float = 0.8) -> None:
    run_adb(["shell", "input", "swipe", str(x1), str(y1), str(x2), str(y2), str(duration_ms)])
    time.sleep(wait)


def wait_connected(timeout_sec: float = 30.0) -> None:
    connecting = (
        "连接中", "正在刷新", "正在更新", "等待连接网络", "等待网络",
        "connecting", "updating", "waiting for network",
    )
    deadline = time.time() + timeout_sec
    stable = 0
    while time.time() < deadline:
        r = emu.dump_ui_xml(timeout_sec=4, attempts=1)
        ts = emu.collect_texts(r)
        hdr = ts[:8]
        if ts and not any(tok in t.lower() for t in hdr for tok in connecting):
            stable += 1
            if stable >= 2:
                print(f"[ONLINE] Connected cleanly: {ts[:5]}")
                return
            time.sleep(1.0)
        else:
            stable = 0
            time.sleep(1.2)
    print("[WARN] Connected header wait timed out; continuing anyway")


def main() -> int:
    apk_path = os.environ.get("FDB_APK_PATH", "").strip()
    out_dir = Path(os.environ.get("FDB_PROMO_DIR", "promo_raw_android"))
    out_dir.mkdir(parents=True, exist_ok=True)

    test_user = os.environ.get("FDB_CI_TEST_USER", "").strip()
    test_pass = os.environ.get("FDB_CI_TEST_PASS", "").strip()
    peer_user = os.environ.get("FDB_CI_PEER_USER", "").strip() or ("test01" if test_user.endswith("02") else "test02")

    if not apk_path or not Path(apk_path).is_file():
        print(f"[ERROR] Missing FDB_APK_PATH: {apk_path}", file=sys.stderr)
        return 1
    if not test_user or not test_pass:
        print("[ERROR] Missing FDB_CI_TEST_USER / FDB_CI_TEST_PASS", file=sys.stderr)
        return 1

    print("[STEP 1] Waiting for Android 14 KVM emulator boot...")
    emu.wait_for_boot()
    enable_promo_animations_and_demo_mode()

    w, h, dp, status_bar_h, nav_bar_h = emu.get_display_metrics()
    print(f"[INFO] Display {w}x{h} dp={dp:.2f} status={status_bar_h} nav={nav_bar_h}")

    print(f"[STEP 2] Installing APK {apk_path} ...")
    res = run_adb(["install", "-r", "-g", apk_path], timeout=180)
    if res.returncode != 0:
        print(f"[ERROR] adb install failed: {res.stderr}", file=sys.stderr)
        return 1

    rec_size = probe_best_screenrecord_size(w, h, out_dir)
    if not rec_size:
        print("[ERROR] adb screenrecord failed on all probed sizes!", file=sys.stderr)
        return 1

    action_bar_y = status_bar_h + int(dp * 28)
    chat_bar_y = h - nav_bar_h - int(dp * 28)
    emoji_xy = (int(w * 0.08), chat_bar_y)
    mic_xy = (int(w * 0.92), chat_bar_y)
    overflow_xy = (int(w * 0.94), action_bar_y)
    chat_header_xy = (int(w * 0.45), action_bar_y)
    voice_play_xy = (max(int(w * 0.35), w - int(dp * 209)), chat_bar_y - int(dp * 52))
    sticker_pill_xy = (int(w * 0.665), h - nav_bar_h - int(dp * 26))
    emoji_pill_xy = (int(w * 0.335), h - nav_bar_h - int(dp * 26))

    # =========================================================================
    # CH 02: Launch OpenGL 6-Page Intro + Animated Lottie Login + Live Dark/Light
    # =========================================================================
    run_adb(["shell", "cmd", "uimode", "night", "no"])
    emu.launch_app(clear_data=True)
    emu.accept_privacy_consent(w, h, dp)
    time.sleep(1.2)
    with ScreenRecorder("ch02_launch_theme", out_dir, rec_size):
        # Hold on Page 1 OpenGL animated obsidian lightning badge
        time.sleep(1.6)
        # Smoothly swipe through 4 intro showcase pages
        for _ in range(4):
            smooth_swipe(int(w * 0.84), int(h * 0.48), int(w * 0.16), int(h * 0.48), duration_ms=420, wait=1.35)
        # Tap "开始使用" / "开始发消息" CTA to enter animated Lottie login screen
        intro_root = emu.dump_ui_xml(timeout_sec=3, attempts=1)
        if not emu.tap_text(["开始发消息", "开始使用", "开始聊天", "立即体验", "Start Messaging"], wait=1.6, root=intro_root):
            emu.tap(w // 2, h - nav_bar_h - int(dp * 56), wait=1.6)
        # Let 60fps Lottie paper-plane logo soar cleanly in Light mode
        time.sleep(2.4)
        # Live dynamic Dark mode switch!
        run_adb(["shell", "cmd", "uimode", "night", "yes"])
        time.sleep(3.2)
        # Live switch back to Light mode!
        run_adb(["shell", "cmd", "uimode", "night", "no"])
        time.sleep(2.4)

    # =========================================================================
    # OFF-CAMERA LOGIN (NEVER record real credentials!)
    # =========================================================================
    print("[STEP 3] Off-camera login with clean demo account...")
    run_adb(["shell", "cmd", "uimode", "night", "no"])
    emu.launch_app(clear_data=True)
    emu.accept_privacy_consent(w, h, dp)
    emu.advance_intro_if_present(w, h, dp, nav_bar_h=nav_bar_h, capture_pages=False)
    if not emu.login_with_credentials(test_user, test_pass, w, h, status_bar_h, dp):
        print("[ERROR] Member login failed!", file=sys.stderr)
        return 1
    wait_connected(30.0)
    enable_promo_animations_and_demo_mode()
    time.sleep(1.5)

    # =========================================================================
    # CH 03: Chat List, Smooth Scroll, Folders/Tabs, Global Search & 777000
    # =========================================================================
    emu.back_to_chat_list()
    time.sleep(1.0)
    with ScreenRecorder("ch03_chatlist_search", out_dir, rec_size):
        time.sleep(1.5)
        # Smooth scroll down & back up on chat list
        smooth_swipe(w // 2, int(h * 0.72), w // 2, int(h * 0.34), duration_ms=600, wait=1.2)
        smooth_swipe(w // 2, int(h * 0.34), w // 2, int(h * 0.75), duration_ms=600, wait=1.2)
        # Open global search & live type "test"
        root = emu.dump_ui_xml(timeout_sec=3, attempts=1)
        if not emu.tap_text(["搜索聊天", "搜索", "Search"], wait=1.2, root=root):
            emu.tap(int(w * 0.50), action_bar_y + int(dp * 52), wait=1.2)
        run_adb(["shell", "input", "text", "test"])
        time.sleep(2.8)
        emu.key_back(wait=0.5)
        emu.key_back(wait=0.8)
        # Open official 777000 service notifications
        emu.deeplink("fdb://openmessage?user_id=777000", wait=2.2)
        smooth_swipe(w // 2, int(h * 0.55), w // 2, int(h * 0.78), duration_ms=550, wait=1.4)
        time.sleep(1.8)
    emu.back_to_chat_list()

    # =========================================================================
    # CH 04: 1v1 Chat + 282 Local 60fps Lottie Stickers + Custom Emoji + Menu
    # =========================================================================
    emu.deeplink(f"fdb://resolve?domain={peer_user}", wait=3.5)
    pv_root = emu.dump_ui_xml(timeout_sec=3, attempts=1)
    if pv_root is not None and "搜索聊天" in set(emu.collect_texts(pv_root)):
        emu.tap_text(["测试二号", "测试一号", peer_user], wait=2.5, root=pv_root)
    time.sleep(1.5)
    with ScreenRecorder("ch04_chat_stickers", out_dir, rec_size):
        time.sleep(1.2)
        # Gentle scroll through 1v1 chat history
        smooth_swipe(w // 2, int(h * 0.42), w // 2, int(h * 0.68), duration_ms=550, wait=1.0)
        smooth_swipe(w // 2, int(h * 0.68), w // 2, int(h * 0.38), duration_ms=550, wait=1.0)
        # Open Emoji / Sticker drawer
        c_root = emu.dump_ui_xml(timeout_sec=3, attempts=1)
        emoji_btn = emu.first_node(
            emu.find_node(c_root, desc_contains="表情、贴纸"),
            emu.find_node(c_root, desc_contains="表情"),
            emu.find_node(c_root, desc_contains="Emoji"),
        )
        if not emu.tap_node(emoji_btn, wait=1.5):
            emu.tap(emoji_xy[0], emoji_xy[1], wait=1.5)
        # Switch straight to 贴纸 (282 local 60fps animated Lottie stickers!)
        e_root = emu.dump_ui_xml(timeout_sec=3, attempts=1)
        if not emu.tap_text(["贴纸", "Stickers"], wait=2.2, root=e_root):
            emu.tap(sticker_pill_xy[0], sticker_pill_xy[1], wait=2.2)
        # Smooth scroll through vibrant live animated stickers
        smooth_swipe(w // 2, int(h * 0.84), w // 2, int(h * 0.60), duration_ms=650, wait=1.8)
        smooth_swipe(w // 2, int(h * 0.82), w // 2, int(h * 0.58), duration_ms=650, wait=1.6)
        # Tap an animated sticker to send live into chat!
        emu.tap(int(w * 0.25), int(h * 0.72), wait=1.8)
        # Briefly show Custom Animated Emoji tab
        emu.tap(emoji_pill_xy[0], emoji_pill_xy[1], wait=2.2)
        # Close drawer cleanly
        emu.key_back(wait=1.2)
        # Tap bottom bubble to reveal sleek native message context menu
        emu.tap(int(w * 0.70), chat_bar_y - int(dp * 64), wait=2.4)
        emu.key_back(wait=0.8)

    # =========================================================================
    # CH 05: Live Opus Voice Recording & Waveform Playback + Saved Messages
    # =========================================================================
    time.sleep(0.8)
    with ScreenRecorder("ch05_voice_saved", out_dir, rec_size):
        time.sleep(0.8)
        # Live hold mic button 2.8s to record voice message with live ripple + timer
        proc = emu.hold_async(mic_xy[0], mic_xy[1], 2800)
        try:
            proc.wait(timeout=10)
        except Exception:
            proc.kill()
        time.sleep(2.2)
        # Tap play button on freshly sent Opus voice bubble -> live waveform playback!
        emu.tap(voice_play_xy[0], voice_play_xy[1], wait=2.6)
        emu.tap(voice_play_xy[0], voice_play_xy[1], wait=0.8)
        # Back to chat list and open Saved Messages (收藏夹) via overflow/search/row
        emu.back_to_chat_list()
        time.sleep(0.8)
        emu.tap(overflow_xy[0], overflow_xy[1], wait=1.2)
        m_root = emu.dump_ui_xml(timeout_sec=3, attempts=1)
        if not emu.tap_text(["收藏夹", "Saved Messages"], wait=2.2, root=m_root):
            emu.key_back(wait=0.6)
            emu.find_and_tap_row(w, h, ["收藏夹", "Saved Messages"], max_scrolls=2, wait=2.2)
        # Smooth scroll through Saved Messages media & videos
        smooth_swipe(w // 2, int(h * 0.45), w // 2, int(h * 0.75), duration_ms=650, wait=1.5)
        smooth_swipe(w // 2, int(h * 0.75), w // 2, int(h * 0.42), duration_ms=650, wait=1.8)
    emu.back_to_chat_list()

    # =========================================================================
    # CH 06: Supergroup Collaboration — Member Tags, Polls & Group Info
    # =========================================================================
    group_labels = ["发电报在线测试群", "测试群", "在线测试群"]
    root = emu.dump_ui_xml(timeout_sec=4, attempts=1)
    opened_grp = emu.tap_text(group_labels, wait=2.8, root=root)
    if not opened_grp:
        opened_grp = emu.find_and_tap_row(w, h, group_labels, max_scrolls=4, wait=2.8)
    time.sleep(1.0)
    with ScreenRecorder("ch06_group_polls", out_dir, rec_size):
        time.sleep(1.5)
        # Smooth scroll through supergroup history (tags, polls, welcome cards)
        smooth_swipe(w // 2, int(h * 0.42), w // 2, int(h * 0.78), duration_ms=700, wait=1.6)
        smooth_swipe(w // 2, int(h * 0.78), w // 2, int(h * 0.36), duration_ms=700, wait=1.8)
        # Open Group Info screen
        grp_root = emu.dump_ui_xml(timeout_sec=3, attempts=1)
        grp_hdr = emu.first_node(
            emu.find_node(grp_root, text_contains="发电报在线测试群"),
            emu.find_node(grp_root, text_contains="测试群"),
            emu.find_node(grp_root, text_contains="位成员"),
        )
        if not emu.tap_node(grp_hdr, wait=2.2):
            emu.tap(chat_header_xy[0], chat_header_xy[1], wait=2.2)
        smooth_swipe(w // 2, int(h * 0.74), w // 2, int(h * 0.32), duration_ms=650, wait=2.0)
        smooth_swipe(w // 2, int(h * 0.34), w // 2, int(h * 0.74), duration_ms=600, wait=1.4)
        emu.key_back(wait=1.2)
    emu.back_to_chat_list()

    # =========================================================================
    # CH 07: Stories Ribbon + Story Viewer + Native Bottom-Sheet Mini App
    # =========================================================================
    time.sleep(0.8)
    with ScreenRecorder("ch07_stories_miniapp", out_dir, rec_size):
        time.sleep(0.8)
        # Pull down gently to expand Stories ribbon ("我的动态" + friend circles)
        smooth_swipe(w // 2, int(h * 0.25), w // 2, int(h * 0.56), duration_ms=550, wait=2.2)
        # Try tapping a friend story circle or My Story
        s_root = emu.dump_ui_xml(timeout_sec=3, attempts=1)
        opened_story = False
        if s_root is not None:
            ribbon_max_y = status_bar_h + int(dp * 175)
            skip = {"我的动态", "My Story", "搜索聊天", "搜索", "编辑", "聊天", "发电报", "更多选项"}
            for elem in s_root.iter("node"):
                b = emu.parse_bounds(elem.attrib.get("bounds", ""))
                if not b:
                    continue
                cy = (b[1] + b[3]) // 2
                lbl = (elem.attrib.get("text") or elem.attrib.get("content-desc") or "").strip()
                if action_bar_y <= cy <= ribbon_max_y and lbl and lbl not in skip:
                    if emu.tap_node(elem, wait=2.5):
                        opened_story = True
                        time.sleep(1.5)
                        emu.key_back(wait=1.0)
                        break
        if not opened_story:
            # Open StoryRecorder briefly to showcase native camera/story UI (Photo/Video, zero Livestream)
            fab = emu.first_node(
                emu.find_node(s_root, text_exact="我的动态"),
                emu.find_node(s_root, desc_contains="发布动态"),
            )
            if emu.tap_node(fab, wait=2.4):
                emu.dismiss_system_popups()
                time.sleep(1.4)
                emu.key_back(wait=1.0)
        emu.back_to_chat_list()
        time.sleep(0.6)
        # Open Chat List More Menu -> Native Bottom-Sheet Mini App!
        emu.tap(overflow_xy[0], overflow_xy[1], wait=1.5)
        menu_root = emu.dump_ui_xml(timeout_sec=3, attempts=1)
        menu_texts = emu.collect_texts(menu_root)
        standard = {
            "新建群组", "新建频道", "新建加密聊天", "联系人", "收藏夹", "设置", "邀请朋友",
            "添加账号", "夜间模式", "浅色模式", "扫一扫", "附近的人", "钱包", "搜索聊天", "聊天", "发现",
        }
        candidates = ["应用中心", "小程序", "App Center"] + [t for t in menu_texts if t not in standard and len(t) >= 2]
        if emu.tap_text(candidates, wait=2.2, root=menu_root):
            d_root = emu.dump_ui_xml(timeout_sec=3, attempts=1)
            if d_root is not None:
                emu.tap_text(["继续", "开始", "确认", "打开", "Continue", "OK"], wait=2.5, root=d_root)
            else:
                time.sleep(2.5)
            time.sleep(3.5)
            # Tap collapse/minimize button (top-left of sheet) or gentle drag to showcase sheet interaction
            collapse = emu.first_node(
                emu.find_node(emu.dump_ui_xml(timeout_sec=3, attempts=1), desc_contains="最小化"),
                emu.find_node(emu.dump_ui_xml(timeout_sec=3, attempts=1), desc_contains="折叠"),
            )
            if collapse is not None:
                emu.tap_node(collapse, wait=2.2)
            else:
                # Drag Mini App sheet handle slightly down to show native sheet physics
                smooth_swipe(w // 2, int(h * 0.22), w // 2, int(h * 0.45), duration_ms=500, wait=1.5)
            emu.key_back(wait=1.0)
        else:
            emu.key_back(wait=0.8)
    emu.back_to_chat_list()

    # =========================================================================
    # CH 08: Custom Short-Link QR Card (aiwl2027.com/u/...) + Dynamic Themes
    # =========================================================================
    emu.deeplink("fdb://settings", wait=2.2)
    s_root = emu.dump_ui_xml(timeout_sec=4, attempts=1)
    qr_btn = emu.first_node(
        emu.find_node(s_root, desc_contains="二维码"),
        emu.find_node(s_root, desc_contains="QR"),
        emu.find_node(s_root, text_contains="二维码"),
    )
    time.sleep(0.5)
    with ScreenRecorder("ch08_qr_card", out_dir, rec_size):
        time.sleep(0.6)
        if not emu.tap_node(qr_btn, wait=2.6):
            emu.tap(int(dp * 28), action_bar_y, wait=2.6)
        time.sleep(2.2)
        # Tap across bottom QR color theme thumbnails to animate gradient QR card transitions!
        palette_y = h - nav_bar_h - int(dp * 135)
        for rx in (0.32, 0.54, 0.76, 0.14):
            emu.tap(int(w * rx), palette_y, wait=2.2)
        # Swipe palette row slightly & tap one more theme
        smooth_swipe(int(w * 0.80), palette_y, int(w * 0.22), palette_y, duration_ms=450, wait=1.0)
        emu.tap(int(w * 0.50), palette_y, wait=2.4)
    emu.key_back(wait=1.0)
    emu.back_to_chat_list()

    # =========================================================================
    # CH 09: Commercial Privacy & Security — Phone Privacy, 2FA/Passcode, Screenshot Alert
    # =========================================================================
    emu.deeplink("fdb://settings/privacy", wait=2.4)
    time.sleep(0.6)
    with ScreenRecorder("ch09_privacy_security", out_dir, rec_size):
        time.sleep(1.5)
        smooth_swipe(w // 2, int(h * 0.72), w // 2, int(h * 0.34), duration_ms=650, wait=1.6)
        smooth_swipe(w // 2, int(h * 0.34), w // 2, int(h * 0.74), duration_ms=600, wait=1.2)
        # Open Phone Number privacy rules
        emu.deeplink("fdb://settings/phone_privacy", wait=2.2)
        time.sleep(2.0)
        emu.key_back(wait=1.0)
        # Open Logged-in Devices / Sessions
        emu.deeplink("fdb://settings/devices", wait=2.2)
        time.sleep(2.0)
        emu.key_back(wait=0.9)
        # Jump to 1v1 chat & trigger live Android 14 member screenshot privacy notice!
        emu.deeplink(f"fdb://resolve?domain={peer_user}", wait=2.8)
        time.sleep(0.8)
        run_adb(["shell", "input", "keyevent", "120"], timeout=15)
        time.sleep(3.2)
    emu.back_to_chat_list()

    # =========================================================================
    # CH 10: Appearance / Dark Mode + Data & Storage + Language + In-App Updater
    # =========================================================================
    emu.deeplink("fdb://settings/themes", wait=2.2)
    time.sleep(0.6)
    with ScreenRecorder("ch10_theme_update", out_dir, rec_size):
        time.sleep(1.4)
        # Smoothly preview theme color swatches + live Dark/Light flip on Chat Settings
        smooth_swipe(w // 2, int(h * 0.72), w // 2, int(h * 0.36), duration_ms=600, wait=1.2)
        run_adb(["shell", "cmd", "uimode", "night", "yes"])
        time.sleep(2.4)
        run_adb(["shell", "cmd", "uimode", "night", "no"])
        time.sleep(1.8)
        # Data & Storage smart cache governance
        emu.deeplink("fdb://settings/data_storage", wait=2.0)
        smooth_swipe(w // 2, int(h * 0.70), w // 2, int(h * 0.38), duration_ms=550, wait=1.4)
        # Settings footer -> In-app version check ("v4.0.30 已是最新版本")
        emu.deeplink("fdb://settings", wait=1.8)
        for _ in range(3):
            smooth_swipe(w // 2, int(h * 0.78), w // 2, int(h * 0.22), duration_ms=360, wait=0.5)
        f_root = emu.dump_ui_xml(timeout_sec=3, attempts=1)
        if not emu.tap_text(["检查发电报版本更新"], wait=2.4, root=f_root):
            emu.tap(int(w * 0.50), int(h * 0.78), wait=2.4)
        time.sleep(2.6)

    # Summarize all recorded clips
    clips = sorted(out_dir.glob("ch*.mp4"))
    manifest = []
    for p in clips:
        info = ffprobe_info(p)
        st = (info.get("streams") or [{}])[0]
        dur = float((info.get("format") or {}).get("duration", 0) or 0)
        manifest.append({
            "file": p.name,
            "bytes": p.stat().st_size,
            "duration": round(dur, 2),
            "width": st.get("width"),
            "height": st.get("height"),
            "fps": st.get("avg_frame_rate"),
        })
    (out_dir / "promo_manifest.json").write_text(
        json.dumps({"platform": "android", "version": "4.0.30", "rec_size": rec_size, "clips": manifest}, indent=2, ensure_ascii=False),
        encoding="utf-8",
    )
    print("\n=== ANDROID PROMO RAW CAPTURE SUMMARY ===")
    for item in manifest:
        print(" ", item)

    valid = [m for m in manifest if m["bytes"] > 50_000 and m["duration"] >= 5.0]
    if len(valid) < 8:
        print(f"[ERROR] Only {len(valid)}/{len(manifest)} valid clips recorded!", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
