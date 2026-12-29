#!/usr/bin/env python3
"""Targeted 5-minute Android promo re-capture for ch05 (Voice + 我的收藏), ch07 (Stories + Mini App sheet/pill), and ch08 (Settings Tab -> QR Card gradient themes)."""

from __future__ import annotations

import json
import os
import sys
import time
from pathlib import Path

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import ci_emulator_screenshots as emu
import ci_record_promo_video as base


def main() -> int:
    apk_path = os.environ.get("FDB_APK_PATH", "").strip()
    out_dir = Path(os.environ.get("FDB_PROMO_DIR", "promo_raw_android"))
    out_dir.mkdir(parents=True, exist_ok=True)
    test_user = os.environ.get("FDB_CI_TEST_USER", "").strip()
    test_pass = os.environ.get("FDB_CI_TEST_PASS", "").strip()
    peer_user = os.environ.get("FDB_CI_PEER_USER", "").strip() or "test02"

    emu.wait_for_boot()
    base.enable_promo_animations_and_demo_mode()
    w, h, dp, status_bar_h, nav_bar_h = emu.get_display_metrics()
    res = base.run_adb(["install", "-r", "-g", apk_path], timeout=180)
    if res.returncode != 0:
        return 1
    rec_size = base.probe_best_screenrecord_size(w, h, out_dir)
    if not rec_size:
        return 1

    action_bar_y = status_bar_h + int(dp * 28)
    chat_bar_y = h - nav_bar_h - int(dp * 28)
    mic_xy = (int(w * 0.92), chat_bar_y)
    overflow_xy = (int(w * 0.94), action_bar_y)
    voice_play_xy = (max(int(w * 0.35), w - int(dp * 209)), chat_bar_y - int(dp * 52))

    # Off-camera login
    base.run_adb(["shell", "cmd", "uimode", "night", "no"])
    emu.launch_app(clear_data=True)
    emu.accept_privacy_consent(w, h, dp)
    emu.advance_intro_if_present(w, h, dp, nav_bar_h=nav_bar_h, capture_pages=False)
    if not emu.login_with_credentials(test_user, test_pass, w, h, status_bar_h, dp):
        return 1
    base.wait_connected(30.0)
    base.enable_promo_animations_and_demo_mode()
    time.sleep(1.5)

    # ── CH 05: Live Opus Voice Record & Play + 我的收藏 (Saved Messages) ───────
    emu.deeplink(f"fdb://resolve?domain={peer_user}", wait=3.2)
    time.sleep(1.0)
    with base.ScreenRecorder("ch05_voice_saved", out_dir, rec_size):
        time.sleep(0.8)
        proc = emu.hold_async(mic_xy[0], mic_xy[1], 2800)
        try:
            proc.wait(timeout=10)
        except Exception:
            proc.kill()
        time.sleep(2.2)
        emu.tap(voice_play_xy[0], voice_play_xy[1], wait=2.8)
        emu.tap(voice_play_xy[0], voice_play_xy[1], wait=0.7)
        # Single clean back to chat list (never overshoot to launcher!)
        emu.key_back(wait=1.4)
        cl_root = emu.dump_ui_xml(timeout_sec=4, attempts=1)
        if not emu.tap_text(["我的收藏", "收藏夹", "Saved Messages"], wait=2.6, root=cl_root):
            emu.find_and_tap_row(w, h, ["我的收藏", "收藏夹", "Saved Messages"], max_scrolls=2, wait=2.6)
        time.sleep(1.0)
        base.smooth_swipe(w // 2, int(h * 0.42), w // 2, int(h * 0.78), duration_ms=650, wait=1.6)
        base.smooth_swipe(w // 2, int(h * 0.78), w // 2, int(h * 0.38), duration_ms=650, wait=1.8)
    emu.key_back(wait=1.2)

    # ── CH 07: Stories Ribbon + Native Bottom-Sheet Mini App + Floating Pill ──
    time.sleep(0.8)
    with base.ScreenRecorder("ch07_stories_miniapp", out_dir, rec_size):
        time.sleep(0.8)
        # Pull down gently to expand Stories top ribbon ("我的动态" + friend circles)
        base.smooth_swipe(w // 2, int(h * 0.25), w // 2, int(h * 0.56), duration_ms=550, wait=2.8)
        # Gently scroll ribbon & restore chat list cleanly
        base.smooth_swipe(w // 2, int(h * 0.55), w // 2, int(h * 0.30), duration_ms=480, wait=1.2)
        # Open top-right overflow menu -> Mini App ("应用中心")
        emu.tap(overflow_xy[0], overflow_xy[1], wait=1.6)
        menu_root = emu.dump_ui_xml(timeout_sec=3, attempts=1)
        menu_texts = emu.collect_texts(menu_root)
        standard = {
            "新建群组", "新建频道", "新建加密聊天", "联系人", "我的收藏", "收藏夹", "设置", "邀请朋友",
            "添加账号", "夜间模式", "浅色模式", "扫一扫", "附近的人", "钱包", "搜索聊天", "聊天", "发现",
        }
        candidates = ["应用中心", "小程序", "App Center"] + [t for t in menu_texts if t not in standard and len(t) >= 2]
        if emu.tap_text(candidates, wait=2.0, root=menu_root):
            d_root = emu.dump_ui_xml(timeout_sec=3, attempts=1)
            if d_root is not None:
                emu.tap_text(["继续", "开始", "确认", "打开", "Continue", "OK"], wait=2.0, root=d_root)
            # Give software WebView plenty of time to paint full webpage content
            time.sleep(7.5)
            # Gently scroll inside Mini App web page
            base.smooth_swipe(w // 2, int(h * 0.72), w // 2, int(h * 0.42), duration_ms=550, wait=1.8)
            # Minimize Mini App sheet into sleek floating pill on Chat List!
            m_root = emu.dump_ui_xml(timeout_sec=3, attempts=1)
            min_btn = emu.first_node(
                emu.find_node(m_root, desc_contains="最小化"),
                emu.find_node(m_root, desc_contains="折叠"),
                emu.find_node(m_root, desc_contains="Minimize"),
            )
            if not emu.tap_node(min_btn, wait=2.5):
                # Drag Mini App sheet handle downwards to dock into floating pill
                base.smooth_swipe(w // 2, int(h * 0.14), w // 2, int(h * 0.72), duration_ms=520, wait=2.5)
            time.sleep(2.2)

    # Dismiss any floating pill / settle cleanly on Chat List
    time.sleep(0.8)

    # ── CH 08: Bottom Settings Tab -> Top-Left QR Code Card + Gradient Themes ─
    root = emu.dump_ui_xml(timeout_sec=4, attempts=1)
    # Tap bottom "设置" tab (NOT fdb://settings deeplink, because bottom tab shows QR icon top-left!)
    if not emu.tap_text(["设置", "Settings"], wait=2.0, root=root):
        emu.tap(int(w * 0.625), h - nav_bar_h - int(dp * 28), wait=2.0)
    s_root = emu.dump_ui_xml(timeout_sec=4, attempts=2)
    print(f"[CH08] Settings tab texts={emu.collect_texts(s_root)[:8]} descs={emu.collect_descs(s_root)[:10]}")
    qr_btn = emu.first_node(
        emu.find_node(s_root, desc_contains="二维码"),
        emu.find_node(s_root, desc_contains="QR"),
        emu.find_node(s_root, text_contains="二维码"),
    )
    with base.ScreenRecorder("ch08_qr_card", out_dir, rec_size):
        time.sleep(0.9)
        if not emu.tap_node(qr_btn, wait=2.8):
            # Top-left QR icon on Settings tab (where back arrow does NOT exist on tab root!)
            emu.tap(int(dp * 28), action_bar_y, wait=2.8)
        q_root = emu.dump_ui_xml(timeout_sec=3, attempts=1)
        print(f"[CH08] QR card texts={emu.collect_texts(q_root)[:10]}")
        time.sleep(2.0)
        palette_y = h - nav_bar_h - int(dp * 135)
        for rx in (0.30, 0.50, 0.72, 0.88, 0.14):
            emu.tap(int(w * rx), palette_y, wait=2.2)
        base.smooth_swipe(int(w * 0.80), palette_y, int(w * 0.20), palette_y, duration_ms=480, wait=1.0)
        emu.tap(int(w * 0.45), palette_y, wait=2.4)

    clips = sorted(out_dir.glob("ch*.mp4"))
    manifest = []
    for p in clips:
        info = base.ffprobe_info(p)
        st = (info.get("streams") or [{}])[0]
        dur = float((info.get("format") or {}).get("duration", 0) or 0)
        manifest.append({"file": p.name, "bytes": p.stat().st_size, "duration": round(dur, 2), "width": st.get("width"), "height": st.get("height")})
    (out_dir / "promo_patch3_manifest.json").write_text(json.dumps(manifest, indent=2, ensure_ascii=False), encoding="utf-8")
    print("[PATCH3 SUMMARY]", manifest)
    return 0 if len([m for m in manifest if m["bytes"] > 50_000]) == 3 else 1


if __name__ == "__main__":
    raise SystemExit(main())
