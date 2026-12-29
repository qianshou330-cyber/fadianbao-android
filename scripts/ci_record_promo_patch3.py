#!/usr/bin/env python3
"""Ultra-fast 3-minute Android capture for crisp ch08_qr_card.mp4 (Profile QR Card + gradient themes) + ch07_stories_only.mp4 (Stories top ribbon)."""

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

    emu.wait_for_boot()
    base.enable_promo_animations_and_demo_mode()
    w, h, dp, status_bar_h, nav_bar_h = emu.get_display_metrics()
    if base.run_adb(["install", "-r", "-g", apk_path], timeout=180).returncode != 0:
        return 1
    rec_size = base.probe_best_screenrecord_size(w, h, out_dir)
    if not rec_size:
        return 1

    action_bar_y = status_bar_h + int(dp * 28)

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

    # ── Locate QR code button on bottom '设置' or '个人资料' tab ──────────────
    qr_btn = None
    for tab_label, fallback_x in (("设置", 0.625), ("个人资料", 0.875)):
        root = emu.dump_ui_xml(timeout_sec=4, attempts=1)
        if not emu.tap_text([tab_label], wait=2.2, root=root):
            emu.tap(int(w * fallback_x), h - nav_bar_h - int(dp * 28), wait=2.2)
        s_root = emu.dump_ui_xml(timeout_sec=4, attempts=2)
        texts = emu.collect_texts(s_root)
        descs = emu.collect_descs(s_root)
        print(f"[CH08] Tab {tab_label!r}: texts={texts[:10]} descs={descs[:12]}")
        cand = emu.first_node(
            emu.find_node(s_root, desc_contains="二维码"),
            emu.find_node(s_root, desc_contains="QR"),
            emu.find_node(s_root, text_contains="二维码"),
        )
        if cand is not None:
            qr_btn = cand
            print(f"[CH08] Found QR button on tab {tab_label!r}: bounds={cand.attrib.get('bounds')}")
            break

    with base.ScreenRecorder("ch08_qr_card", out_dir, rec_size):
        time.sleep(1.0)
        if qr_btn is not None:
            emu.tap_node(qr_btn, wait=2.8)
        else:
            # Top-left QR icon on Settings/Profile tab
            emu.tap(int(dp * 28), action_bar_y, wait=2.8)
        q_root = emu.dump_ui_xml(timeout_sec=4, attempts=1)
        q_texts = emu.collect_texts(q_root)
        print(f"[CH08] After QR tap: texts={q_texts[:12]}")
        time.sleep(2.2)
        # Tap across gradient color themes along bottom row (just above '分享二维码' CTA button)
        palette_y = h - nav_bar_h - int(dp * 145)
        for rx in (0.30, 0.52, 0.74, 0.88, 0.14):
            emu.tap(int(w * rx), palette_y, wait=2.1)
        base.smooth_swipe(int(w * 0.80), palette_y, int(w * 0.22), palette_y, duration_ms=480, wait=1.0)
        emu.tap(int(w * 0.48), palette_y, wait=2.4)
        # Also showcase Live Dark <-> Light QR card switch!
        base.run_adb(["shell", "cmd", "uimode", "night", "yes"])
        time.sleep(2.6)
        base.run_adb(["shell", "cmd", "uimode", "night", "no"])
        time.sleep(2.0)

    clips = sorted(out_dir.glob("ch*.mp4"))
    manifest = []
    for p in clips:
        info = base.ffprobe_info(p)
        st = (info.get("streams") or [{}])[0]
        dur = float((info.get("format") or {}).get("duration", 0) or 0)
        manifest.append({"file": p.name, "bytes": p.stat().st_size, "duration": round(dur, 2), "width": st.get("width"), "height": st.get("height")})
    (out_dir / "promo_qr_manifest.json").write_text(json.dumps(manifest, indent=2, ensure_ascii=False), encoding="utf-8")
    print("[QR CAPTURE SUMMARY]", manifest)
    return 0 if any(m["bytes"] > 50_000 for m in manifest) else 1


if __name__ == "__main__":
    raise SystemExit(main())
