#!/usr/bin/env python3
"""
Temporary Phase 4A Android emulator validation harness.

Exercises real APK installation, AppWidgetService provider discovery, AOSP Launcher3
widget placement, Option A paused-resume artwork/palette fixtures, process recreation,
and widget removal/re-addition without modifying Monochrome production source code.
"""

from __future__ import annotations

import hashlib
import json
import math
import os
import re
import shlex
import struct
import subprocess
import sys
import time
import wave
import xml.etree.ElementTree as ET
import zlib
from pathlib import Path
from xml.sax.saxutils import escape

PKG = "st.monochrome.app"
ACTIVITY = "st.monochrome.app/.MainActivity"
PROFILE_RECEIVER = f"{PKG}/androidx.profileinstaller.ProfileInstallReceiver"
WIDE_PROVIDER = "st.monochrome.app/.widget.NowPlayingWideWidgetProvider"
COMPACT_PROVIDER = "st.monochrome.app/.widget.NowPlayingCompactWidgetProvider"
PREFS_NAME = "now_playing_widget"


def run(cmd: list[str], check: bool = False, timeout: int = 120) -> subprocess.CompletedProcess[str]:
    return subprocess.run(cmd, text=True, capture_output=True, timeout=timeout, check=check)


def adb(args: list[str], check: bool = False, timeout: int = 120) -> subprocess.CompletedProcess[str]:
    return run(["adb", *args], check=check, timeout=timeout)


def build_run_as_shell_command(pkg: str, inner_cmd: str) -> str:
    """Builds a safely quoted `run-as <pkg> sh -c '<inner_cmd>'` remote command string."""
    return f"run-as {shlex.quote(pkg)} sh -c {shlex.quote(inner_cmd)}"


def run_as_exec(
    inner_cmd: str,
    *,
    input_bytes: bytes | None = None,
    timeout: int = 30,
    pkg: str = PKG,
) -> subprocess.CompletedProcess[bytes]:
    """Executes `inner_cmd` under `run-as <pkg> sh -c ...` preserving nested quoting and binary stdio."""
    remote_cmd = build_run_as_shell_command(pkg, inner_cmd)
    cmd = ["adb", "shell"]
    if input_bytes is not None:
        cmd.append("-T")
    cmd.extend([remote_cmd])
    return subprocess.run(cmd, input=input_bytes, capture_output=True, timeout=timeout)


def adb_shell_cmd(remote_cmd: str, timeout: int = 30) -> subprocess.CompletedProcess[str]:
    """Executes a single pre-quoted command string via `adb shell`."""
    return subprocess.run(["adb", "shell", remote_cmd], text=True, capture_output=True, timeout=timeout)


def write_png(path: Path, width: int, height: int, rgb_fn) -> None:
    """Writes an RGB PNG using only Python stdlib (zlib + struct)."""
    raw = bytearray()
    for y in range(height):
        raw.append(0)
        for x in range(width):
            r, g, b = rgb_fn(x, y, width, height)
            raw.extend((r & 0xFF, g & 0xFF, b & 0xFF))

    def chunk(tag: bytes, data: bytes) -> bytes:
        crc = zlib.crc32(tag + data) & 0xFFFFFFFF
        return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", crc)

    ihdr = struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0)
    compressed = zlib.compress(bytes(raw), level=6)
    png = b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", ihdr) + chunk(b"IDAT", compressed) + chunk(b"IEND", b"")
    path.write_bytes(png)


def make_dark_vibrant_png(path: Path) -> None:
    def pixel(x: int, y: int, w: int, h: int) -> tuple[int, int, int]:
        nx = x / max(1, w - 1)
        ny = y / max(1, h - 1)
        dx = nx - 0.5
        dy = ny - 0.5
        dist = (dx * dx + dy * dy) ** 0.5
        r = int(28 + 150 * nx * (1.0 - 0.35 * ny))
        g = int(18 + 38 * ny)
        b = int(75 + 145 * (1.0 - nx) * ny)
        if 0.24 < dist < 0.28 or 0.36 < dist < 0.39:
            r, g, b = min(255, r + 55), min(255, g + 35), min(255, b + 50)
        return r, g, b

    write_png(path, 240, 240, pixel)


def make_bright_png(path: Path) -> None:
    def pixel(x: int, y: int, w: int, h: int) -> tuple[int, int, int]:
        nx = x / max(1, w - 1)
        ny = y / max(1, h - 1)
        r = int(248 - 10 * nx)
        g = int(244 - 14 * ny)
        b = int(232 - 24 * (nx + ny) * 0.5)
        return r, g, b

    write_png(path, 240, 240, pixel)


def make_tone_wav(path: Path, duration_s: int = 120, freq_hz: float = 440.0) -> None:
    """Generates a deterministic stereo 16-bit 44.1kHz PCM WAV audio fixture."""
    sample_rate = 44100
    amp = 8000
    # Use integer cycles per second so repeating a 1s PCM buffer is seamless and fast.
    cycles_per_s = max(1, round(freq_hz))
    one_sec = bytearray()
    for i in range(sample_rate):
        val = int(amp * math.sin(2.0 * math.pi * cycles_per_s * i / sample_rate))
        one_sec.extend(struct.pack("<hh", val, val))
    one_sec_bytes = bytes(one_sec)
    with wave.open(str(path), "wb") as wf:
        wf.setnchannels(2)
        wf.setsampwidth(2)
        wf.setframerate(sample_rate)
        for _ in range(duration_s):
            wf.writeframesraw(one_sec_bytes)


def png_region_mean_rgb(png_path: Path, box: tuple[int, int, int, int]) -> tuple[float, float, float] | None:
    """Decodes an 8-bit RGB/RGBA PNG using Python stdlib and returns mean (R, G, B) inside `box`."""
    try:
        raw_bytes = png_path.read_bytes()
    except OSError:
        return None
    if not raw_bytes.startswith(b"\x89PNG\r\n\x1a\n"):
        return None

    pos = 8
    width = height = bit_depth = color_type = 0
    idat_parts: list[bytes] = []
    while pos + 8 <= len(raw_bytes):
        length = struct.unpack(">I", raw_bytes[pos : pos + 4])[0]
        ctype = raw_bytes[pos + 4 : pos + 8]
        chunk_data = raw_bytes[pos + 8 : pos + 8 + length]
        pos += 12 + length
        if ctype == b"IHDR" and len(chunk_data) >= 13:
            width, height, bit_depth, color_type = struct.unpack(">IIBB", chunk_data[:10])
        elif ctype == b"IDAT":
            idat_parts.append(chunk_data)
        elif ctype == b"IEND":
            break

    if bit_depth != 8 or color_type not in (2, 6) or width <= 0 or height <= 0:
        return None
    bpp = 3 if color_type == 2 else 4
    stride = width * bpp
    try:
        decompressed = zlib.decompress(b"".join(idat_parts))
    except zlib.error:
        return None
    if len(decompressed) < height * (stride + 1):
        return None

    x0 = max(0, min(width - 1, box[0]))
    y0 = max(0, min(height - 1, box[1]))
    x1 = max(x0 + 1, min(width, box[2]))
    y1 = max(y0 + 1, min(height, box[3]))

    prev_row = bytearray(stride)
    total_r = total_g = total_b = count = 0
    step = 4

    def paeth(a: int, b: int, c: int) -> int:
        p = a + b - c
        pa, pb, pc = abs(p - a), abs(p - b), abs(p - c)
        if pa <= pb and pa <= pc:
            return a
        if pb <= pc:
            return b
        return c

    idx = 0
    for y in range(height):
        ftype = decompressed[idx]
        idx += 1
        src = decompressed[idx : idx + stride]
        idx += stride
        row = bytearray(stride)
        if ftype == 0:
            row[:] = src
        elif ftype == 1:
            for i in range(stride):
                left = row[i - bpp] if i >= bpp else 0
                row[i] = (src[i] + left) & 0xFF
        elif ftype == 2:
            for i in range(stride):
                row[i] = (src[i] + prev_row[i]) & 0xFF
        elif ftype == 3:
            for i in range(stride):
                left = row[i - bpp] if i >= bpp else 0
                up = prev_row[i]
                row[i] = (src[i] + ((left + up) >> 1)) & 0xFF
        elif ftype == 4:
            for i in range(stride):
                left = row[i - bpp] if i >= bpp else 0
                up = prev_row[i]
                up_left = prev_row[i - bpp] if i >= bpp else 0
                row[i] = (src[i] + paeth(left, up, up_left)) & 0xFF
        else:
            return None

        if y0 <= y < y1 and (y - y0) % step == 0:
            for x in range(x0, x1, step):
                off = x * bpp
                total_r += row[off]
                total_g += row[off + 1]
                total_b += row[off + 2]
                count += 1
        prev_row = row

    if count == 0:
        return None
    return round(total_r / count, 1), round(total_g / count, 1), round(total_b / count, 1)


def screencap(out_dir: Path, name: str) -> Path:
    dest = out_dir / name
    proc = subprocess.run(["adb", "exec-out", "screencap", "-p"], capture_output=True, timeout=30)
    if proc.returncode == 0 and proc.stdout.startswith(b"\x89PNG"):
        dest.write_bytes(proc.stdout)
    return dest


def dump_ui(out_dir: Path, name: str) -> ET.Element | None:
    remote = "/data/local/tmp/uidump.xml"
    adb(["shell", f"uiautomator dump {shlex.quote(remote)}"], timeout=30)
    res = adb(["shell", f"cat {shlex.quote(remote)}"], timeout=20)
    xml_text = res.stdout.strip()
    start = xml_text.find("<hierarchy")
    if start < 0:
        return None
    xml_text = xml_text[start:]
    (out_dir / name).write_text(xml_text, encoding="utf-8")
    try:
        return ET.fromstring(xml_text)
    except ET.ParseError:
        return None


def parse_bounds(bounds_str: str) -> tuple[int, int, int, int] | None:
    m = re.match(r"^\[(\d+),(\d+)\]\[(\d+),(\d+)\]$", bounds_str or "")
    if not m:
        return None
    return int(m.group(1)), int(m.group(2)), int(m.group(3)), int(m.group(4))


def center(bounds: tuple[int, int, int, int]) -> tuple[int, int]:
    return (bounds[0] + bounds[2]) // 2, (bounds[1] + bounds[3]) // 2


def find_node(
    root: ET.Element | None,
    *,
    text: str | None = None,
    text_contains: str | None = None,
    desc: str | None = None,
    desc_contains: str | None = None,
    res_id_contains: str | None = None,
) -> tuple[ET.Element, tuple[int, int, int, int]] | None:
    if root is None:
        return None
    for node in root.iter("node"):
        t = node.attrib.get("text", "")
        d = node.attrib.get("content-desc", "")
        r = node.attrib.get("resource-id", "")
        if text is not None and t != text:
            continue
        if text_contains is not None and text_contains.lower() not in t.lower():
            continue
        if desc is not None and d != desc:
            continue
        if desc_contains is not None and desc_contains.lower() not in d.lower():
            continue
        if res_id_contains is not None and res_id_contains not in r:
            continue
        b = parse_bounds(node.attrib.get("bounds", ""))
        if b is not None and b[2] > b[0] and b[3] > b[1]:
            return node, b
    return None


def has_text(root: ET.Element | None, substring: str) -> bool:
    if root is None:
        return False
    target = substring.lower()
    for node in root.iter("node"):
        if target in node.attrib.get("text", "").lower():
            return True
        if target in node.attrib.get("content-desc", "").lower():
            return True
    return False


def parse_monochrome_media_session(
    media_text: str,
    pkg: str = PKG,
    observed_at_ms: int | None = None,
) -> dict[str, object]:
    """Parses the Monochrome MediaSession block from `dumpsys media_session`."""
    lines = media_text.splitlines()
    in_mono = False
    session_tag: str | None = None
    session_state: str | None = None
    session_state_name: str | None = None
    session_state_code: int | None = None
    session_pos_ms: int | None = None
    session_speed: float | None = None
    session_updated_ms: int | None = None
    session_active: bool | None = None
    session_desc: str | None = None

    session_header_re = re.compile(r"^\s{2,6}([a-zA-Z0-9_.]+)/[^\s]+\s*\(userId=")
    pkg_re = re.compile(r"\bpackage=([^\s,]+)")
    inner_state_re = re.compile(r"PlaybackState\s*\{[^}]*\bstate=([A-Za-z_]+(?:\(\d+\))?|\d+)")
    pos_re = re.compile(r"\bposition=(-?\d+)")
    speed_re = re.compile(r"\bspeed=([-+]?\d+(?:\.\d+)?)")
    updated_re = re.compile(r"\bupdated=(-?\d+)")
    desc_re = re.compile(r"\bdescription=(.+)$")

    for line in lines:
        hdr = session_header_re.match(line)
        if hdr:
            if in_mono and session_state is not None:
                break
            in_mono = hdr.group(1) == pkg
            if in_mono:
                session_tag = line.strip()
                session_state = None
                session_state_name = None
                session_state_code = None
                session_pos_ms = None
                session_speed = None
                session_updated_ms = None
                session_active = None
                session_desc = None
            continue

        pm = pkg_re.search(line)
        if pm:
            found_pkg = pm.group(1)
            if in_mono and found_pkg != pkg and session_state is not None:
                break
            in_mono = found_pkg == pkg
            if in_mono:
                session_state = None
                session_state_name = None
                session_state_code = None
                session_pos_ms = None
                session_speed = None
                session_updated_ms = None
                session_active = None
                session_desc = None
            continue

        if "UserRecords" in line or "Sessions Stack" in line:
            if in_mono and session_state is not None:
                break
            in_mono = False
            continue

        if not in_mono:
            continue

        if "active=" in line:
            am = re.search(r"\bactive=(true|false)", line)
            if am:
                session_active = am.group(1) == "true"

        if "metadata:" in line:
            dm = desc_re.search(line)
            if dm:
                session_desc = dm.group(1).strip()

        sm = inner_state_re.search(line)
        if sm:
            raw_state = sm.group(1)
            session_state = raw_state
            code_m = re.match(r"([A-Za-z_]+)\((\d+)\)$", raw_state)
            if code_m:
                session_state_name = code_m.group(1).upper()
                session_state_code = int(code_m.group(2))
            elif raw_state.isdigit():
                session_state_code = int(raw_state)
                session_state_name = {
                    0: "NONE",
                    1: "STOPPED",
                    2: "PAUSED",
                    3: "PLAYING",
                    6: "BUFFERING",
                }.get(session_state_code, raw_state)
            else:
                session_state_name = raw_state.upper()
            pos_m = pos_re.search(line)
            if pos_m:
                session_pos_ms = int(pos_m.group(1))
            sp_m = speed_re.search(line)
            if sp_m:
                session_speed = float(sp_m.group(1))
            up_m = updated_re.search(line)
            if up_m:
                session_updated_ms = int(up_m.group(1))

    obs_ms = observed_at_ms if observed_at_ms is not None else int(time.monotonic() * 1000)
    return {
        "found": in_mono or session_state is not None,
        "session_tag": session_tag,
        "state": session_state,
        "state_name": session_state_name,
        "state_code": session_state_code,
        "position_ms": session_pos_ms,
        "speed": session_speed,
        "updated_ms": session_updated_ms,
        "observed_at_ms": obs_ms,
        "active": session_active,
        "metadata_desc": session_desc,
    }


def evaluate_playback_advancement(
    play_samples: list[dict[str, object]],
    *,
    pause_samples: list[dict[str, object]] | None = None,
    expected_track_desc: str | None = None,
    play_dispatched: bool = True,
    fgs_owned: bool = True,
    controller_survived: bool = True,
    paused_verified: bool = True,
    max_track_ms: int = 115000,
) -> dict[str, object]:
    """
    Verifies real playback position advancement without position extrapolation.

    Accepts either:
    - Fresh advancing PLAYING samples (`last_pos > first_pos`, fresh `updated_ms` when present), or
    - When Android MediaSession holds a stale cached PLAYING sample (`updated_ms` unchanged across
      the poll window), authoritative PAUSED samples proving real progression (`pause_pos > first_pos`,
      `pause_updated > first_updated`, same session/track, and independent Play/FGS/Pause proof).
    """
    valid_play = [
        s
        for s in play_samples
        if (s.get("state_name") == "PLAYING" or s.get("state_code") == 3)
        and isinstance(s.get("position_ms"), int)
    ]
    if len(valid_play) < 2:
        return {"advanced": False, "reason": "insufficient_playing_samples"}

    first = valid_play[0]
    last = valid_play[-1]
    p1 = int(first["position_ms"])  # type: ignore[arg-type]
    p2 = int(last["position_ms"])  # type: ignore[arg-type]
    u1 = first.get("updated_ms")
    u2 = last.get("updated_ms")

    all_samples = list(valid_play) + [s for s in (pause_samples or []) if s.get("found")]
    session_tags = {s.get("session_tag") for s in all_samples if s.get("session_tag")}
    if len(session_tags) > 1:
        return {"advanced": False, "reason": "session_changed", "first_pos": p1, "last_pos": p2}

    if expected_track_desc:
        for s in all_samples:
            desc = s.get("metadata_desc")
            if desc is not None and expected_track_desc not in str(desc):
                return {"advanced": False, "reason": "track_mismatch", "first_pos": p1, "last_pos": p2}

    if p2 >= max_track_ms:
        return {"advanced": False, "reason": "near_or_past_end_of_track", "first_pos": p1, "last_pos": p2}

    fresh_play_update = (
        isinstance(u1, int) and isinstance(u2, int) and u2 > u1
    )
    stale_cached_play = (
        isinstance(u1, int) and isinstance(u2, int) and u2 == u1 and p2 == p1
    )

    if p2 > p1 and (fresh_play_update or u1 is None or u2 is None):
        return {
            "advanced": True,
            "reason": "fresh_playing_advance",
            "playing_stale": False,
            "stalled": False,
            "first_pos": p1,
            "last_pos": p2,
        }

    if fresh_play_update and p2 <= p1:
        return {
            "advanced": False,
            "reason": "stalled_playing_fresh_timestamp",
            "playing_stale": False,
            "stalled": True,
            "first_pos": p1,
            "last_pos": p2,
        }

    if not stale_cached_play and p2 <= p1:
        return {
            "advanced": False,
            "reason": "playing_position_not_advancing",
            "playing_stale": False,
            "stalled": True,
            "first_pos": p1,
            "last_pos": p2,
        }

    # Playing samples had identical cached updated_ms and position_ms; check authoritative PAUSED fallback.
    if not (play_dispatched and fgs_owned and controller_survived and paused_verified):
        return {
            "advanced": False,
            "reason": "stale_playing_missing_independent_lifecycle_proof",
            "playing_stale": True,
            "stalled": False,
            "first_pos": p1,
            "last_pos": p2,
        }

    valid_pause = [
        s
        for s in (pause_samples or [])
        if (s.get("state_name") == "PAUSED" or s.get("state_code") == 2)
        and isinstance(s.get("position_ms"), int)
    ]
    if len(valid_pause) < 2:
        return {
            "advanced": False,
            "reason": "stale_playing_without_pause_samples",
            "playing_stale": True,
            "stalled": False,
            "first_pos": p1,
            "last_pos": p2,
        }

    pa1 = valid_pause[0]
    pa2 = valid_pause[-1]
    pp1 = int(pa1["position_ms"])  # type: ignore[arg-type]
    pp2 = int(pa2["position_ms"])  # type: ignore[arg-type]
    pu1 = pa1.get("updated_ms")
    if pp1 > p1 and pp2 < max_track_ms and abs(pp2 - pp1) <= 50 and (not isinstance(u1, int) or not isinstance(pu1, int) or pu1 > u1):
        return {
            "advanced": True,
            "reason": "paused_position_fallback",
            "playing_stale": True,
            "stalled": False,
            "first_pos": p1,
            "last_pos": p2,
            "pause_pos": pp1,
        }

    return {
        "advanced": False,
        "reason": "stalled_at_pause",
        "playing_stale": True,
        "stalled": True,
        "first_pos": p1,
        "last_pos": p2,
        "pause_pos": pp1,
    }


def parse_monochrome_media_state(media_text: str, pkg: str = PKG) -> tuple[str | None, int | None]:
    parsed = parse_monochrome_media_session(media_text, pkg=pkg)
    return parsed["state"], parsed["position_ms"]  # type: ignore[return-value]


def is_expanded_player(root: ET.Element | None, expected_track: str | None = None) -> bool:
    """Detects Monochrome's full expanded Now Playing sheet using stable UI controls."""
    if root is None:
        return False
    has_close = find_node(root, desc="Close") is not None
    has_header = has_text(root, "PLAYING FROM")
    control_hits = sum(
        1
        for label in ("Shuffle", "Repeat", "Lyrics", "Queue")
        if has_text(root, label)
    )
    if not (has_close and (has_header or control_hits >= 3) and control_hits >= 2):
        return False
    if expected_track is not None and not has_text(root, expected_track):
        return False
    return True


def wait_for(predicate, timeout_s: float = 15.0, interval_s: float = 0.5):
    deadline = time.monotonic() + timeout_s
    last = None
    while time.monotonic() < deadline:
        last = predicate()
        if last:
            return last
        time.sleep(interval_s)
    return last


def get_pid() -> str:
    return adb(["shell", f"pidof {shlex.quote(PKG)}"]).stdout.strip()


def dumpsys_appwidget() -> str:
    return adb(["shell", "dumpsys", "appwidget"]).stdout


def parse_bound_widgets(dumpsys_text: str) -> list[dict]:
    """Parses bound AppWidget records strictly from the `Widgets:` section of `dumpsys appwidget`."""
    widgets: list[dict] = []
    in_widgets = False
    current: dict | None = None

    for line in dumpsys_text.splitlines():
        if re.match(r"^Widgets:\s*$", line):
            in_widgets = True
            continue
        if in_widgets and re.match(r"^(?:Hosts|Grants|Packages|Providers):", line):
            break
        if not in_widgets:
            continue

        m_hdr = re.match(r"^\s*\[\d+\]\s+id=(\d+)", line)
        if m_hdr:
            if current is not None:
                widgets.append(current)
            current = {"id": int(m_hdr.group(1)), "host_pkg": "", "host_id": "", "provider": ""}
            continue

        if current is None:
            continue

        m_host = re.search(r"host=HostId\{[^}]*hostId:(\d+)[^}]*pkg:([^\s}]+)", line)
        if m_host:
            current["host_id"] = m_host.group(1)
            current["host_pkg"] = m_host.group(2)

        m_prov = re.search(r"provider=ProviderId\{[^}]*cmp:ComponentInfo\{([^}]+)\}", line)
        if m_prov:
            current["provider"] = m_prov.group(1)

    if current is not None:
        widgets.append(current)
    return widgets


def get_bound_widget_ids(dumpsys_text: str) -> dict[str, list[int]]:
    """Extracts bound appWidgetIds per Monochrome provider strictly from `Widgets:`."""
    ids: dict[str, list[int]] = {"wide": [], "compact": []}
    for w in parse_bound_widgets(dumpsys_text):
        prov = w.get("provider", "")
        if "NowPlayingWideWidgetProvider" in prov:
            ids["wide"].append(w["id"])
        elif "NowPlayingCompactWidgetProvider" in prov:
            ids["compact"].append(w["id"])
    return ids


def count_bound_providers(dumpsys_text: str) -> tuple[int, int]:
    ids = get_bound_widget_ids(dumpsys_text)
    return len(ids["wide"]), len(ids["compact"])


def get_launcher_bound_widgets(dumpsys_text: str, provider_substring: str) -> list[dict]:
    return [
        w
        for w in parse_bound_widgets(dumpsys_text)
        if provider_substring in w.get("provider", "")
        and ("launcher" in w.get("host_pkg", "").lower() or w.get("host_pkg", "") == "")
    ]


def collect_workspace_widgets(root: ET.Element | None) -> list[dict]:
    """Collects non-QSB AppWidgetHostView/LauncherAppWidgetHostView widgets rendered on workspace."""
    if root is None:
        return []
    found: list[dict] = []
    for node in root.iter("node"):
        cls = node.attrib.get("class", "")
        rid = node.attrib.get("resource-id", "")
        if ("AppWidgetHostView" in cls) and ("qsb_widget" not in rid):
            b = parse_bounds(node.attrib.get("bounds", ""))
            if b is None or b[2] <= b[0] or b[3] <= b[1]:
                continue
            texts = [
                n.attrib.get("text", "").strip()
                for n in node.iter("node")
                if n.attrib.get("text", "").strip()
            ]
            descs = [
                n.attrib.get("content-desc", "").strip()
                for n in node.iter("node")
                if n.attrib.get("content-desc", "").strip()
            ]
            found.append({"class": cls.split(".")[-1], "bounds": b, "texts": texts, "descs": descs})
    return found


def classify_workspace_widget(widget_node: dict) -> str:
    descs = widget_node.get("descs", [])
    if "Now Playing Artwork" in descs:
        return "compact"
    if "Now Playing" in descs:
        return "wide"
    b = widget_node["bounds"]
    w = b[2] - b[0]
    h = b[3] - b[1]
    return "wide" if w > 500 or w > h else "compact"


def check_both_widgets_show_fixture(
    root: ET.Element | None,
    expected_title_prefix: str,
    expected_artist_prefix: str,
    *,
    expect_compact: bool = True,
) -> tuple[bool, list[dict]]:
    """Verifies that placed Monochrome wide (and compact if expected) widgets display expected metadata."""
    widgets = collect_workspace_widgets(root)
    by_kind: dict[str, list[dict]] = {"wide": [], "compact": []}
    for w in widgets:
        by_kind[classify_workspace_widget(w)].append(w)

    def matches(w: dict) -> bool:
        joined = " | ".join(w.get("texts", []))
        return (
            expected_title_prefix.lower() in joined.lower()
            and expected_artist_prefix.lower() in joined.lower()
        )

    wide_ok = any(matches(w) for w in by_kind["wide"])
    compact_ok = True if not expect_compact else any(matches(w) for w in by_kind["compact"])
    return (wide_ok and compact_ok), widgets


def analyze_workspace(root: ET.Element | None) -> dict:
    """
    Inspects Launcher3 workspace XML hierarchy to identify workspace bounds, grid geometry,
    QSB search bar, app icons, existing widgets, hotseat, and free cell footprints.
    """
    grid_bounds = (23, 156, 1057, 2043)
    workspace_bounds = (0, 128, 1080, 2071)
    hotseat_bounds = (0, 2106, 1080, 2400)
    obstacles: list[dict] = []

    if root is not None:
        ws_node = find_node(root, res_id_contains="workspace")
        if ws_node is not None:
            workspace_bounds = ws_node[1]
            for child in ws_node[0].iter("node"):
                cls = child.attrib.get("class", "")
                if cls.endswith("ViewGroup"):
                    b = parse_bounds(child.attrib.get("bounds", ""))
                    if b and (b[2] - b[0]) >= 900 and (b[3] - b[1]) >= 1500 and (b[2] - b[0]) < 1070:
                        grid_bounds = b
                        break
        hs_node = find_node(root, res_id_contains="hotseat")
        if hs_node is not None:
            hotseat_bounds = hs_node[1]

        parent_map = {child: parent for parent in root.iter("node") for child in parent}

        def under_res(node: ET.Element, suffix: str) -> bool:
            cur: ET.Element | None = node
            while cur is not None:
                if suffix in cur.attrib.get("resource-id", ""):
                    return True
                cur = parent_map.get(cur)
            return False

        def under_widget_host(node: ET.Element) -> bool:
            cur: ET.Element | None = parent_map.get(node)
            while cur is not None:
                if "AppWidgetHostView" in cur.attrib.get("class", ""):
                    return True
                cur = parent_map.get(cur)
            return False

        for node in root.iter("node"):
            if under_res(node, "hotseat"):
                continue
            cls = node.attrib.get("class", "")
            rid = node.attrib.get("resource-id", "")
            b = parse_bounds(node.attrib.get("bounds", ""))
            if b is None or b[2] <= b[0] or b[3] <= b[1]:
                continue

            if "search_container_workspace" in rid or "qsb_widget" in rid:
                obstacles.append({"kind": "search_widget", "label": "qsb_widget", "bounds": b})
            elif "AppWidgetHostView" in cls and "qsb_widget" not in rid:
                texts = [n.attrib.get("text", "") for n in node.iter("node") if n.attrib.get("text")]
                obstacles.append({"kind": "placed_widget", "label": ", ".join(texts) or cls.split(".")[-1], "bounds": b})
            elif cls.endswith("TextView") and not under_widget_host(node):
                label = node.attrib.get("text", "") or node.attrib.get("content-desc", "")
                if label and b[1] >= grid_bounds[1] - 20 and b[3] <= hotseat_bounds[1]:
                    obstacles.append({"kind": "app_icon", "label": label, "bounds": b})

    deduped: list[dict] = []
    seen_boxes: set[tuple[str, tuple[int, int, int, int]]] = set()
    for ob in obstacles:
        key = (ob["kind"], ob["bounds"])
        if key not in seen_boxes:
            seen_boxes.add(key)
            deduped.append(ob)

    cols, rows = 5, 5
    gx0, gy0, gx1, gy1 = grid_bounds
    cell_w = (gx1 - gx0) / cols
    cell_h = (gy1 - gy0) / rows
    pad = 14
    occupancy: list[list[bool]] = []
    for r in range(rows):
        row_occ = []
        cy0 = gy0 + r * cell_h + pad
        cy1 = gy0 + (r + 1) * cell_h - pad
        for c in range(cols):
            cx0 = gx0 + c * cell_w + pad
            cx1 = gx0 + (c + 1) * cell_w - pad
            occupied = any(
                ob["bounds"][0] < cx1 and ob["bounds"][2] > cx0 and ob["bounds"][1] < cy1 and ob["bounds"][3] > cy0
                for ob in deduped
            )
            row_occ.append(occupied)
        occupancy.append(row_occ)

    return {
        "workspace_bounds": workspace_bounds,
        "grid_bounds": grid_bounds,
        "hotseat_bounds": hotseat_bounds,
        "cols": cols,
        "rows": rows,
        "cell_w": cell_w,
        "cell_h": cell_h,
        "obstacles": deduped,
        "occupancy": occupancy,
    }


def find_free_footprints(ws_info: dict, span_cols: int, span_rows: int) -> list[dict]:
    """Finds all contiguous unoccupied `span_cols x span_rows` regions in the workspace grid."""
    occ = ws_info["occupancy"]
    rows = ws_info["rows"]
    cols = ws_info["cols"]
    gx0, gy0, _, _ = ws_info["grid_bounds"]
    cw = ws_info["cell_w"]
    ch = ws_info["cell_h"]
    regions: list[dict] = []

    for r in range(rows - span_rows + 1):
        for c in range(cols - span_cols + 1):
            free = all(
                not occ[rr][cc]
                for rr in range(r, r + span_rows)
                for cc in range(c, c + span_cols)
            )
            if free:
                bx0 = int(round(gx0 + c * cw))
                by0 = int(round(gy0 + r * ch))
                bx1 = int(round(gx0 + (c + span_cols) * cw))
                by1 = int(round(gy0 + (r + span_rows) * ch))
                regions.append(
                    {
                        "col": c,
                        "row": r,
                        "cols": span_cols,
                        "rows": span_rows,
                        "bounds": (bx0, by0, bx1, by1),
                        "center": ((bx0 + bx1) // 2, (by0 + by1) // 2),
                    }
                )
    return regions


def choose_drop_candidates(ws_info: dict, span_cols: int, span_rows: int, preferred_points: list[tuple[int, int]]) -> list[dict]:
    """Ranks unoccupied workspace drop targets using exact footprint calculation."""
    regions = find_free_footprints(ws_info, span_cols, span_rows)
    candidates: list[dict] = []
    seen: set[tuple[int, int]] = set()

    occ = ws_info["occupancy"]
    gx0, gy0, gx1, _ = ws_info["grid_bounds"]
    ch = ws_info["cell_h"]
    for r in range(ws_info["rows"] - span_rows + 1):
        if span_cols == 4 and all(not occ[rr][cc] for rr in range(r, r + span_rows) for cc in range(ws_info["cols"])):
            by0 = int(round(gy0 + r * ch))
            by1 = int(round(gy0 + (r + span_rows) * ch))
            center_pt = ((gx0 + gx1) // 2, (by0 + by1) // 2)
            if center_pt not in seen:
                seen.add(center_pt)
                candidates.append(
                    {
                        "point": center_pt,
                        "footprint": (gx0, by0, gx1, by1),
                        "reason": f"centered_band_rows_{r}_{r+span_rows-1}",
                        "page": 1,
                    }
                )

    for reg in regions:
        bx0, by0, bx1, by1 = reg["bounds"]
        for px, py in preferred_points:
            if (bx0 + 60) <= px <= (bx1 - 60) and (by0 + 120) <= py <= (by1 - 120):
                if (px, py) not in seen:
                    seen.add((px, py))
                    candidates.append(
                        {
                            "point": (px, py),
                            "footprint": reg["bounds"],
                            "reason": f"preferred_inside_free_{reg['col']}_{reg['row']}",
                            "page": 1,
                        }
                    )

    for reg in regions:
        pt = reg["center"]
        if pt not in seen:
            seen.add(pt)
            candidates.append(
                {
                    "point": pt,
                    "footprint": reg["bounds"],
                    "reason": f"free_footprint_col{reg['col']}_row{reg['row']}",
                    "page": 1,
                }
            )

    if not candidates:
        gx0, gy0, gx1, _ = ws_info["grid_bounds"]
        candidates.append(
            {
                "point": ((gx0 + gx1) // 2, int(gy0 + 1.5 * ws_info["cell_h"])),
                "footprint": ws_info["grid_bounds"],
                "reason": "page2_fallback",
                "page": 2,
            }
        )
    return candidates


def go_home_ready(out_dir: Path, dump_name: str = "ui-home.xml", page: int = 1) -> ET.Element | None:
    adb(["shell", "input", "keyevent", "KEYCODE_HOME"])
    root = wait_for(
        lambda: dump_ui(out_dir, dump_name)
        if "launcher" in adb(["shell", "dumpsys", "window", "displays"]).stdout.lower()
        or "launcher" in adb(["shell", "dumpsys", "activity", "activities"]).stdout.lower()
        else None,
        timeout_s=10.0,
        interval_s=0.5,
    )
    if page > 1 and root is not None:
        for _ in range(page - 1):
            adb(["shell", "input", "swipe", "920", "1100", "160", "1100", "350"])
            time.sleep(0.4)
        root = dump_ui(out_dir, f"{Path(dump_name).stem}-p{page}.xml")
    return root


def extract_widget_cell_preview(root: ET.Element | None, label: str) -> dict | None:
    """Matches exact `widget_name` text == `label`, finds its enclosing `WidgetCell`, and returns preview bounds."""
    if root is None:
        return None

    parent_map = {child: parent for parent in root.iter("node") for child in parent}

    def find_preview_in_subtree(container: ET.Element, lbl_bounds: tuple[int, int, int, int]) -> tuple[ET.Element, tuple[int, int, int, int]] | None:
        for n in container.iter("node"):
            rid = n.attrib.get("resource-id", "")
            if rid.endswith("widget_preview_container"):
                pb = parse_bounds(n.attrib.get("bounds", ""))
                if pb and pb[2] > pb[0] and pb[3] > pb[1]:
                    return n, pb
        for n in container.iter("node"):
            if n.attrib.get("long-clickable") == "true":
                pb = parse_bounds(n.attrib.get("bounds", ""))
                if pb and pb[2] > pb[0] and pb[3] > pb[1] and pb[3] <= lbl_bounds[1] + 20:
                    return n, pb
        return None

    for cell in root.iter("node"):
        if not cell.attrib.get("class", "").endswith("WidgetCell"):
            continue
        label_node = None
        label_bounds = None
        dims_text = ""
        for child in cell.iter("node"):
            rid = child.attrib.get("resource-id", "")
            txt = child.attrib.get("text", "")
            if rid.endswith("widget_name") and txt == label:
                b = parse_bounds(child.attrib.get("bounds", ""))
                if b and b[2] > b[0] and b[3] > b[1]:
                    label_node, label_bounds = child, b
            elif rid.endswith("widget_dims") and txt:
                dims_text = txt
        if label_node is None or label_bounds is None:
            continue

        preview = find_preview_in_subtree(cell, label_bounds)
        if preview is None:
            continue
        pnode, pbounds = preview
        return {
            "label": label,
            "dims": dims_text,
            "cell_class": cell.attrib.get("class", "").split(".")[-1],
            "cell_bounds": parse_bounds(cell.attrib.get("bounds", "")),
            "label_bounds": label_bounds,
            "preview_res_id": pnode.attrib.get("resource-id", ""),
            "preview_class": pnode.attrib.get("class", "").split(".")[-1],
            "preview_bounds": pbounds,
            "preview_center": center(pbounds),
            "clickable": pnode.attrib.get("clickable", ""),
            "long_clickable": pnode.attrib.get("long-clickable", ""),
        }

    for n in root.iter("node"):
        if n.attrib.get("resource-id", "").endswith("widget_name") and n.attrib.get("text", "") == label:
            lb = parse_bounds(n.attrib.get("bounds", ""))
            if not lb:
                continue
            cur = parent_map.get(n)
            while cur is not None:
                names_in_cur = [
                    x.attrib.get("text", "")
                    for x in cur.iter("node")
                    if x.attrib.get("resource-id", "").endswith("widget_name")
                ]
                if len(names_in_cur) > 1:
                    break
                preview = find_preview_in_subtree(cur, lb)
                if preview is not None:
                    pnode, pbounds = preview
                    return {
                        "label": label,
                        "dims": "",
                        "cell_class": cur.attrib.get("class", "").split(".")[-1],
                        "cell_bounds": parse_bounds(cur.attrib.get("bounds", "")),
                        "label_bounds": lb,
                        "preview_res_id": pnode.attrib.get("resource-id", ""),
                        "preview_class": pnode.attrib.get("class", "").split(".")[-1],
                        "preview_bounds": pbounds,
                        "preview_center": center(pbounds),
                        "clickable": pnode.attrib.get("clickable", ""),
                        "long_clickable": pnode.attrib.get("long-clickable", ""),
                    }
                cur = parent_map.get(cur)
    return None


def find_widget_in_picker(out_dir: Path, label: str, tag: str, page: int = 1) -> dict | None:
    """Opens Launcher3 widget picker, expands/searches Monochrome, and returns the verified preview target."""
    home_root = go_home_ready(out_dir, f"ui-pre-picker-{tag}.xml", page=page)
    if home_root is None:
        return None

    adb(["shell", "input", "swipe", "120", "1300", "120", "1300", "1100"])
    widgets_btn = wait_for(lambda: find_node(dump_ui(out_dir, f"ui-menu-{tag}.xml"), text="Widgets"), timeout_s=6.0)
    if not widgets_btn:
        return None
    wx, wy = center(widgets_btn[1])
    adb(["shell", "input", "tap", str(wx), str(wy)])

    picker = wait_for(lambda: dump_ui(out_dir, f"ui-picker-{tag}-0.xml"), timeout_s=6.0)
    if picker is None:
        return None

    search_node = find_node(picker, text_contains="Search widgets") or find_node(picker, res_id_contains="widgets_search_bar")
    if search_node is not None:
        sx, sy = center(search_node[1])
        adb(["shell", "input", "tap", str(sx), str(sy)])
        adb(["shell", "input", "text", "Monochrome"])
        picker = wait_for(
            lambda: (lambda r: r if has_text(r, "Monochrome") or has_text(r, label) else None)(
                dump_ui(out_dir, f"ui-picker-{tag}-search.xml")
            ),
            timeout_s=6.0,
        )

    for attempt in range(8):
        if picker is None:
            picker = dump_ui(out_dir, f"ui-picker-{tag}-{attempt}.xml")

        cell_info = extract_widget_cell_preview(picker, label)
        if cell_info is None:
            mono_header = find_node(picker, text="Monochrome")
            if mono_header is not None:
                hx, hy = center(mono_header[1])
                adb(["shell", "input", "tap", str(hx), str(hy)])
                picker = dump_ui(out_dir, f"ui-picker-{tag}-exp-{attempt}.xml")
                cell_info = extract_widget_cell_preview(picker, label)

        if cell_info is not None:
            px0, py0, px1, py1 = cell_info["preview_bounds"]
            if py0 >= 320 and py1 <= 2200 and (py1 - py0) >= 80:
                return cell_info

        adb(["shell", "input", "swipe", "540", "1750", "540", "900", "450"])
        picker = dump_ui(out_dir, f"ui-picker-{tag}-scroll-{attempt}.xml")
    return None


def handle_confirmation_dialog(out_dir: Path, tag: str, attempt_idx: int) -> str | None:
    """Checks for an AppWidget confirmation/permission dialog after drop and accepts it if shown."""
    ui = dump_ui(out_dir, f"ui-post-drop-{tag}-a{attempt_idx}.xml")
    if ui is None:
        return None
    for btn_text in ("Add automatically", "Add", "Allow", "Create", "OK"):
        node = find_node(ui, text=btn_text)
        if node is not None:
            screencap(out_dir, f"dialog-{tag}-a{attempt_idx}.png")
            bx, by = center(node[1])
            adb(["shell", "input", "tap", str(bx), str(by)])
            return btn_text
    return None


def add_widget_from_picker(
    out_dir: Path,
    label: str,
    provider_substring: str,
    span_cols: int,
    span_rows: int,
    preferred_points: list[tuple[int, int]],
    tag: str,
    diag_log: list[str],
    *,
    capture_picker: bool = False,
) -> tuple[bool, dict]:
    """
    Analyzes workspace free cells, opens picker, locates the target WidgetCell's
    `widget_preview_container`, executes `adb shell input draganddrop`, confirms placement,
    and verifies a new bound widget ID in `dumpsys appwidget` plus workspace UI presence.
    """
    home_before = go_home_ready(out_dir, f"ui-ws-before-{tag}.xml")
    ws_info = analyze_workspace(home_before)
    candidates = choose_drop_candidates(ws_info, span_cols, span_rows, preferred_points)
    before_aw = dumpsys_appwidget()
    before_widgets = get_launcher_bound_widgets(before_aw, provider_substring)
    before_ids = {w["id"] for w in before_widgets}

    diag_log.append(f"=== Placement attempt for {label!r} ({provider_substring}) tag={tag} ===")
    diag_log.append(f"Workspace grid_bounds={ws_info['grid_bounds']}, hotseat={ws_info['hotseat_bounds']}")
    diag_log.append(f"Obstacles before: {ws_info['obstacles']}")
    diag_log.append(f"Occupancy grid (5x5): {ws_info['occupancy']}")
    diag_log.append(f"Candidate drop targets: {candidates}")
    diag_log.append(f"Bound launcher widgets before: {before_widgets}")

    attempt_limit = min(3, max(1, len(candidates)))
    for idx in range(attempt_limit):
        cand = candidates[idx]
        target_page = cand["page"]
        cell_info = find_widget_in_picker(out_dir, label, f"{tag}-a{idx}", page=target_page)
        if cell_info is None:
            diag_log.append(f"Attempt {idx}: widget preview not found in picker for label={label!r}")
            continue

        if capture_picker and idx == 0:
            screencap(out_dir, "02-widget-picker.png")
        screencap(out_dir, f"picker-{tag}-a{idx}-before.png")

        sx, sy = cell_info["preview_center"]
        dx, dy = cand["point"]
        cmd = ["shell", "input", "draganddrop", str(sx), str(sy), str(dx), str(dy), "1500"]
        diag_log.append(f"Attempt {idx}: matched={cell_info} | drop_cand={cand} | cmd=adb {' '.join(cmd)}")

        drag_res = adb(cmd, timeout=30)
        diag_log.append(
            f"Attempt {idx} draganddrop exit_code={drag_res.returncode}, "
            f"stdout={drag_res.stdout.strip()!r}, stderr={drag_res.stderr.strip()!r}"
        )

        time.sleep(0.8)
        dialog_clicked = handle_confirmation_dialog(out_dir, tag, idx)
        if dialog_clicked:
            diag_log.append(f"Attempt {idx}: clicked confirmation dialog button {dialog_clicked!r}")

        new_widget_holder: dict = {}

        def check_newly_bound():
            aw = dumpsys_appwidget()
            now_widgets = get_launcher_bound_widgets(aw, provider_substring)
            added = [w for w in now_widgets if w["id"] not in before_ids]
            if added:
                new_widget_holder["aw"] = aw
                new_widget_holder["widgets"] = now_widgets
                new_widget_holder["added"] = added
                return added
            return None

        added_list = wait_for(check_newly_bound, timeout_s=6.0, interval_s=0.5)
        after_aw = new_widget_holder.get("aw") or dumpsys_appwidget()
        (out_dir / f"appwidget-place-{tag}-a{idx}-after.txt").write_text(after_aw, encoding="utf-8")
        after_widgets = get_launcher_bound_widgets(after_aw, provider_substring)
        diag_log.append(f"Attempt {idx} bound launcher widgets after: {after_widgets}")

        if added_list:
            home_after = go_home_ready(out_dir, f"ui-ws-after-{tag}-a{idx}.xml", page=target_page)
            screencap(out_dir, f"ws-after-{tag}-a{idx}.png")
            ws_widgets = collect_workspace_widgets(home_after)
            diag_log.append(f"Attempt {idx} workspace AppWidgetHostView nodes: {ws_widgets}")
            if ws_widgets or has_text(home_after, "Nothing playing") or has_text(home_after, "Tap to open"):
                return True, {
                    "added": added_list,
                    "after_widgets": after_widgets,
                    "ws_widgets": ws_widgets,
                    "drop": cand,
                    "preview": cell_info,
                    "dialog": dialog_clicked,
                }
            diag_log.append(f"Attempt {idx}: bound in AppWidgetService ({added_list}) but workspace XML missing widget node")

        screencap(out_dir, f"picker-{tag}-a{idx}-fail.png")

    return False, {"before_widgets": before_widgets}


def push_file_run_as(
    local_path: Path,
    rel_app_path: str,
    diag_log: list[str] | None = None,
) -> bool:
    """
    Streams `local_path` directly into `PKG`'s private storage via `adb shell -T run-as`
    without crossing `/data/local/tmp`, then reads back bytes to verify size & SHA-256.
    """
    data = local_path.read_bytes()
    expected_sha256 = hashlib.sha256(data).hexdigest()
    expected_size = len(data)
    parent = os.path.dirname(rel_app_path) or "."

    write_cmd = f"mkdir -p {shlex.quote(parent)} && cat > {shlex.quote(rel_app_path)} && chmod 600 {shlex.quote(rel_app_path)}"
    res = run_as_exec(write_cmd, input_bytes=data, timeout=30)
    if res.returncode != 0:
        if diag_log is not None:
            diag_log.append(
                f"push_file_run_as WRITE FAIL rel={rel_app_path!r} rc={res.returncode} "
                f"stdout={res.stdout!r} stderr={res.stderr!r}"
            )
        return False

    read_cmd = f"cat {shlex.quote(rel_app_path)}"
    verify = run_as_exec(read_cmd, timeout=30)
    if verify.returncode != 0:
        if diag_log is not None:
            diag_log.append(
                f"push_file_run_as READBACK FAIL rel={rel_app_path!r} rc={verify.returncode} stderr={verify.stderr!r}"
            )
        return False

    actual_bytes = verify.stdout
    actual_size = len(actual_bytes)
    actual_sha256 = hashlib.sha256(actual_bytes).hexdigest()
    ok = actual_size == expected_size and actual_sha256 == expected_sha256
    if diag_log is not None:
        diag_log.append(
            f"push_file_run_as {'OK' if ok else 'HASH_MISMATCH'} rel={rel_app_path!r} "
            f"size={actual_size}/{expected_size} sha256={actual_sha256} expected={expected_sha256}"
        )
    return ok


def build_widget_prefs_xml(snapshot: dict | None, cleared_by_empty: bool = False) -> str:
    """Encodes `now_playing_widget.xml` matching `WidgetStateStore` + `WidgetSnapshotCodec`."""
    lines = ['<?xml version="1.0" encoding="utf-8" standalone="yes" ?>', "<map>"]
    if snapshot is not None:
        encoded = json.dumps(snapshot, separators=(",", ":"))
        lines.append(f'    <string name="snapshot">{escape(encoded)}</string>')
    lines.append(f'    <boolean name="cleared_by_empty" value="{"true" if cleared_by_empty else "false"}" />')
    lines.append("</map>\n")
    return "\n".join(lines)


def inject_widget_snapshot(
    out_dir: Path,
    snapshot: dict | None,
    cleared_by_empty: bool = False,
    diag_log: list[str] | None = None,
) -> bool:
    """Writes `shared_prefs/now_playing_widget.xml` via `run-as` and verifies stored XML + JSON."""
    xml_content = build_widget_prefs_xml(snapshot, cleared_by_empty=cleared_by_empty)
    xml_file = out_dir / "tmp_now_playing_widget.xml"
    xml_file.write_text(xml_content, encoding="utf-8")
    try:
        if not push_file_run_as(xml_file, f"shared_prefs/{PREFS_NAME}.xml", diag_log=diag_log):
            return False
    finally:
        xml_file.unlink(missing_ok=True)

    readback = run_as_exec(f"cat {shlex.quote(f'shared_prefs/{PREFS_NAME}.xml')}", timeout=20)
    if readback.returncode != 0:
        if diag_log is not None:
            diag_log.append(f"inject_widget_snapshot readback failed rc={readback.returncode}")
        return False

    try:
        prefs_root = ET.fromstring(readback.stdout.decode("utf-8"))
    except (UnicodeDecodeError, ET.ParseError) as exc:
        if diag_log is not None:
            diag_log.append(f"inject_widget_snapshot XML parse failed: {exc}")
        return False

    cleared_nodes = [n for n in prefs_root.findall("boolean") if n.attrib.get("name") == "cleared_by_empty"]
    expected_cleared_str = "true" if cleared_by_empty else "false"
    if not cleared_nodes or cleared_nodes[0].attrib.get("value") != expected_cleared_str:
        if diag_log is not None:
            diag_log.append("inject_widget_snapshot cleared_by_empty mismatch in readback")
        return False

    snap_nodes = [n for n in prefs_root.findall("string") if n.attrib.get("name") == "snapshot"]
    if snapshot is None:
        return len(snap_nodes) == 0
    if not snap_nodes or not snap_nodes[0].text:
        return False
    decoded = json.loads(snap_nodes[0].text)
    verified = decoded == snapshot
    if diag_log is not None:
        diag_log.append(f"inject_widget_snapshot XML/JSON verified={verified} title={decoded.get('title')!r}")
    return verified


def stop_app_process_cleanly(diag_log: list[str] | None = None) -> tuple[str, bool]:
    """Terminates the running Monochrome PID via `run-as kill -9` without force-stopping the package."""
    pid_before = get_pid()
    if not pid_before:
        return "", True
    target_pid = pid_before.split()[0]
    res = run_as_exec(f"kill -9 {int(target_pid)}", timeout=20)
    gone = bool(wait_for(lambda: get_pid() == "", timeout_s=6.0, interval_s=0.25))
    if diag_log is not None:
        diag_log.append(
            f"stop_app_process_cleanly pid={target_pid} kill_rc={res.returncode} "
            f"stderr={res.stderr!r} terminated={gone}"
        )
    return target_pid, gone


def start_widget_host_process(out_dir: Path, diag_log: list[str] | None = None) -> tuple[str, str]:
    """
    Triggers normal `MonoApp` cold start (via `ProfileInstallReceiver` broadcast, without launching
    `MainActivity` or empty `PlaybackService`) so `AppContainer.init` -> `WidgetHost.reconcilePresence()`
    -> `WidgetPlaybackObserver` reloads `WidgetStateStore` (`now_playing_widget.xml`) normally.
    Falls back to resizing/updating via Launcher3 if broadcast does not start the process.
    """
    cmd = f"am broadcast -a androidx.profileinstaller.action.SKIP_FILE -n {shlex.quote(PROFILE_RECEIVER)}"
    bc = adb_shell_cmd(cmd, timeout=20)
    new_pid = wait_for(lambda: get_pid() or None, timeout_s=8.0, interval_s=0.3) or ""
    if diag_log is not None:
        diag_log.append(
            f"start_widget_host_process broadcast rc={bc.returncode} stdout={bc.stdout.strip()!r} "
            f"stderr={bc.stderr.strip()!r} new_pid={new_pid!r}"
        )
    if new_pid:
        return new_pid, "profile_broadcast"

    # Fallback: wake AppWidgetService / Launcher3 widget options update without MainActivity.
    home = go_home_ready(out_dir, "ui-wake-fallback.xml")
    widgets = collect_workspace_widgets(home)
    if widgets:
        cx, cy = center(widgets[0]["bounds"])
        adb(["shell", "input", "swipe", str(cx), str(cy), str(cx), str(cy), "1000"])
        time.sleep(0.4)
        adb(["shell", "input", "keyevent", "KEYCODE_BACK"])
    new_pid = wait_for(lambda: get_pid() or None, timeout_s=6.0, interval_s=0.3) or ""
    if diag_log is not None:
        diag_log.append(f"start_widget_host_process launcher_fallback new_pid={new_pid!r}")
    return new_pid, "launcher_fallback"


def reload_fixture_without_main_activity(
    out_dir: Path,
    snapshot: dict,
    expected_title_prefix: str,
    expected_artist_prefix: str,
    tag: str,
    diag_log: list[str],
) -> tuple[bool, bool, ET.Element | None, list[dict]]:
    """
    1. Kills running app process cleanly so no stale in-memory SharedPreferences remains.
    2. Removes `files/resume.json` and writes `shared_prefs/now_playing_widget.xml`.
    3. Recreates `MonoApp` via `ProfileInstallReceiver` (preserving `WidgetPlaybackObserver` RESUME flow).
    4. Waits for BOTH wide & compact home-screen widgets to render the expected title & artist.
    """
    _, killed = stop_app_process_cleanly(diag_log)
    if not killed:
        return False, False, None, []

    rm_res = run_as_exec("rm -f files/resume.json", timeout=20)
    if rm_res.returncode != 0:
        diag_log.append(f"{tag}: rm -f files/resume.json failed rc={rm_res.returncode}")

    injected = inject_widget_snapshot(out_dir, snapshot, cleared_by_empty=False, diag_log=diag_log)
    if not injected:
        return False, False, None, []

    new_pid, trigger_kind = start_widget_host_process(out_dir, diag_log)
    if not new_pid:
        return True, False, None, []

    go_home_ready(out_dir, f"ui-{tag}-home.xml")
    matched_widgets_holder: dict = {}

    def both_widgets_updated():
        root = dump_ui(out_dir, f"ui-{tag}.xml")
        ok, widgets = check_both_widgets_show_fixture(root, expected_title_prefix, expected_artist_prefix)
        if ok:
            matched_widgets_holder["root"] = root
            matched_widgets_holder["widgets"] = widgets
            return root
        return None

    matched_root = wait_for(both_widgets_updated, timeout_s=18.0, interval_s=0.6)
    if matched_root is None:
        fallback_root = dump_ui(out_dir, f"ui-{tag}-fallback.xml")
        _, widgets = check_both_widgets_show_fixture(fallback_root, expected_title_prefix, expected_artist_prefix)
        diag_log.append(f"{tag}: trigger={trigger_kind} pid={new_pid} TIMEOUT waiting for both widgets; seen={widgets}")
        return True, False, fallback_root, widgets

    widgets = matched_widgets_holder["widgets"]
    diag_log.append(f"{tag}: trigger={trigger_kind} pid={new_pid} MATCHED both widgets={widgets}")
    return True, True, matched_root, widgets


def remove_widget_from_workspace(
    out_dir: Path,
    kind: str,
    tag: str,
    diag_log: list[str],
) -> tuple[bool, dict]:
    """
    Locates a bound `wide` or `compact` widget on Home workspace, drags it to Launcher3's top
    Remove target bar (escaping resize mode if triggered), and verifies removal via `dumpsys appwidget`.
    """
    provider_substr = "NowPlayingWideWidgetProvider" if kind == "wide" else "NowPlayingCompactWidgetProvider"
    before_aw = dumpsys_appwidget()
    before_ids = get_bound_widget_ids(before_aw)
    before_list = before_ids[kind]
    if not before_list:
        diag_log.append(f"remove({tag}): no bound {kind} widgets before={before_ids}")
        return False, {"before": before_ids, "after": before_ids}

    home = go_home_ready(out_dir, f"ui-before-remove-{tag}.xml")
    ws_widgets = collect_workspace_widgets(home)
    matching = [w for w in ws_widgets if classify_workspace_widget(w) == kind]
    if not matching:
        diag_log.append(f"remove({tag}): widget kind={kind} not found in workspace XML: {ws_widgets}")
        return False, {"before": before_ids, "after": before_ids}

    target_bounds = matching[0]["bounds"]
    tx, ty = center(target_bounds)
    # Candidate top Remove bar coordinates below Android status bar (y=128) on Pixel 6 1080x2400.
    drop_candidates = [(540, 225), (540, 255), (320, 225), (540, 195)]

    for attempt, (rx, ry) in enumerate(drop_candidates):
        cmd = ["shell", "input", "draganddrop", str(tx), str(ty), str(rx), str(ry), "1600"]
        res = adb(cmd, timeout=30)
        time.sleep(0.7)
        after_ui = dump_ui(out_dir, f"ui-after-remove-{tag}-a{attempt}.xml")
        after_aw = dumpsys_appwidget()
        after_ids = get_bound_widget_ids(after_aw)
        diag_log.append(
            f"remove({tag}) attempt={attempt} cmd='adb {' '.join(cmd)}' rc={res.returncode} "
            f"before={before_ids} after={after_ids}"
        )
        if len(after_ids[kind]) < len(before_list):
            (out_dir / f"appwidget-after-remove-{tag}.txt").write_text(after_aw, encoding="utf-8")
            screencap(out_dir, f"remove-{tag}.png")
            return True, {"before": before_ids, "after": after_ids}

        # Escape resize handles if Launcher3 entered resize mode instead of dropping onto Remove.
        if after_ui is not None and find_node(after_ui, res_id_contains="widget_resize_frame") is not None:
            adb(["shell", "input", "keyevent", "KEYCODE_BACK"])
            time.sleep(0.4)
        home_retry = go_home_ready(out_dir, f"ui-retry-remove-{tag}-a{attempt}.xml")
        retry_matching = [w for w in collect_workspace_widgets(home_retry) if classify_workspace_widget(w) == kind]
        if retry_matching:
            tx, ty = center(retry_matching[0]["bounds"])

    return False, {"before": before_ids, "after": get_bound_widget_ids(dumpsys_appwidget())}


def main() -> int:
    if len(sys.argv) != 3:
        print("Usage: widget_emulator_validate.py <apk_path> <out_dir>", file=sys.stderr)
        return 2

    apk_path = Path(sys.argv[1]).resolve()
    out_dir = Path(sys.argv[2]).resolve()
    out_dir.mkdir(parents=True, exist_ok=True)

    results: list[tuple[str, str, str, bool]] = []  # (name, status, detail, required)
    placement_diag: list[str] = []
    fixture_diag: list[str] = []
    aspect_diag: list[str] = []

    def record(name: str, status: str, detail: str, *, required: bool = True) -> None:
        results.append((name, status, detail, required))
        tag = "REQ" if required else "OPT"
        print(f"[{status}][{tag}] {name}: {detail}")

    # Environment diagnostics + verify `input draganddrop`
    emu_info = []
    for prop in ("ro.build.version.sdk", "ro.build.version.release", "ro.product.cpu.abi", "ro.product.cpu.abilist", "ro.kernel.qemu"):
        val = adb(["shell", f"getprop {shlex.quote(prop)}"]).stdout.strip()
        emu_info.append(f"{prop}={val}")
    input_help = adb(["shell", "input"]).stderr + "\n" + adb(["shell", "input"]).stdout
    draganddrop_supported = "draganddrop" in input_help
    emu_info.append(f"input_draganddrop_supported={draganddrop_supported}")
    placement_diag.append(f"Emulator input draganddrop supported: {draganddrop_supported}")
    (out_dir / "emulator-info.txt").write_text("\n".join(emu_info) + "\n", encoding="utf-8")

    # Dismiss keyguard & clear logcat
    adb(["shell", "input", "keyevent", "KEYCODE_WAKEUP"])
    adb(["shell", "wm", "dismiss-keyguard"])
    adb(["shell", "input", "keyevent", "KEYCODE_HOME"])
    adb(["logcat", "-c"])

    # 1. Normal adb install (no -r, -d, -t)
    inst = adb(["install", str(apk_path)], timeout=120)
    (out_dir / "install.txt").write_text(
        f"exit_code={inst.returncode}\nSTDOUT:\n{inst.stdout}\nSTDERR:\n{inst.stderr}\n",
        encoding="utf-8",
    )
    if inst.returncode != 0 or "Success" not in inst.stdout:
        record("APK installation", "FAIL", f"adb install failed (exit={inst.returncode}): {(inst.stderr or inst.stdout).strip()}")
        (out_dir / "placement-diagnostics.txt").write_text("\n".join(placement_diag) + "\n", encoding="utf-8")
        (out_dir / "logcat.txt").write_text(adb(["logcat", "-d"]).stdout, encoding="utf-8")
        return 1
    record("APK installation", "PASS", "adb install succeeded cleanly on fresh API 34 x86_64 emulator")

    # 2. Launch Monochrome and wait for genuine rendered UI before screenshot
    start = adb(["shell", f"am start -W -n {shlex.quote(ACTIVITY)}"])
    (out_dir / "startup.txt").write_text(start.stdout + "\n" + start.stderr, encoding="utf-8")
    pid = wait_for(lambda: get_pid() or None, timeout_s=12.0, interval_s=0.4) or ""
    ui_startup = wait_for(
        lambda: (lambda r: r if (has_text(r, "Good morning") or has_text(r, "Welcome to Monochrome") or has_text(r, "Library")) else None)(
            dump_ui(out_dir, "ui-app-startup.xml")
        ),
        timeout_s=15.0,
        interval_s=0.6,
    )
    screencap(out_dir, "01-app-startup.png")
    log_startup = adb(["logcat", "-d"]).stdout
    fatal = "FATAL EXCEPTION" in log_startup and PKG in log_startup
    startup_painted = ui_startup is not None
    if pid and not fatal and startup_painted:
        record("App launch & startup", "PASS", f"MainActivity painted UI, pid={pid}, no fatal exceptions")
    else:
        record("App launch & startup", "FAIL", f"pid={pid!r}, fatal={fatal}, ui_painted={startup_painted}")

    # 3. Verify widget provider discovery
    pkg_dump = adb(["shell", f"dumpsys package {shlex.quote(PKG)}"]).stdout
    (out_dir / "dumpsys-package.txt").write_text(pkg_dump, encoding="utf-8")
    receivers = adb(["shell", f"cmd package query-receivers --brief -a android.appwidget.action.APPWIDGET_UPDATE {shlex.quote(PKG)}"]).stdout
    initial_aw = dumpsys_appwidget()
    (out_dir / "appwidget-discovery.txt").write_text(receivers + "\n--- dumpsys appwidget ---\n" + initial_aw, encoding="utf-8")
    has_wide_prov = "NowPlayingWideWidgetProvider" in initial_aw
    has_compact_prov = "NowPlayingCompactWidgetProvider" in initial_aw
    if has_wide_prov and has_compact_prov:
        record("Widget provider discovery", "PASS", "Both non-exported providers discovered by AppWidgetService")
    else:
        record("Widget provider discovery", "FAIL", f"wide={has_wide_prov}, compact={has_compact_prov}")

    # 4. Place wide (targetCellHeight=1) on row 0 and compact (targetCellHeight=1) on row 2
    # so both widgets have free adjacent space for expand/contract resize testing.
    wide_added, wide_info = add_widget_from_picker(
        out_dir,
        "Now Playing",
        "NowPlayingWideWidgetProvider",
        span_cols=4,
        span_rows=1,
        preferred_points=[(540, 720)],
        tag="wide",
        diag_log=placement_diag,
        capture_picker=True,
    )
    compact_added, compact_info = add_widget_from_picker(
        out_dir,
        "Now Playing Artwork",
        "NowPlayingCompactWidgetProvider",
        span_cols=2,
        span_rows=1,
        preferred_points=[(270, 1450)],
        tag="compact",
        diag_log=placement_diag,
    )
    home_placeholder = go_home_ready(out_dir, "ui-home-placeholder.xml")
    aw_bound = dumpsys_appwidget()
    (out_dir / "appwidget-bound.txt").write_text(aw_bound, encoding="utf-8")
    bound_ids = get_bound_widget_ids(aw_bound)
    wide_cnt, compact_cnt = len(bound_ids["wide"]), len(bound_ids["compact"])
    placeholder_shot = screencap(out_dir, "03-widgets-placeholder.png")

    ph_ws = collect_workspace_widgets(home_placeholder)
    wide_ws_box = next((w["bounds"] for w in ph_ws if classify_workspace_widget(w) == "wide"), None)
    compact_ws_box = next((w["bounds"] for w in ph_ws if classify_workspace_widget(w) == "compact"), None)
    def fmt_dims(box: tuple[int, int, int, int] | None) -> str:
        if not box:
            return "none"
        w_px, h_px = box[2] - box[0], box[3] - box[1]
        w_dp, h_dp = round(w_px / 2.625, 1), round(h_px / 2.625, 1)
        ratio = round(w_px / h_px, 2) if h_px else 0.0
        return f"{box} ({w_px}x{h_px}px, ~{w_dp}x{h_dp}dp, ratio={ratio}:1)"

    aspect_diag.append(f"Initial bound IDs: {bound_ids}")
    aspect_diag.append(f"Placeholder wide host bounds: {fmt_dims(wide_ws_box)}")
    aspect_diag.append(f"Placeholder compact host bounds: {fmt_dims(compact_ws_box)}")
    aspect_diag.append(f"Provider info in dumpsys:\n{initial_aw[:initial_aw.find('Widgets:')]}")

    # Sample background gradient area inside wide card (right of artwork x0+290 .. x1-30, y0+30 .. y0+150)
    def sample_wide_bg(png_file: Path) -> tuple[float, float, float] | None:
        if wide_ws_box is None:
            return None
        x0, y0, x1, y1 = wide_ws_box
        return png_region_mean_rgb(png_file, (x0 + 290, y0 + 40, x1 - 30, y0 + 160))

    ph_bg_rgb = sample_wide_bg(placeholder_shot)
    fixture_diag.append(f"Placeholder wide background RGB sample: {ph_bg_rgb}")

    if wide_added and compact_added and wide_cnt >= 1 and compact_cnt >= 1 and wide_ws_box and compact_ws_box:
        record(
            "Launcher3 widget placement",
            "PASS",
            f"Bound wide ids={bound_ids['wide']} and compact ids={bound_ids['compact']} on Home screen",
        )
        record(
            "Placeholder widget rendering",
            "PASS",
            f"wide={fmt_dims(wide_ws_box)}, compact={fmt_dims(compact_ws_box)}, bg_rgb={ph_bg_rgb}",
        )
    else:
        record(
            "Launcher3 widget placement",
            "FAIL",
            f"wide_added={wide_added} (ids={bound_ids['wide']}), compact_added={compact_added} (ids={bound_ids['compact']})",
        )
        record("Placeholder widget rendering", "NOT TESTED", "Blocked because widget placement failed")

    # 5. Deterministic Option A artwork & metadata fixtures
    if wide_added and compact_added:
        dark_png = out_dir / "fixture_dark.png"
        bright_png = out_dir / "fixture_bright.png"
        make_dark_vibrant_png(dark_png)
        make_bright_png(bright_png)
        ok_dark_push = push_file_run_as(dark_png, "cache/widget_fixture_dark.png", fixture_diag)
        ok_bright_push = push_file_run_as(bright_png, "cache/widget_fixture_bright.png", fixture_diag)
        dark_png.unlink(missing_ok=True)
        bright_png.unlink(missing_ok=True)

        dark_uri = f"file:///data/user/0/{PKG}/cache/widget_fixture_dark.png"
        bright_uri = f"file:///data/user/0/{PKG}/cache/widget_fixture_bright.png"

        if not (ok_dark_push and ok_bright_push):
            record("Fixture file transfer & snapshot injection", "FAIL", f"dark_push={ok_dark_push}, bright_push={ok_bright_push}")
            for name in (
                "Dark vibrant artwork fixture",
                "Bright artwork contrast fixture",
                "Dynamic palette changes",
                "Long metadata ellipsizing fixture",
                "Missing artwork fallback fixture",
                "Ordinary process death recreation",
            ):
                record(name, "NOT TESTED", "Blocked because PNG binary fixture transfer failed")
        else:
            # Fixture 1: Dark vibrant artwork
            inj1, ui1, _, _ = reload_fixture_without_main_activity(
                out_dir,
                {
                    "trackId": "fixture-dark-1",
                    "albumId": "alb-dark-1",
                    "title": "Midnight City",
                    "artist": "M83",
                    "artworkUri": dark_uri,
                    "hasPrevious": True,
                    "hasNext": True,
                },
                "Midnight City",
                "M83",
                "dark",
                fixture_diag,
            )
            dark_shot = screencap(out_dir, "04-dark-artwork.png")
            dark_bg_rgb = sample_wide_bg(dark_shot)
            fixture_diag.append(f"Dark artwork wide background RGB sample: {dark_bg_rgb}")
            record("Dark vibrant artwork fixture", "PASS" if (inj1 and ui1) else "FAIL", f"injected={inj1}, both_widgets_updated={ui1}, bg_rgb={dark_bg_rgb}")

            # Fixture 2: Bright artwork contrast
            inj2, ui2, _, _ = reload_fixture_without_main_activity(
                out_dir,
                {
                    "trackId": "fixture-bright-2",
                    "albumId": "alb-bright-2",
                    "title": "Bright Horizon",
                    "artist": "Solitude Contrast Check",
                    "artworkUri": bright_uri,
                    "hasPrevious": True,
                    "hasNext": False,
                },
                "Bright Horizon",
                "Solitude",
                "bright",
                fixture_diag,
            )
            bright_shot = screencap(out_dir, "05-bright-artwork.png")
            bright_bg_rgb = sample_wide_bg(bright_shot)
            fixture_diag.append(f"Bright artwork wide background RGB sample: {bright_bg_rgb}")
            record("Bright artwork contrast fixture", "PASS" if (inj2 and ui2) else "FAIL", f"injected={inj2}, both_widgets_updated={ui2}, bg_rgb={bright_bg_rgb}")

            # Palette delta verification (compare sampled wide background RGB between dark and bright fixtures)
            palette_ok = False
            if ui1 and ui2 and dark_bg_rgb and bright_bg_rgb:
                delta = sum(abs(a - b) for a, b in zip(dark_bg_rgb, bright_bg_rgb))
                ph_delta = sum(abs(a - b) for a, b in zip(dark_bg_rgb, ph_bg_rgb)) if ph_bg_rgb else 0
                palette_ok = delta >= 20 or ph_delta >= 20
                detail = f"placeholder={ph_bg_rgb}, dark={dark_bg_rgb}, bright={bright_bg_rgb}, l1_dark_vs_bright={delta}"
            else:
                detail = f"insufficient fixture renders: ui1={ui1}, ui2={ui2}"
            record("Dynamic palette changes", "PASS" if palette_ok else "FAIL", detail)

            # Fixture 3: Long metadata ellipsizing
            long_title = "Show Out With An Extraordinarily Long Track Title That Should Ellipsize"
            long_artist = "Kid Cudi, Skepta, Pop Smoke, Featuring Many Additional Artists In One Line"
            inj3, ui3, _, _ = reload_fixture_without_main_activity(
                out_dir,
                {
                    "trackId": "fixture-long-3",
                    "albumId": "alb-long-3",
                    "title": long_title,
                    "artist": long_artist,
                    "artworkUri": dark_uri,
                    "hasPrevious": False,
                    "hasNext": True,
                },
                "Show Out",
                "Kid Cudi",
                "long",
                fixture_diag,
            )
            screencap(out_dir, "06-long-metadata.png")
            record("Long metadata ellipsizing fixture", "PASS" if (inj3 and ui3) else "FAIL", f"injected={inj3}, both_widgets_updated={ui3}")

            # Fixture 4: Missing artwork fallback
            inj4, ui4, _, _ = reload_fixture_without_main_activity(
                out_dir,
                {
                    "trackId": "fixture-missing-4",
                    "albumId": "alb-missing-4",
                    "title": "Missing Cover Track",
                    "artist": "Offline Fallback Artist",
                    "artworkUri": None,
                    "hasPrevious": True,
                    "hasNext": True,
                },
                "Missing Cover Track",
                "Offline",
                "missing",
                fixture_diag,
            )
            screencap(out_dir, "07-missing-artwork.png")
            record("Missing artwork fallback fixture", "PASS" if (inj4 and ui4) else "FAIL", f"injected={inj4}, both_widgets_updated={ui4}")

            all_injected = inj1 and inj2 and inj3 and inj4
            record("Fixture file transfer & snapshot injection", "PASS" if all_injected else "FAIL", f"pngs={(ok_dark_push, ok_bright_push)}, snapshots={(inj1, inj2, inj3, inj4)}")

            # 6. Ordinary process death recreation (no MainActivity launched, no snapshot rewrite)
            pid_before = get_pid()
            ids_before_death = get_bound_widget_ids(dumpsys_appwidget())
            killed_ok = False
            if pid_before:
                pid_before, killed_ok = stop_app_process_cleanly(fixture_diag)
            if pid_before and killed_ok and ui4:
                pid_after, death_trigger = start_widget_host_process(out_dir, fixture_diag)
                go_home_ready(out_dir, "ui-death-home.xml")
                death_ok_holder: dict = {}

                def check_death():
                    r = dump_ui(out_dir, "ui-process-death.xml")
                    ok, ws = check_both_widgets_show_fixture(r, "Missing Cover Track", "Offline")
                    if ok:
                        death_ok_holder["ws"] = ws
                        return r
                    return None

                death_root = wait_for(check_death, timeout_s=15.0, interval_s=0.6)
                screencap(out_dir, "08-after-process-death.png")
                ids_after_death = get_bound_widget_ids(dumpsys_appwidget())
                pid_changed = bool(pid_after) and (pid_after != pid_before)
                ids_preserved = ids_after_death == ids_before_death
                if pid_changed and ids_preserved and death_root is not None:
                    record(
                        "Ordinary process death recreation",
                        "PASS",
                        f"pid {pid_before} -> {pid_after} ({death_trigger}); ids={ids_after_death}; restored on both widgets",
                    )
                else:
                    record(
                        "Ordinary process death recreation",
                        "FAIL",
                        f"pid {pid_before} -> {pid_after} (changed={pid_changed}), ids_preserved={ids_preserved}, visible={death_root is not None}",
                    )
            else:
                record(
                    "Ordinary process death recreation",
                    "FAIL" if ui4 else "NOT TESTED",
                    f"preconditions: pid_before={pid_before!r}, killed={killed_ok}, prior_fixture_ok={ui4}",
                )

        # Force-stop + explicit MainActivity cold launch (separate optional behavior observation)
        adb(["shell", f"am force-stop {shlex.quote(PKG)}"])
        wait_for(lambda: get_pid() == "", timeout_s=5.0, interval_s=0.25)
        adb(["shell", f"am start -W -n {shlex.quote(ACTIVITY)}"])
        pid_post_force = wait_for(lambda: get_pid() or None, timeout_s=10.0, interval_s=0.3) or ""
        time.sleep(2.0)
        adb(["shell", "input", "keyevent", "KEYCODE_HOME"])
        force_root = wait_for(
            lambda: dump_ui(out_dir, "ui-force-stop.xml"),
            timeout_s=8.0,
            interval_s=0.5,
        )
        screencap(out_dir, "09-after-force-stop.png")
        prefs_post_force = run_as_exec(f"cat {shlex.quote(f'shared_prefs/{PREFS_NAME}.xml')}", timeout=15).stdout.decode("utf-8", errors="replace")
        cleared_after_main = 'name="cleared_by_empty" value="true"' in prefs_post_force
        record(
            "Force-stop & MainActivity cold launch",
            "PASS" if bool(pid_post_force) else "FAIL",
            f"pid_post_force={pid_post_force}, main_activity_empty_player_invalidated_snapshot={cleared_after_main}",
            required=False,
        )

        # Verify empty state rendering on both wide and compact widgets cleanly
        empty_home = go_home_ready(out_dir, "ui-empty-state.xml")
        empty_widgets = collect_workspace_widgets(empty_home)
        wide_empty_ok = any(
            classify_workspace_widget(w) == "wide"
            and "nothing playing" in " | ".join(w.get("texts", [])).lower()
            and "tap to open monochrome" in " | ".join(w.get("texts", [])).lower()
            for w in empty_widgets
        )
        compact_empty_ok = any(
            classify_workspace_widget(w) == "compact"
            and "nothing playing" in " | ".join(w.get("texts", [])).lower()
            and "tap to open" in " | ".join(w.get("texts", [])).lower()
            and "monochrome" not in " | ".join(w.get("texts", [])).lower()
            for w in empty_widgets
        )
        screencap(out_dir, "09b-empty-state.png")
        record(
            "Empty state subtitle parity",
            "PASS" if (wide_empty_ok and compact_empty_ok) else "FAIL",
            f"wide_empty_ok={wide_empty_ok}, compact_empty_ok={compact_empty_ok}, widgets={empty_widgets}",
            required=False,
        )

        # Phase 4B Interactive Widget Validation:
        # Inject deterministic offline WAV downloads + resume queue + artwork fixture, wake widget host
        # without launching MainActivity, then exercise Play, Like, Next, Previous, Pause, and
        # 2x2 widget -> MainActivity Now Playing navigation via real launcher taps.
        phase4b_diag: list[str] = []
        dark_uri = f"file:///data/user/0/{PKG}/cache/widget_fixture_dark.png"
        bright_uri = f"file:///data/user/0/{PKG}/cache/widget_fixture_bright.png"
        track1 = {
            "id": "fx-play-1",
            "title": "Dawn Chorus",
            "artists": [{"id": "fx-art-1", "name": "Monochrome Synth"}],
            "albumId": "fx-alb-1",
            "albumTitle": "Emulator Fixtures",
            "artwork": dark_uri,
            "durationMs": 120000,
            "playable": True,
        }
        track2 = {
            "id": "fx-play-2",
            "title": "Solar Flare",
            "artists": [{"id": "fx-art-2", "name": "Vector Echo"}],
            "albumId": "fx-alb-2",
            "albumTitle": "Emulator Fixtures",
            "artwork": bright_uri,
            "durationMs": 120000,
            "playable": True,
        }
        wav1_local = out_dir / "fx-play-1.wav"
        wav2_local = out_dir / "fx-play-2.wav"
        make_tone_wav(wav1_local, duration_s=120, freq_hz=440.0)
        make_tone_wav(wav2_local, duration_s=120, freq_hz=554.0)
        wav1_bytes = wav1_local.stat().st_size
        wav2_bytes = wav2_local.stat().st_size

        _, killed_4b = stop_app_process_cleanly(phase4b_diag)
        run_as_exec("mkdir -p files/downloads && rm -f files/library.json files/resume.json files/downloads.json", timeout=20)
        ok_w1 = push_file_run_as(wav1_local, "files/downloads/fx-play-1.wav", phase4b_diag)
        ok_w2 = push_file_run_as(wav2_local, "files/downloads/fx-play-2.wav", phase4b_diag)
        wav1_local.unlink(missing_ok=True)
        wav2_local.unlink(missing_ok=True)

        downloads_json = out_dir / "tmp_downloads.json"
        downloads_json.write_text(
            json.dumps(
                {
                    "items": [
                        {
                            "track": track1,
                            "quality": "LOSSLESS",
                            "state": "completed",
                            "file": "fx-play-1.wav",
                            "format": "wav",
                            "lossless": True,
                            "bytes": wav1_bytes,
                            "total": wav1_bytes,
                            "addedAt": 1,
                            "completedAt": 2,
                        },
                        {
                            "track": track2,
                            "quality": "LOSSLESS",
                            "state": "completed",
                            "file": "fx-play-2.wav",
                            "format": "wav",
                            "lossless": True,
                            "bytes": wav2_bytes,
                            "total": wav2_bytes,
                            "addedAt": 1,
                            "completedAt": 2,
                        },
                    ],
                    "settings": {"liked": False},
                }
            ),
            encoding="utf-8",
        )
        ok_dl = push_file_run_as(downloads_json, "files/downloads.json", phase4b_diag)
        downloads_json.unlink(missing_ok=True)

        resume_json = out_dir / "tmp_resume.json"
        resume_json.write_text(
            json.dumps(
                {
                    "tracks": [json.dumps(track1), json.dumps(track2)],
                    "sources": ["Context", "Context"],
                    "from": ["", ""],
                    "index": 0,
                    "position": 0,
                    "shuffle": False,
                    "repeat": 0,
                }
            ),
            encoding="utf-8",
        )
        ok_res = push_file_run_as(resume_json, "files/resume.json", phase4b_diag)
        resume_json.unlink(missing_ok=True)

        ok_snap_4b = inject_widget_snapshot(
            out_dir,
            {
                "trackId": "fx-play-1",
                "albumId": "fx-alb-1",
                "title": "Dawn Chorus",
                "artist": "Monochrome Synth",
                "artworkUri": dark_uri,
                "hasPrevious": False,
                "hasNext": True,
            },
            cleared_by_empty=False,
            diag_log=phase4b_diag,
        )

        def find_wide_control(root: ET.Element | None, res_id_suffix: str, desc_expected: str | None = None):
            if root is None:
                return None
            wide_boxes = [w["bounds"] for w in collect_workspace_widgets(root) if classify_workspace_widget(w) == "wide"]
            if not wide_boxes:
                return None
            wb = wide_boxes[0]
            for node in root.iter("node"):
                rid = node.attrib.get("resource-id", "")
                cd = node.attrib.get("content-desc", "")
                if not rid.endswith(res_id_suffix):
                    continue
                if desc_expected is not None and cd != desc_expected:
                    continue
                nb = parse_bounds(node.attrib.get("bounds", ""))
                if nb is not None and nb[0] >= wb[0] and nb[1] >= wb[1] and nb[2] <= wb[2] and nb[3] <= wb[3]:
                    return node, nb
            return None

        pid_4b = ""
        if killed_4b and ok_w1 and ok_w2 and ok_dl and ok_res and ok_snap_4b:
            pid_4b, _ = start_widget_host_process(out_dir, phase4b_diag)

        go_home_ready(out_dir, "ui-4b-initial-home.xml")
        ui_4b_ready = wait_for(
            lambda: dump_ui(out_dir, "ui-4b-initial.xml")
            if find_wide_control(dump_ui(out_dir, "ui-4b-poll.xml"), "widget_btn_play_pause", "Play") is not None
            and find_wide_control(dump_ui(out_dir, "ui-4b-poll2.xml"), "widget_btn_like", "Like") is not None
            else None,
            timeout_s=18.0,
            interval_s=0.7,
        )
        phase4b_setup_ok = bool(pid_4b and ui_4b_ready is not None)
        record(
            "Phase 4B offline audio fixture & cold resume",
            "PASS" if phase4b_setup_ok else "FAIL",
            f"killed={killed_4b}, wav=({ok_w1},{ok_w2}), dl={ok_dl}, resume={ok_res}, snap={ok_snap_4b}, pid={pid_4b}, ui_ready={ui_4b_ready is not None}",
        )

        if phase4b_setup_ok:
            def sample_playback_state() -> tuple[dict[str, object], str]:
                dump = adb(["shell", "dumpsys", "media_session"], timeout=15).stdout
                return parse_monochrome_media_session(dump), dump

            def is_state_playing(info: dict[str, object]) -> bool:
                return info.get("state_name") == "PLAYING" or info.get("state_code") == 3

            def is_state_paused(info: dict[str, object]) -> bool:
                return info.get("state_name") == "PAUSED" or info.get("state_code") == 2

            def poll_fresh_playing_sample(
                first_info: dict[str, object],
                *,
                timeout_s: float = 4.5,
                interval_s: float = 0.4,
            ) -> tuple[dict[str, object], str]:
                first_pos = first_info.get("position_ms")
                first_upd = first_info.get("updated_ms")
                time.sleep(1.2)
                latest_pair = sample_playback_state()
                deadline = time.monotonic() + max(0.0, timeout_s - 1.2)
                while time.monotonic() < deadline:
                    info, _ = latest_pair
                    pos = info.get("position_ms")
                    upd = info.get("updated_ms")
                    fresh_ts = not isinstance(first_upd, int) or not isinstance(upd, int) or upd > first_upd
                    if (
                        is_state_playing(info)
                        and isinstance(pos, int)
                        and isinstance(first_pos, int)
                        and pos > first_pos
                        and fresh_ts
                    ):
                        return latest_pair
                    time.sleep(interval_s)
                    latest_pair = sample_playback_state()
                return latest_pair

            # 1. Tap Play while app UI is backgrounded (cold-start PlaybackService + FGS promotion)
            before_play_info, before_play_dump = sample_playback_state()
            play_btn = find_wide_control(ui_4b_ready, "widget_btn_play_pause", "Play")
            if play_btn is not None:
                px, py = center(play_btn[1])
                adb(["shell", "input", "tap", str(px), str(py)], timeout=15)
            ui_playing = wait_for(
                lambda: (lambda r: r if find_wide_control(r, "widget_btn_play_pause", "Pause") is not None else None)(
                    dump_ui(out_dir, "ui-4b-playing-poll.xml")
                ),
                timeout_s=15.0,
                interval_s=0.6,
            )
            screencap(out_dir, "09c-phase4b-playing.png")
            svc_dump = adb(["shell", "dumpsys", "activity", "services", PKG], timeout=15).stdout
            play_info1, media_dump1 = sample_playback_state()
            play_info2, media_dump2 = poll_fresh_playing_sample(play_info1)
            (out_dir / "phase4b-service-dump.txt").write_text(
                svc_dump
                + "\n=== MEDIA_SESSION_BEFORE_PLAY ===\n"
                + before_play_dump
                + "\n=== MEDIA_SESSION_1 ===\n"
                + media_dump1
                + "\n=== MEDIA_SESSION_2 ===\n"
                + media_dump2,
                encoding="utf-8",
            )
            pb_service_active = "PlaybackService" in svc_dump
            pb_foreground = "isForeground=true" in svc_dump
            play_pos1 = play_info1.get("position_ms")
            play_pos2 = play_info2.get("position_ms")
            is_playing_state = is_state_playing(play_info1) and is_state_playing(play_info2)
            play_adv = evaluate_playback_advancement(
                [play_info1, play_info2],
                expected_track_desc="Dawn Chorus",
                play_dispatched=True,
                fgs_owned=pb_service_active and pb_foreground,
                controller_survived=pb_service_active and pb_foreground,
                paused_verified=False,
            )
            pos_advanced = bool(play_adv["advanced"])
            play_ok = (
                ui_playing is not None
                and pb_service_active
                and pb_foreground
                and is_playing_state
                and pos_advanced
            )
            record(
                "Phase 4B widget Play from background & FGS start",
                "PASS" if play_ok else "FAIL",
                f"pause_btn_visible={ui_playing is not None}, playback_service_active={pb_service_active}, "
                f"is_foreground={pb_foreground}, media_state=({play_info1.get('state')}->{play_info2.get('state')}), "
                f"pos=({play_pos1}->{play_pos2}), updated=({play_info1.get('updated_ms')}->{play_info2.get('updated_ms')}), "
                f"adv_reason={play_adv.get('reason')}, before=({before_play_info.get('state')})",
            )

            # 2. Tap Heart (TOGGLE_LIKE) and verify Unlike icon + persisted library state
            like_btn = find_wide_control(ui_playing or ui_4b_ready, "widget_btn_like", "Like")
            if like_btn is not None:
                lx, ly = center(like_btn[1])
                adb(["shell", "input", "tap", str(lx), str(ly)], timeout=15)
            ui_liked = wait_for(
                lambda: (lambda r: r if find_wide_control(r, "widget_btn_like", "Unlike") is not None else None)(
                    dump_ui(out_dir, "ui-4b-liked-poll.xml")
                ),
                timeout_s=12.0,
                interval_s=0.6,
            )
            screencap(out_dir, "09d-phase4b-liked.png")

            def check_liked_in_library() -> list[str] | None:
                raw = run_as_exec("cat files/library.json", timeout=15).stdout.decode("utf-8", errors="replace").strip()
                if not raw:
                    return None
                try:
                    parsed_lib = json.loads(raw)
                except json.JSONDecodeError:
                    return None
                liked_ids = [
                    item.get("track", {}).get("id")
                    for item in parsed_lib.get("liked", [])
                    if isinstance(item, dict)
                ]
                return liked_ids if "fx-play-1" in liked_ids else None

            persisted_liked_ids = wait_for(check_liked_in_library, timeout_s=6.0, interval_s=0.4)
            like_persisted = persisted_liked_ids is not None
            like_ok = ui_liked is not None and like_persisted
            record(
                "Phase 4B widget Favourite toggle",
                "PASS" if like_ok else "FAIL",
                f"unlike_desc_visible={ui_liked is not None}, persisted_liked_ids={persisted_liked_ids}",
            )

            # 3. Tap Next -> Track 2 ("Solar Flare") updates both widgets & active MediaSession metadata
            before_next_info, before_next_dump = sample_playback_state()
            next_btn = find_wide_control(ui_liked or ui_playing or ui_4b_ready, "widget_btn_next")
            if next_btn is not None:
                nx, ny = center(next_btn[1])
                adb(["shell", "input", "tap", str(nx), str(ny)], timeout=15)
            ui_next = wait_for(
                lambda: (lambda r: r if check_both_widgets_show_fixture(r, "Solar Flare", "Vector Echo")[0] else None)(
                    dump_ui(out_dir, "ui-4b-next-poll.xml")
                ),
                timeout_s=15.0,
                interval_s=0.6,
            )
            after_next_info, after_next_dump = wait_for(
                lambda: (lambda pair: pair if "Solar Flare" in str(pair[0].get("metadata_desc") or "") else None)(
                    sample_playback_state()
                ),
                timeout_s=6.0,
                interval_s=0.3,
            ) or sample_playback_state()
            (out_dir / "phase4b-next-dumps.txt").write_text(
                "=== BEFORE_NEXT ===\n" + before_next_dump + "\n=== AFTER_NEXT ===\n" + after_next_dump,
                encoding="utf-8",
            )
            next_media_ok = "Solar Flare" in str(after_next_info.get("metadata_desc") or "")
            screencap(out_dir, "09e-phase4b-next-track.png")
            record(
                "Phase 4B widget Next track transition",
                "PASS" if (ui_next is not None and next_media_ok) else "FAIL",
                f"both_widgets_updated={ui_next is not None}, media_meta_before={before_next_info.get('metadata_desc')}, "
                f"media_meta_after={after_next_info.get('metadata_desc')}, state={after_next_info.get('state')}",
            )

            # 4. Verify Previous restart (>3000ms stays on Track 2 near 0ms) & skip (<=3000ms returns to Track 1)
            past_threshold_pair = wait_for(
                lambda: (
                    lambda pair: pair
                    if (
                        is_state_playing(pair[0])
                        and isinstance(pair[0].get("position_ms"), int)
                        and pair[0]["position_ms"] > 3300
                        and pair[0]["position_ms"] < 110000
                    )
                    else None
                )(sample_playback_state()),
                timeout_s=10.0,
                interval_s=0.4,
            )
            prev_restart_ok = False
            prev_skip_ok = False
            pos_before_restart = past_threshold_pair[0].get("position_ms") if past_threshold_pair else None
            before_restart_dump = past_threshold_pair[1] if past_threshold_pair else ""
            pos_after_restart = None
            pos_before_skip = None
            after_restart_dump = ""
            before_skip_dump = ""
            after_skip_dump = ""
            after_skip_info: dict[str, object] = {}

            prev_btn = find_wide_control(ui_next or ui_liked or ui_playing, "widget_btn_prev")
            if prev_btn is not None:
                prx, pry = center(prev_btn[1])
                if pos_before_restart is not None:
                    # Sample immediately before restart tap, then dispatch restart.
                    pre_tap_info, before_restart_dump = sample_playback_state()
                    pos_before_restart = pre_tap_info.get("position_ms")
                    adb(["shell", "input", "tap", str(prx), str(pry)], timeout=15)
                    restarted_pair = wait_for(
                        lambda: (
                            lambda pair: pair
                            if (
                                isinstance(pair[0].get("position_ms"), int)
                                and pair[0]["position_ms"] < 2500
                                and "Solar Flare" in str(pair[0].get("metadata_desc") or "")
                            )
                            else None
                        )(sample_playback_state()),
                        timeout_s=5.0,
                        interval_s=0.25,
                    )
                    if restarted_pair:
                        pos_after_restart = restarted_pair[0].get("position_ms")
                        after_restart_dump = restarted_pair[1]
                    chk_stay = dump_ui(out_dir, "ui-4b-prev-restarted.xml")
                    prev_restart_ok = (
                        pos_after_restart is not None
                        and check_both_widgets_show_fixture(chk_stay, "Solar Flare", "Vector Echo")[0]
                    )

                # Sample immediately before skip tap while position is <= 2500ms; if dump_ui took >2s,
                # restart once more near 0ms so the skip tap is guaranteed to land within <=3000ms.
                pre_skip_info, before_skip_dump = sample_playback_state()
                pos_before_skip = pre_skip_info.get("position_ms")
                if not isinstance(pos_before_skip, int) or pos_before_skip > 2500:
                    adb(["shell", "input", "tap", str(prx), str(pry)], timeout=15)
                    reset_pair = wait_for(
                        lambda: (
                            lambda pair: pair
                            if isinstance(pair[0].get("position_ms"), int) and pair[0]["position_ms"] < 1500
                            else None
                        )(sample_playback_state()),
                        timeout_s=5.0,
                        interval_s=0.2,
                    )
                    if reset_pair:
                        pre_skip_info, before_skip_dump = reset_pair
                        pos_before_skip = pre_skip_info.get("position_ms")
                if isinstance(pos_before_skip, int) and pos_before_skip <= 3000:
                    adb(["shell", "input", "tap", str(prx), str(pry)], timeout=15)
                    ui_prev = wait_for(
                        lambda: (lambda r: r if check_both_widgets_show_fixture(r, "Dawn Chorus", "Monochrome Synth")[0] else None)(
                            dump_ui(out_dir, "ui-4b-prev-poll.xml")
                        ),
                        timeout_s=15.0,
                        interval_s=0.6,
                    )
                    after_skip_pair = wait_for(
                        lambda: (lambda pair: pair if "Dawn Chorus" in str(pair[0].get("metadata_desc") or "") else None)(
                            sample_playback_state()
                        ),
                        timeout_s=5.0,
                        interval_s=0.3,
                    )
                    if after_skip_pair:
                        after_skip_info, after_skip_dump = after_skip_pair
                    else:
                        after_skip_info, after_skip_dump = sample_playback_state()
                    prev_skip_ok = ui_prev is not None and "Dawn Chorus" in str(after_skip_info.get("metadata_desc") or "")
                else:
                    ui_prev = None
            else:
                ui_prev = None

            (out_dir / "phase4b-prev-dumps.txt").write_text(
                "=== BEFORE_RESTART ===\n"
                + before_restart_dump
                + "\n=== AFTER_RESTART ===\n"
                + after_restart_dump
                + "\n=== BEFORE_SKIP ===\n"
                + before_skip_dump
                + "\n=== AFTER_SKIP ===\n"
                + after_skip_dump,
                encoding="utf-8",
            )
            record(
                "Phase 4B widget Previous restart (>3s) & skip (<=3s)",
                "PASS" if (prev_restart_ok and prev_skip_ok) else "FAIL",
                f"pos_before_restart={pos_before_restart}, pos_after_restart={pos_after_restart}, "
                f"pos_before_skip={pos_before_skip}, restart_ok={prev_restart_ok}, skip_ok={prev_skip_ok}, "
                f"after_skip_meta={after_skip_info.get('metadata_desc')}",
            )

            # 5. Tap Pause -> transitions PLAYING -> PAUSED (not ended) and stops playback position progression
            before_pause_info, before_pause_dump = sample_playback_state()
            pause_btn = find_wide_control(ui_prev or ui_next, "widget_btn_play_pause", "Pause")
            if pause_btn is not None:
                pax, pay = center(pause_btn[1])
                adb(["shell", "input", "tap", str(pax), str(pay)], timeout=15)
            ui_paused = wait_for(
                lambda: (lambda r: r if find_wide_control(r, "widget_btn_play_pause", "Play") is not None else None)(
                    dump_ui(out_dir, "ui-4b-paused-poll.xml")
                ),
                timeout_s=12.0,
                interval_s=0.6,
            )
            pause_info1, after_pause_dump1 = wait_for(
                lambda: (lambda pair: pair if is_state_paused(pair[0]) else None)(sample_playback_state()),
                timeout_s=5.0,
                interval_s=0.3,
            ) or sample_playback_state()
            time.sleep(1.2)
            pause_info2, after_pause_dump2 = sample_playback_state()
            (out_dir / "phase4b-pause-dumps.txt").write_text(
                "=== BEFORE_PAUSE ===\n"
                + before_pause_dump
                + "\n=== AFTER_PAUSE_1 ===\n"
                + after_pause_dump1
                + "\n=== AFTER_PAUSE_2 ===\n"
                + after_pause_dump2,
                encoding="utf-8",
            )
            pause_pos1 = pause_info1.get("position_ms")
            pause_pos2 = pause_info2.get("position_ms")
            was_playing_before_pause = is_state_playing(before_pause_info)
            is_paused_state = is_state_paused(pause_info1) and is_state_paused(pause_info2)
            not_natural_end = isinstance(pause_pos2, int) and pause_pos2 < 115000
            pos_stopped = (
                isinstance(pause_pos1, int)
                and isinstance(pause_pos2, int)
                and abs(pause_pos2 - pause_pos1) <= 50
            )
            screencap(out_dir, "09f-phase4b-paused.png")
            record(
                "Phase 4B widget Pause stops playback",
                "PASS" if (ui_paused is not None and was_playing_before_pause and is_paused_state and not_natural_end and pos_stopped) else "FAIL",
                f"play_desc_restored={ui_paused is not None}, "
                f"media_state=({before_pause_info.get('state')}->{pause_info1.get('state')}->{pause_info2.get('state')}), "
                f"pos=({before_pause_info.get('position_ms')}->{pause_pos1}->{pause_pos2})",
            )

            # 6. Cold & warm Now Playing navigation (2x2 cold launch -> collapse -> 4x2 warm onNewIntent -> collapse -> reopen)
            home_for_open = dump_ui(out_dir, "ui-4b-pre-open.xml")
            compact_widgets = [w for w in collect_workspace_widgets(home_for_open) if classify_workspace_widget(w) == "compact"]
            if compact_widgets:
                cx, cy = center(compact_widgets[0]["bounds"])
                adb(["shell", "input", "tap", str(cx), str(cy)], timeout=15)
            ui_cold_opened = wait_for(
                lambda: (lambda r: r if is_expanded_player(r, "Dawn Chorus") else None)(dump_ui(out_dir, "ui-4b-cold-opened.xml")),
                timeout_s=12.0,
                interval_s=0.6,
            )
            act_dump_cold = adb(["shell", "dumpsys", "activity", "activities"], timeout=15).stdout
            cold_main_resumed = f"{PKG}/.MainActivity" in act_dump_cold
            screencap(out_dir, "09g-phase4b-cold-open-player.png")

            def collapse_expanded_player(expanded_xml: ET.Element | None, tag: str) -> bool:
                close_node = find_node(expanded_xml, desc="Close") if expanded_xml is not None else None
                if close_node is not None:
                    clx, cly = center(close_node[1])
                    adb(["shell", "input", "tap", str(clx), str(cly)], timeout=15)
                else:
                    adb(["shell", "input", "keyevent", "KEYCODE_BACK"], timeout=15)
                collapsed = wait_for(
                    lambda: (lambda r: r if (r is not None and not is_expanded_player(r)) else None)(
                        dump_ui(out_dir, f"ui-4b-collapsed-{tag}.xml")
                    ),
                    timeout_s=8.0,
                    interval_s=0.4,
                )
                return collapsed is not None

            cold_collapsed = collapse_expanded_player(ui_cold_opened, "cold")
            home_warm = go_home_ready(out_dir, "ui-4b-warm-home.xml")
            wide_title_node = find_wide_control(home_warm, "widget_title")
            if wide_title_node is not None:
                wtx, wty = center(wide_title_node[1])
                adb(["shell", "input", "tap", str(wtx), str(wty)], timeout=15)
            ui_warm_opened = wait_for(
                lambda: (lambda r: r if is_expanded_player(r, "Dawn Chorus") else None)(dump_ui(out_dir, "ui-4b-warm-opened.xml")),
                timeout_s=12.0,
                interval_s=0.6,
            )
            screencap(out_dir, "09h-phase4b-warm-open-player.png")

            warm_collapsed = collapse_expanded_player(ui_warm_opened, "warm")
            home_reopen = go_home_ready(out_dir, "ui-4b-reopen-home.xml")
            reopen_compact = [w for w in collect_workspace_widgets(home_reopen) if classify_workspace_widget(w) == "compact"]
            if reopen_compact:
                rx, ry = center(reopen_compact[0]["bounds"])
                adb(["shell", "input", "tap", str(rx), str(ry)], timeout=15)
            ui_reopened = wait_for(
                lambda: (lambda r: r if is_expanded_player(r, "Dawn Chorus") else None)(dump_ui(out_dir, "ui-4b-reopened.xml")),
                timeout_s=12.0,
                interval_s=0.6,
            )
            screencap(out_dir, "09i-phase4b-reopened-player.png")
            nav_pass = (
                cold_main_resumed
                and ui_cold_opened is not None
                and cold_collapsed
                and ui_warm_opened is not None
                and warm_collapsed
                and ui_reopened is not None
            )
            record(
                "Phase 4B cold & warm Now Playing navigation",
                "PASS" if nav_pass else "FAIL",
                f"cold_main={cold_main_resumed}, cold_expanded={ui_cold_opened is not None}, "
                f"cold_collapsed={cold_collapsed}, warm_on_new_intent_expanded={ui_warm_opened is not None}, "
                f"warm_collapsed={warm_collapsed}, repeated_reopen_expanded={ui_reopened is not None}",
            )

            # 7. Bounded 3x repeatability verification of cold-start background Play & Pause lifecycle
            def force_stop_and_verify_clean(diag: list[str]) -> tuple[bool, str, str]:
                fs_res = adb(["shell", f"am force-stop {shlex.quote(PKG)}"], timeout=20)
                diag.append(f"am force-stop rc={fs_res.returncode} stderr={fs_res.stderr.strip()!r}")
                clean_state = wait_for(
                    lambda: (
                        True
                        if (
                            get_pid() == ""
                            and "PlaybackService" not in adb(["shell", "dumpsys", "activity", "services", PKG], timeout=15).stdout
                            and "PlaybackService" not in adb(["shell", "dumpsys", "activity", "services"], timeout=15).stdout
                            and not parse_monochrome_media_session(
                                adb(["shell", "dumpsys", "media_session"], timeout=15).stdout
                            )["found"]
                        )
                        else None
                    ),
                    timeout_s=10.0,
                    interval_s=0.3,
                )
                svc_pkg = adb(["shell", "dumpsys", "activity", "services", PKG], timeout=15).stdout
                svc_all = adb(["shell", "dumpsys", "activity", "services"], timeout=15).stdout
                ms_dump = adb(["shell", "dumpsys", "media_session"], timeout=15).stdout
                ok = (
                    fs_res.returncode == 0
                    and bool(clean_state)
                    and get_pid() == ""
                    and "PlaybackService" not in svc_pkg
                    and "PlaybackService" not in svc_all
                    and not parse_monochrome_media_session(ms_dump)["found"]
                )
                return ok, svc_pkg, ms_dump

            repeat_attempts = 3
            repeat_summaries: list[str] = []
            repeat_all_pass = True
            for attempt in range(1, repeat_attempts + 1):
                att_diag: list[str] = []
                pre_clean_ok, pre_svc_pkg, pre_ms_dump = force_stop_and_verify_clean(att_diag)

                att_resume_json = out_dir / f"tmp_resume_repeat_{attempt}.json"
                att_resume_json.write_text(
                    json.dumps(
                        {
                            "tracks": [json.dumps(track1), json.dumps(track2)],
                            "sources": ["Context", "Context"],
                            "from": ["", ""],
                            "index": 0,
                            "position": 0,
                            "shuffle": False,
                            "repeat": 0,
                        }
                    ),
                    encoding="utf-8",
                )
                att_res_ok = push_file_run_as(att_resume_json, "files/resume.json", att_diag)
                att_resume_json.unlink(missing_ok=True)
                att_snap_ok = inject_widget_snapshot(
                    out_dir,
                    {
                        "trackId": "fx-play-1",
                        "albumId": "fx-alb-1",
                        "title": "Dawn Chorus",
                        "artist": "Monochrome Synth",
                        "artworkUri": dark_uri,
                        "hasPrevious": False,
                        "hasNext": True,
                    },
                    cleared_by_empty=False,
                    diag_log=att_diag,
                )

                log_offset = len(adb(["logcat", "-d"]).stdout.splitlines())
                att_pid = ""
                host_reloaded = False
                if pre_clean_ok and att_res_ok and att_snap_ok:
                    wake_cmd = (
                        f"am broadcast -a androidx.profileinstaller.action.SKIP_FILE "
                        f"-n {shlex.quote(PROFILE_RECEIVER)} -f 0x00000020"
                    )
                    bc = adb_shell_cmd(wake_cmd, timeout=20)
                    att_pid = wait_for(lambda: get_pid() or None, timeout_s=8.0, interval_s=0.3) or ""
                    att_diag.append(
                        f"wake_stopped_pkg rc={bc.returncode} stdout={bc.stdout.strip()!r} "
                        f"stderr={bc.stderr.strip()!r} pid={att_pid!r}"
                    )
                    if att_pid:
                        host_reloaded = bool(
                            wait_for(
                                lambda: (
                                    True
                                    if any(
                                        "WidgetHost" in ln
                                        and "updated size=SIZE_4X2" in ln
                                        and "active=true" in ln
                                        for ln in adb(["logcat", "-d"]).stdout.splitlines()[log_offset:]
                                    )
                                    else None
                                ),
                                timeout_s=10.0,
                                interval_s=0.3,
                            )
                        )
                        att_diag.append(f"widget_host_fresh_remoteviews={host_reloaded}")

                go_home_ready(out_dir, f"ui-4b-repeat-{attempt}-home.xml")
                att_ui_ready = None
                if pre_clean_ok and att_res_ok and att_snap_ok and att_pid and host_reloaded:
                    att_ui_ready = wait_for(
                        lambda: (
                            lambda r: r
                            if check_both_widgets_show_fixture(r, "Dawn Chorus", "Monochrome Synth")[0]
                            and find_wide_control(r, "widget_btn_play_pause", "Play") is not None
                            else None
                        )(dump_ui(out_dir, f"ui-4b-repeat-{attempt}-ready.xml")),
                        timeout_s=12.0,
                        interval_s=0.5,
                    )

                svc_before_tap = adb(["shell", "dumpsys", "activity", "services", PKG], timeout=15).stdout
                svc_all_before_tap = adb(["shell", "dumpsys", "activity", "services"], timeout=15).stdout
                ms_before_info, ms_before_dump = sample_playback_state()
                no_service_before_tap = (
                    "PlaybackService" not in svc_before_tap
                    and "PlaybackService" not in svc_all_before_tap
                    and not bool(ms_before_info.get("found"))
                )
                preconditions_ok = bool(
                    pre_clean_ok
                    and att_res_ok
                    and att_snap_ok
                    and att_pid
                    and host_reloaded
                    and att_ui_ready is not None
                    and no_service_before_tap
                )

                att_ui_playing = None
                att_svc_1 = ""
                att_svc_2 = ""
                att_info1: dict[str, object] = {}
                att_info2: dict[str, object] = {}
                att_ms1 = ""
                att_ms2 = ""
                att_p1 = None
                att_p2 = None
                att_adv: dict[str, object] = {"advanced": False, "reason": "not_run"}
                att_svc_active = False
                att_fgs = False
                att_playing = False
                att_pos_adv = False
                att_ui_paused = None
                att_pause1: dict[str, object] = {}
                att_pause2: dict[str, object] = {}
                att_pause_dump1 = ""
                att_pause_dump2 = ""
                att_p_ms1 = None
                att_p_ms2 = None
                att_paused = False
                controller_survived = False

                if preconditions_ok:
                    att_play_btn = find_wide_control(att_ui_ready, "widget_btn_play_pause", "Play")
                    if att_play_btn is not None:
                        apx, apy = center(att_play_btn[1])
                        adb(["shell", "input", "tap", str(apx), str(apy)], timeout=15)

                    att_ui_playing = wait_for(
                        lambda: (
                            lambda r: r
                            if find_wide_control(r, "widget_btn_play_pause", "Pause") is not None
                            else None
                        )(dump_ui(out_dir, f"ui-4b-repeat-{attempt}-playing.xml")),
                        timeout_s=15.0,
                        interval_s=0.6,
                    )
                    att_svc_1 = adb(["shell", "dumpsys", "activity", "services", PKG], timeout=15).stdout
                    att_info1, att_ms1 = wait_for(
                        lambda: (lambda pair: pair if is_state_playing(pair[0]) else None)(sample_playback_state()),
                        timeout_s=5.0,
                        interval_s=0.3,
                    ) or sample_playback_state()
                    att_info2, att_ms2 = poll_fresh_playing_sample(att_info1, timeout_s=4.5, interval_s=0.4)
                    att_svc_2 = adb(["shell", "dumpsys", "activity", "services", PKG], timeout=15).stdout

                    att_svc_active = "PlaybackService" in att_svc_1 and "PlaybackService" in att_svc_2
                    att_fgs = "isForeground=true" in att_svc_1 and "isForeground=true" in att_svc_2
                    att_playing = is_state_playing(att_info1) and is_state_playing(att_info2)
                    att_p1 = att_info1.get("position_ms")
                    att_p2 = att_info2.get("position_ms")

                    att_pause_btn = find_wide_control(att_ui_playing, "widget_btn_play_pause", "Pause")
                    if att_pause_btn is not None:
                        apax, apay = center(att_pause_btn[1])
                        adb(["shell", "input", "tap", str(apax), str(apay)], timeout=15)
                    att_ui_paused = wait_for(
                        lambda: (
                            lambda r: r
                            if find_wide_control(r, "widget_btn_play_pause", "Play") is not None
                            else None
                        )(dump_ui(out_dir, f"ui-4b-repeat-{attempt}-paused.xml")),
                        timeout_s=12.0,
                        interval_s=0.6,
                    )
                    att_pause1, att_pause_dump1 = wait_for(
                        lambda: (lambda pair: pair if is_state_paused(pair[0]) else None)(sample_playback_state()),
                        timeout_s=5.0,
                        interval_s=0.3,
                    ) or sample_playback_state()
                    time.sleep(1.0)
                    att_pause2, att_pause_dump2 = sample_playback_state()
                    att_p_ms1 = att_pause1.get("position_ms")
                    att_p_ms2 = att_pause2.get("position_ms")
                    att_paused = (
                        att_ui_paused is not None
                        and is_state_paused(att_pause1)
                        and is_state_paused(att_pause2)
                        and isinstance(att_p_ms1, int)
                        and isinstance(att_p_ms2, int)
                        and abs(att_p_ms2 - att_p_ms1) <= 50
                        and att_p_ms2 < 115000
                    )

                att_cleanup_verified, post_svc, post_ms_dump = force_stop_and_verify_clean(att_diag)

                att_lc_slice = adb(["logcat", "-d", "-v", "time"]).stdout.splitlines()[log_offset:]
                att_lc_filtered = [
                    line
                    for line in att_lc_slice
                    if any(
                        tag in line
                        for tag in (
                            "PlaybackService",
                            "ExoPlayer",
                            "MediaSession",
                            "WidgetAction",
                            "WidgetHost",
                            "AudioTrack",
                            PKG,
                        )
                    )
                ]
                has_exec_log = any("WidgetActionDispatcher" in ln and "executed_local" in ln for ln in att_lc_filtered)
                has_release_log = any("WidgetActionDispatcher" in ln and "controller_release" in ln for ln in att_lc_filtered)
                destroyed_early = any("PlaybackService onDestroy" in ln for ln in att_lc_filtered)
                controller_survived = att_svc_active and att_fgs and has_exec_log and has_release_log and not destroyed_early
                if preconditions_ok:
                    att_adv = evaluate_playback_advancement(
                        [att_info1, att_info2],
                        pause_samples=[att_pause1, att_pause2],
                        expected_track_desc="Dawn Chorus",
                        play_dispatched=has_exec_log,
                        fgs_owned=att_svc_active and att_fgs,
                        controller_survived=controller_survived,
                        paused_verified=att_paused,
                    )
                    att_pos_adv = bool(att_adv["advanced"])

                (out_dir / f"phase4b-repeat-attempt-{attempt}.txt").write_text(
                    "\n".join(att_diag)
                    + f"\npre_clean_ok={pre_clean_ok}, preconditions_ok={preconditions_ok}, no_service_before_tap={no_service_before_tap}\n"
                    + f"pid={att_pid}, host_reloaded={host_reloaded}\n"
                    + f"svc_active={att_svc_active}, fgs={att_fgs}, playing={att_playing}, pos=({att_p1}->{att_p2}), "
                    + f"updated=({att_info1.get('updated_ms')}->{att_info2.get('updated_ms')}), "
                    + f"observed=({att_info1.get('observed_at_ms')}->{att_info2.get('observed_at_ms')}), "
                    + f"adv_reason={att_adv.get('reason')}, controller_survived={controller_survived}, "
                    + f"paused={att_paused}, pause_pos=({att_p_ms1}->{att_p_ms2}), "
                    + f"pause_updated=({att_pause1.get('updated_ms')}->{att_pause2.get('updated_ms')}), "
                    + f"cleanup={att_cleanup_verified}\n"
                    + "=== PRE_SVC_CLEANUP ===\n"
                    + pre_svc_pkg
                    + "\n=== SVC_BEFORE_TAP ===\n"
                    + svc_before_tap
                    + "\n=== MEDIA_BEFORE_TAP ===\n"
                    + ms_before_dump
                    + "\n=== SVC_1 ===\n"
                    + att_svc_1
                    + "\n=== SVC_2 ===\n"
                    + att_svc_2
                    + "\n=== MEDIA_1 ===\n"
                    + att_ms1
                    + "\n=== MEDIA_2 ===\n"
                    + att_ms2
                    + "\n=== PAUSE_1 ===\n"
                    + att_pause_dump1
                    + "\n=== PAUSE_2 ===\n"
                    + att_pause_dump2
                    + "\n=== POST_CLEANUP_SVC ===\n"
                    + post_svc
                    + "\n=== LOGCAT_SLICE ===\n"
                    + "\n".join(att_lc_filtered)
                    + "\n",
                    encoding="utf-8",
                )

                att_pass = (
                    preconditions_ok
                    and att_ui_playing is not None
                    and att_svc_active
                    and att_fgs
                    and att_playing
                    and att_pos_adv
                    and controller_survived
                    and att_paused
                    and att_cleanup_verified
                )
                if not att_pass:
                    repeat_all_pass = False
                repeat_summaries.append(
                    f"#{attempt}:{'PASS' if att_pass else 'FAIL'}"
                    f"(pre={preconditions_ok},svc={att_svc_active},fgs={att_fgs},pos={att_p1}->{att_p2},"
                    f"pause_pos={att_p_ms1}->{att_p_ms2},adv={att_adv.get('reason')},"
                    f"survived={controller_survived},pause={att_paused},clean={att_cleanup_verified})"
                )

            record(
                "Phase 4B repeatable cold-start Play stability (3x)",
                "PASS" if repeat_all_pass else "FAIL",
                "; ".join(repeat_summaries),
            )
            # Re-wake MonoApp cleanly so subsequent Launcher3 resize & removal checks receive AppWidget broadcasts.
            adb_shell_cmd(
                f"am broadcast -a androidx.profileinstaller.action.SKIP_FILE "
                f"-n {shlex.quote(PROFILE_RECEIVER)} -f 0x00000020",
                timeout=20,
            )
            wait_for(lambda: get_pid() or None, timeout_s=8.0, interval_s=0.3)
            go_home_ready(out_dir, "ui-4b-cleanup-home.xml")
            lc_raw = adb(["shell", "logcat", "-d", "-v", "time", "-t", "500"], timeout=15).stdout
            lc_lines = [
                line
                for line in lc_raw.splitlines()
                if any(
                    tag in line
                    for tag in (
                        "PlaybackService",
                        "ExoPlayer",
                        "MediaSession",
                        "MediaNotification",
                        "WidgetAction",
                        "LocalFirstDataSource",
                        "AudioTrack",
                        "MainActivity",
                        "AndroidRuntime",
                        PKG,
                    )
                )
            ]
            (out_dir / "phase4b-logcat.txt").write_text("\n".join(lc_lines) + "\n", encoding="utf-8")
            phase4b_diag.append(f"logcat_relevant_lines={len(lc_lines)}")
        else:
            for name in (
                "Phase 4B widget Play from background & FGS start",
                "Phase 4B widget Favourite toggle",
                "Phase 4B widget Next track transition",
                "Phase 4B widget Previous restart (>3s) & skip (<=3s)",
                "Phase 4B widget Pause stops playback",
                "Phase 4B cold & warm Now Playing navigation",
                "Phase 4B repeatable cold-start Play stability (3x)",
            ):
                record(name, "NOT TESTED", "Blocked because Phase 4B offline audio fixture setup failed")
        (out_dir / "phase4b-diagnostics.txt").write_text("\n".join(phase4b_diag) + "\n", encoding="utf-8")

        # Capture Launcher3 + AppWidgetService diagnostics and test each widget's expand -> contract resize
        # independently with free adjacent launcher rows.
        def capture_widget_runtime_details(aw_text: str, widget_id: int) -> str:
            aw_lines = aw_text.splitlines()
            aw_snippet = "not_found"
            for idx, line in enumerate(aw_lines):
                if f"id={widget_id}" in line or f"appWidgetId={widget_id}" in line or f"] id={widget_id}" in line:
                    aw_snippet = " | ".join(l.strip() for l in aw_lines[idx : min(len(aw_lines), idx + 6)])
                    break
            launcher_dump = adb(["shell", "dumpsys", "activity", "com.android.launcher3.Launcher"], timeout=15).stdout
            launcher_lines = [
                l.strip()
                for l in launcher_dump.splitlines()
                if (
                    f"appWidgetId={widget_id}" in l
                    or f"id={widget_id}" in l
                    or "NowPlaying" in l
                    or "appWidgetMin" in l
                    or "LauncherAppWidgetHostView" in l
                )
            ]
            return f"appwidget=[{aw_snippet}] launcher=[{' || '.join(launcher_lines[:8])}]"

        def attempt_single_resize(
            kind: str,
            tag: str,
            step_label: str,
            prefer_grow: bool,
            shot_name: str,
        ) -> tuple[bool, dict]:
            home_pre = go_home_ready(out_dir, f"ui-before-resize-{tag}-{step_label}.xml")
            targets = [w for w in collect_workspace_widgets(home_pre) if classify_workspace_widget(w) == kind]
            if not targets:
                return False, {"error": f"no {kind} widget on workspace"}
            aw_before = dumpsys_appwidget()
            (out_dir / f"appwidget-before-resize-{tag}-{step_label}.txt").write_text(aw_before, encoding="utf-8")
            ids_before = get_bound_widget_ids(aw_before)[kind]
            if not ids_before:
                return False, {"error": f"no bound {kind} widget ID"}
            target_id = ids_before[0]
            opts_before = capture_widget_runtime_details(aw_before, target_id)
            before_b = targets[0]["bounds"]
            before_h = before_b[3] - before_b[1]
            rx, ry = center(before_b)

            adb(["shell", "input", "swipe", str(rx), str(ry), str(rx), str(ry), "1100"])
            time.sleep(0.6)
            resize_ui = dump_ui(out_dir, f"ui-resize-handles-{tag}-{step_label}.xml")
            bhandle = find_node(resize_ui, res_id_contains="widget_resize_bottom_handle")
            thandle = find_node(resize_ui, res_id_contains="widget_resize_top_handle")
            deltas = [
                ("bottom_grow", bhandle, 400),
                ("bottom_grow_far", bhandle, 520),
                ("top_grow", thandle, -400),
                ("top_grow_far", thandle, -520),
            ] if prefer_grow else [
                ("bottom_shrink", bhandle, -400),
                ("bottom_shrink_far", bhandle, -520),
                ("top_shrink", thandle, 400),
                ("top_shrink_far", thandle, 520),
            ]
            for label, handle, delta_y in deltas:
                if handle is None:
                    continue
                hx, hy = center(handle[1])
                ty = max(220, min(2035, hy + delta_y))
                adb(["shell", "input", "draganddrop", str(hx), str(hy), str(hx), str(ty), "1600"])
                time.sleep(0.7)
                adb(["shell", "input", "keyevent", "KEYCODE_BACK"])
                after_ui = go_home_ready(out_dir, f"ui-after-resize-{tag}-{step_label}-{label}.xml")
                aw_after = dumpsys_appwidget()
                (out_dir / f"appwidget-after-resize-{tag}-{step_label}.txt").write_text(aw_after, encoding="utf-8")
                ids_after = get_bound_widget_ids(aw_after)[kind]
                opts_after = capture_widget_runtime_details(aw_after, target_id)
                after_targets = [w for w in collect_workspace_widgets(after_ui) if classify_workspace_widget(w) == kind]
                if after_targets and ids_after == ids_before:
                    after_b = after_targets[0]["bounds"]
                    after_h = after_b[3] - after_b[1]
                    changed = (after_h - before_h >= 150) if prefer_grow else (before_h - after_h >= 150)
                    if changed:
                        screencap(out_dir, shot_name)
                        return True, {
                            "id": target_id,
                            "ids_after": ids_after,
                            "label": label,
                            "before": before_b,
                            "after": after_b,
                            "before_dims": fmt_dims(before_b),
                            "after_dims": fmt_dims(after_b),
                            "opts_before": opts_before,
                            "opts_after": opts_after,
                        }
                adb(["shell", "input", "swipe", str(rx), str(ry), str(rx), str(ry), "1100"])
                time.sleep(0.5)
                next_ui = dump_ui(out_dir, f"ui-resize-retry-{tag}-{step_label}-{label}.xml")
                bhandle = find_node(next_ui, res_id_contains="widget_resize_bottom_handle")
                thandle = find_node(next_ui, res_id_contains="widget_resize_top_handle")
            adb(["shell", "input", "keyevent", "KEYCODE_BACK"])
            screencap(out_dir, shot_name)
            return False, {"id": target_id, "before": before_b, "opts_before": opts_before, "error": "bounds unchanged"}

        def resize_widget_expand_then_contract(kind: str, tag: str, shot_exp: str, shot_con: str) -> tuple[bool, str]:
            # Start with expansion first (works even when minSpanY=2 blocks shrinking below 2 rows),
            # then contract back to original height, preserving the exact same widget ID.
            ok1, info1 = attempt_single_resize(kind, tag, "expand", prefer_grow=True, shot_name=shot_exp)
            if not ok1:
                return False, f"expand failed: {info1}"
            ok2, info2 = attempt_single_resize(kind, tag, "contract", prefer_grow=False, shot_name=shot_con)
            same_id = info1["id"] == info2.get("id") and info1["ids_after"] == info2.get("ids_after")
            summary = (
                f"id={info1['id']} preserved={same_id}; "
                f"expand({info1['label']}): {info1['before_dims']} -> {info1['after_dims']}; "
                f"contract({info2.get('label', 'fail')}): {info2.get('before_dims', info2.get('before'))} -> {info2.get('after_dims', info2.get('error'))}; "
                f"opts0={info1['opts_before']}; opts1={info1['opts_after']}; opts2={info2.get('opts_after')}"
            )
            return (ok1 and ok2 and same_id), summary

        wide_resize_ok, wide_resize_detail = False, "not run"
        compact_resize_ok, compact_resize_detail = False, "not run"

        # 7. Widget removal & re-addition sequence + independent resize tests while adjacent rows are free
        # 7a: Remove compact while wide remains bound -> rows 2..4 below wide are now free for wide resize!
        rem1_ok, rem1_info = remove_widget_from_workspace(out_dir, "compact", "step1-compact", placement_diag)
        if rem1_ok:
            try:
                wide_resize_ok, wide_resize_detail = resize_widget_expand_then_contract(
                    "wide", "wide", "12-after-resize-wide-expanded.png", "12b-after-resize-wide-contracted.png"
                )
                aspect_diag.append(f"Wide resize roundtrip: ok={wide_resize_ok} ({wide_resize_detail})")
            except Exception as exc:
                wide_resize_detail = f"exception: {exc}"
                aspect_diag.append(f"Wide resize exception: {exc}")

        # 7b: Re-add compact and verify new widget ID
        readd1_ok = False
        readd1_info: dict = {}
        if rem1_ok:
            readd1_ok, readd1_info = add_widget_from_picker(
                out_dir,
                "Now Playing Artwork",
                "NowPlayingCompactWidgetProvider",
                span_cols=2,
                span_rows=1,
                preferred_points=[(643, 1665)],
                tag="readd-compact",
                diag_log=placement_diag,
            )
        go_home_ready(out_dir, "ui-after-readd-compact.xml")
        screencap(out_dir, "10-after-compact-readd.png")

        # 7c: Remove wide first -> rows 0..1 above compact are now free for compact resize!
        rem_all_wide_ok, _ = remove_widget_from_workspace(out_dir, "wide", "step3-wide", placement_diag)
        if rem_all_wide_ok:
            try:
                compact_resize_ok, compact_resize_detail = resize_widget_expand_then_contract(
                    "compact", "compact", "12c-after-resize-compact-expanded.png", "12d-after-resize-compact-contracted.png"
                )
                aspect_diag.append(f"Compact resize roundtrip: ok={compact_resize_ok} ({compact_resize_detail})")
            except Exception as exc:
                compact_resize_detail = f"exception: {exc}"
                aspect_diag.append(f"Compact resize exception: {exc}")

        record(
            "Widget resizing (expand + contract, same ID + options)",
            "PASS" if (wide_resize_ok and compact_resize_ok) else "FAIL",
            f"wide={wide_resize_detail}; compact={compact_resize_detail}",
            required=False,
        )

        rem_all_compact_ok, _ = remove_widget_from_workspace(out_dir, "compact", "step3-compact", placement_diag)
        aw_empty = dumpsys_appwidget()
        (out_dir / "appwidget-after-all-removed.txt").write_text(aw_empty, encoding="utf-8")
        empty_ids = get_bound_widget_ids(aw_empty)
        screencap(out_dir, "11-after-all-removed.png")

        # 7d: Re-add wide after all widgets removed
        readd_after_zero_ok = False
        readd_after_zero_info: dict = {}
        if rem_all_wide_ok and rem_all_compact_ok and empty_ids == {"wide": [], "compact": []}:
            readd_after_zero_ok, readd_after_zero_info = add_widget_from_picker(
                out_dir,
                "Now Playing",
                "NowPlayingWideWidgetProvider",
                span_cols=4,
                span_rows=1,
                preferred_points=[(540, 910)],
                tag="readd-after-zero",
                diag_log=placement_diag,
            )
        final_aw = dumpsys_appwidget()
        final_ids = get_bound_widget_ids(final_aw)
        go_home_ready(out_dir, "ui-after-final-readd.xml")
        screencap(out_dir, "13-after-final-readd.png")

        removal_pass = (
            rem1_ok
            and readd1_ok
            and rem_all_wide_ok
            and rem_all_compact_ok
            and empty_ids == {"wide": [], "compact": []}
            and readd_after_zero_ok
            and len(final_ids["wide"]) >= 1
        )
        record(
            "Launcher3 widget removal & re-addition",
            "PASS" if removal_pass else "FAIL",
            f"rem_compact={rem1_ok}({rem1_info.get('after')}), readd_compact={readd1_ok}, "
            f"all_removed_ids={empty_ids}, readd_after_zero={readd_after_zero_ok}, final_ids={final_ids}",
        )
    else:
        for name in (
            "Fixture file transfer & snapshot injection",
            "Dark vibrant artwork fixture",
            "Bright artwork contrast fixture",
            "Dynamic palette changes",
            "Long metadata ellipsizing fixture",
            "Missing artwork fallback fixture",
            "Ordinary process death recreation",
            "Launcher3 widget removal & re-addition",
        ):
            record(name, "NOT TESTED", "Blocked because initial widget placement failed")

    # Collect final diagnostics
    (out_dir / "placement-diagnostics.txt").write_text("\n".join(placement_diag) + "\n", encoding="utf-8")
    (out_dir / "fixture-diagnostics.txt").write_text("\n".join(fixture_diag) + "\n", encoding="utf-8")
    (out_dir / "aspect-ratio-diagnostics.txt").write_text("\n".join(aspect_diag) + "\n", encoding="utf-8")
    (out_dir / "appwidget-final.txt").write_text(dumpsys_appwidget(), encoding="utf-8")
    full_log = adb(["logcat", "-d"]).stdout
    (out_dir / "logcat.txt").write_text(full_log, encoding="utf-8")
    fatal_any = [
        line
        for line in full_log.splitlines()
        if "FATAL EXCEPTION" in line
        or "AndroidRuntime" in line
        or "ForegroundServiceStartNotAllowedException" in line
    ]
    (out_dir / "fatal-errors.txt").write_text("\n".join(fatal_any) + "\n", encoding="utf-8")

    # Markdown summary
    summary_lines = [
        "### Temporary Android Emulator Validation Summary (API 34 x86_64)",
        "",
        "| Check | Scope | Status | Details |",
        "| --- | --- | --- | --- |",
    ]
    for name, status, detail, required in results:
        safe_detail = detail.replace("|", "\\|")
        scope = "Required" if required else "Optional"
        summary_lines.append(f"| {name} | {scope} | **{status}** | {safe_detail} |")
    summary_lines += [
        "",
        "> Note: Phase 4A/4A.1 visual checks exercise paused `RESUME` rendering via `WidgetStateStore` (`now_playing_widget.xml`), while Phase 4B interactive checks inject deterministic offline WAV `downloads.json` + `resume.json` fixtures to verify background Play (`PlaybackService` FGS), Favourite toggle, Next/Previous track transitions, Pause, and 2x2 Now Playing navigation without external network credentials.",
    ]
    summary_text = "\n".join(summary_lines) + "\n"
    (out_dir / "validation-summary.md").write_text(summary_text, encoding="utf-8")
    step_summary = os.environ.get("GITHUB_STEP_SUMMARY")
    if step_summary:
        with open(step_summary, "a", encoding="utf-8") as fh:
            fh.write(summary_text)

    required_failed = any(req and st != "PASS" for _, st, _, req in results)
    return 1 if required_failed else 0


if __name__ == "__main__":
    raise SystemExit(main())
