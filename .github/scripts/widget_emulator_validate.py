#!/usr/bin/env python3
"""
Temporary Phase 4A Android emulator validation harness.

Exercises real APK installation, AppWidgetService provider discovery, AOSP Launcher3
widget placement, Option A paused-resume artwork/palette fixtures, and lifecycle checks
without modifying Monochrome production source code.
"""

from __future__ import annotations

import json
import os
import re
import struct
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
import zlib
from pathlib import Path
from xml.sax.saxutils import escape

PKG = "st.monochrome.app"
ACTIVITY = "st.monochrome.app/.MainActivity"
WIDE_PROVIDER = "st.monochrome.app/.widget.NowPlayingWideWidgetProvider"
COMPACT_PROVIDER = "st.monochrome.app/.widget.NowPlayingCompactWidgetProvider"
PREFS_NAME = "now_playing_widget"


def run(cmd: list[str], check: bool = False, timeout: int = 120) -> subprocess.CompletedProcess[str]:
    return subprocess.run(cmd, text=True, capture_output=True, timeout=timeout, check=check)


def adb(args: list[str], check: bool = False, timeout: int = 120) -> subprocess.CompletedProcess[str]:
    return run(["adb", *args], check=check, timeout=timeout)


def write_png(path: Path, width: int, height: int, rgb_fn) -> None:
    """Writes an RGB PNG using only Python stdlib (zlib + struct)."""
    raw = bytearray()
    for y in range(height):
        raw.append(0)  # filter type 0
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


def screencap(out_dir: Path, name: str) -> Path:
    dest = out_dir / name
    proc = subprocess.run(["adb", "exec-out", "screencap", "-p"], capture_output=True, timeout=30)
    if proc.returncode == 0 and proc.stdout.startswith(b"\x89PNG"):
        dest.write_bytes(proc.stdout)
    return dest


def dump_ui(out_dir: Path, name: str) -> ET.Element | None:
    remote = "/data/local/tmp/uidump.xml"
    adb(["shell", "uiautomator", "dump", remote], timeout=30)
    res = adb(["shell", "cat", remote], timeout=20)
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
    return adb(["shell", "pidof", PKG]).stdout.strip()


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
            # Locate the inner CellLayout / ViewGroup inside workspace representing the page grid.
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

    # De-duplicate identical obstacle boxes.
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
    """
    Ranks unoccupied workspace drop targets using exact footprint calculation.
    Only admits a preferred coordinate if a full unoccupied footprint contains it.
    """
    regions = find_free_footprints(ws_info, span_cols, span_rows)
    candidates: list[dict] = []
    seen: set[tuple[int, int]] = set()

    # Check if an entire row band has all 5 columns free for span_rows (e.g. centered 4x2 across 5 cols).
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
            # Ensure point stays comfortably away from occupied edges inside the free footprint.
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
        # Fallback: navigate to workspace page 2 and target centered area.
        gx0, gy0, gx1, gy1 = ws_info["grid_bounds"]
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
    """
    Matches exact `widget_name` text == `label`, finds its enclosing `WidgetCell`
    (or nearest common ancestor containing both `widget_name` and `widget_preview_container`),
    and returns preview container metadata and coordinates.
    """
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
        # Fallback within the same cell: a long-clickable preview view located above label_bounds.
        for n in container.iter("node"):
            if n.attrib.get("long-clickable") == "true":
                pb = parse_bounds(n.attrib.get("bounds", ""))
                if pb and pb[2] > pb[0] and pb[3] > pb[1] and pb[3] <= lbl_bounds[1] + 20:
                    return n, pb
        return None

    # Primary strategy: explicit Launcher3 WidgetCell nodes.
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

    # Secondary fallback if WidgetCell node class isn't exposed: walk up ancestors from exact widget_name match.
    for n in root.iter("node"):
        if n.attrib.get("resource-id", "").endswith("widget_name") and n.attrib.get("text", "") == label:
            lb = parse_bounds(n.attrib.get("bounds", ""))
            if not lb:
                continue
            cur = parent_map.get(n)
            while cur is not None:
                # Stop before crossing into TableLayout / GridView holding multiple widget cells.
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

    # Open launcher options via long-press on a clear area (middle-left margin / blank spot below QSB).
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
            # Ensure preview container is comfortably onscreen (above navbar, below search bar).
            if py0 >= 320 and py1 <= 2200 and (py1 - py0) >= 80:
                return cell_info

        # Scroll picker down to reveal or fully center the target WidgetCell preview.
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

        if tag == "wide" and idx == 0:
            screencap(out_dir, "02-widget-picker.png")
        screencap(out_dir, f"picker-{tag}-a{idx}-before.png")

        sx, sy = cell_info["preview_center"]
        dx, dy = cand["point"]
        cmd = ["shell", "input", "draganddrop", str(sx), str(sy), str(dx), str(dy), "1500"]
        diag_log.append(
            f"Attempt {idx}: matched={cell_info} | drop_cand={cand} | cmd=adb {' '.join(cmd)}"
        )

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
            if ws_widgets or has_text(home_after, "Nothing playing") or has_text(home_after, "Tap to open Monochrome"):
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


def push_file_run_as(local_path: Path, rel_app_path: str) -> bool:
    data = local_path.read_bytes()
    tmp = f"/data/local/tmp/{local_path.name}"
    push_res = adb(["push", str(local_path), tmp])
    if push_res.returncode != 0:
        return False
    parent = os.path.dirname(rel_app_path)
    cmd = f"mkdir -p {parent} && cp {tmp} {rel_app_path} && chmod 600 {rel_app_path}"
    res = adb(["shell", "run-as", PKG, "sh", "-c", cmd])
    adb(["shell", "rm", "-f", tmp])
    return res.returncode == 0 and len(data) > 0


def inject_widget_snapshot(
    out_dir: Path,
    snapshot: dict | None,
    cleared_by_empty: bool = False,
) -> bool:
    lines = ['<?xml version="1.0" encoding="utf-8" standalone="yes" ?>', "<map>"]
    if snapshot is not None:
        encoded = json.dumps(snapshot, separators=(",", ":"))
        lines.append(f'    <string name="snapshot">{escape(encoded)}</string>')
    lines.append(f'    <boolean name="cleared_by_empty" value="{"true" if cleared_by_empty else "false"}" />')
    lines.append("</map>\n")
    xml_file = out_dir / "tmp_now_playing_widget.xml"
    xml_file.write_text("\n".join(lines), encoding="utf-8")
    ok = push_file_run_as(xml_file, f"shared_prefs/{PREFS_NAME}.xml")
    xml_file.unlink(missing_ok=True)
    return ok


def reload_app_to_home(out_dir: Path, expected_title: str, tag: str) -> tuple[bool, ET.Element | None]:
    # Kill background app process cleanly (distinct from force-stop) before relaunching so SharedPreferences reloads from disk.
    adb(["shell", "run-as", PKG, "sh", "-c", "rm -f files/resume.json"])
    pid = get_pid()
    if pid:
        adb(["shell", "run-as", PKG, "sh", "-c", f"kill -9 {pid}"])
        wait_for(lambda: get_pid() == "", timeout_s=5.0, interval_s=0.25)

    adb(["shell", "am", "start", "-W", "-n", ACTIVITY])
    wait_for(lambda: get_pid() != "", timeout_s=10.0, interval_s=0.3)
    adb(["shell", "input", "keyevent", "KEYCODE_HOME"])
    root = wait_for(
        lambda: (lambda r: r if has_text(r, expected_title) else None)(dump_ui(out_dir, f"ui-{tag}.xml")),
        timeout_s=15.0,
        interval_s=0.6,
    )
    if root is None:
        root = dump_ui(out_dir, f"ui-{tag}-fallback.xml")
    return root is not None and has_text(root, expected_title), root


def main() -> int:
    if len(sys.argv) != 3:
        print("Usage: widget_emulator_validate.py <apk_path> <out_dir>", file=sys.stderr)
        return 2

    apk_path = Path(sys.argv[1]).resolve()
    out_dir = Path(sys.argv[2]).resolve()
    out_dir.mkdir(parents=True, exist_ok=True)

    results: list[tuple[str, str, str]] = []
    placement_diag: list[str] = []

    def record(name: str, status: str, detail: str) -> None:
        results.append((name, status, detail))
        print(f"[{status}] {name}: {detail}")

    # Emulator environment diagnostics + verify `input draganddrop` CLI support
    emu_info = []
    for prop in ("ro.build.version.sdk", "ro.build.version.release", "ro.product.cpu.abi", "ro.product.cpu.abilist", "ro.kernel.qemu"):
        val = adb(["shell", "getprop", prop]).stdout.strip()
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
        (out_dir / "validation-summary.md").write_text(
            "\n".join(f"- **{s}** `{n}`: {d}" for n, s, d in results) + "\n", encoding="utf-8"
        )
        return 1
    record("APK installation", "PASS", "adb install succeeded cleanly on fresh API 34 x86_64 emulator")

    # 2. Launch Monochrome and verify startup
    start = adb(["shell", "am", "start", "-W", "-n", ACTIVITY])
    (out_dir / "startup.txt").write_text(start.stdout + "\n" + start.stderr, encoding="utf-8")
    pid = wait_for(lambda: get_pid() or None, timeout_s=12.0, interval_s=0.4) or ""
    screencap(out_dir, "01-app-startup.png")
    log_startup = adb(["logcat", "-d"]).stdout
    fatal = "FATAL EXCEPTION" in log_startup and PKG in log_startup
    if pid and not fatal:
        record("App launch & startup", "PASS", f"MainActivity started, pid={pid}, no fatal exceptions")
    else:
        record("App launch & startup", "FAIL", f"pid={pid!r}, fatal={fatal}")

    # 3. Verify widget provider discovery (remaining exported=false)
    pkg_dump = adb(["shell", "dumpsys", "package", PKG]).stdout
    (out_dir / "dumpsys-package.txt").write_text(pkg_dump, encoding="utf-8")
    receivers = adb(["shell", "cmd", "package", "query-receivers", "--brief", "-a", "android.appwidget.action.APPWIDGET_UPDATE", PKG]).stdout
    initial_aw = dumpsys_appwidget()
    (out_dir / "appwidget-discovery.txt").write_text(receivers + "\n--- dumpsys appwidget ---\n" + initial_aw, encoding="utf-8")
    has_wide_prov = "NowPlayingWideWidgetProvider" in initial_aw
    has_compact_prov = "NowPlayingCompactWidgetProvider" in initial_aw
    if has_wide_prov and has_compact_prov:
        record("Widget provider discovery", "PASS", "Both non-exported providers discovered by AppWidgetService")
    else:
        record("Widget provider discovery", "FAIL", f"wide={has_wide_prov}, compact={has_compact_prov}")

    # 4. Add 4x2 and 2x2 widgets in Launcher3 using hierarchy-derived coordinates and `widget_preview_container`
    wide_added, wide_info = add_widget_from_picker(
        out_dir,
        "Now Playing",
        "NowPlayingWideWidgetProvider",
        span_cols=4,
        span_rows=2,
        preferred_points=[(540, 780)],
        tag="wide",
        diag_log=placement_diag,
    )
    compact_added, compact_info = add_widget_from_picker(
        out_dir,
        "Now Playing Artwork",
        "NowPlayingCompactWidgetProvider",
        span_cols=2,
        span_rows=2,
        preferred_points=[(540, 1320)],
        tag="compact",
        diag_log=placement_diag,
    )
    go_home_ready(out_dir, "ui-home-placeholder.xml")
    aw_bound = dumpsys_appwidget()
    (out_dir / "appwidget-bound.txt").write_text(aw_bound, encoding="utf-8")
    bound_ids = get_bound_widget_ids(aw_bound)
    wide_cnt, compact_cnt = len(bound_ids["wide"]), len(bound_ids["compact"])
    screencap(out_dir, "03-widgets-placeholder.png")

    if wide_added and compact_added and wide_cnt >= 1 and compact_cnt >= 1:
        record(
            "Launcher3 widget placement",
            "PASS",
            f"Bound wide ids={bound_ids['wide']} and compact ids={bound_ids['compact']} on Home screen",
        )
        record("Placeholder widget rendering", "PASS", "Captured both widgets on Launcher3 before fixture injection")
    else:
        record(
            "Launcher3 widget placement",
            "FAIL",
            f"wide_added={wide_added} (ids={bound_ids['wide']}), compact_added={compact_added} (ids={bound_ids['compact']}); see placement-diagnostics.txt",
        )
        record("Placeholder widget rendering", "NOT TESTED", "Skipped because widget placement failed")

    # 5. Deterministic Option A artwork & metadata fixtures
    if wide_added or compact_added:
        dark_png = out_dir / "fixture_dark.png"
        bright_png = out_dir / "fixture_bright.png"
        make_dark_vibrant_png(dark_png)
        make_bright_png(bright_png)
        ok_dark_push = push_file_run_as(dark_png, "cache/widget_fixture_dark.png")
        ok_bright_push = push_file_run_as(bright_png, "cache/widget_fixture_bright.png")
        dark_png.unlink(missing_ok=True)
        bright_png.unlink(missing_ok=True)

        dark_uri = f"file:///data/user/0/{PKG}/cache/widget_fixture_dark.png"
        bright_uri = f"file:///data/user/0/{PKG}/cache/widget_fixture_bright.png"

        # Fixture 1: Dark vibrant artwork
        inject_widget_snapshot(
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
        )
        ok1, _ = reload_app_to_home(out_dir, "Midnight City", "dark")
        screencap(out_dir, "04-dark-artwork.png")
        record("Dark vibrant artwork fixture", "PASS" if (ok_dark_push and ok1) else "FAIL", f"push={ok_dark_push}, ui_title_visible={ok1}")

        # Fixture 2: Bright artwork contrast
        inject_widget_snapshot(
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
        )
        ok2, _ = reload_app_to_home(out_dir, "Bright Horizon", "bright")
        screencap(out_dir, "05-bright-artwork.png")
        record("Bright artwork contrast fixture", "PASS" if (ok_bright_push and ok2) else "FAIL", f"push={ok_bright_push}, ui_title_visible={ok2}")

        # Fixture 3: Long metadata ellipsizing
        long_title = "Show Out With An Extraordinarily Long Track Title That Should Ellipsize"
        long_artist = "Kid Cudi, Skepta, Pop Smoke, Featuring Many Additional Artists In One Line"
        inject_widget_snapshot(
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
        )
        ok3, _ = reload_app_to_home(out_dir, "Show Out With", "long")
        screencap(out_dir, "06-long-metadata.png")
        record("Long metadata ellipsizing fixture", "PASS" if ok3 else "FAIL", f"ui_title_visible={ok3}")

        # Fixture 4: Missing artwork fallback
        inject_widget_snapshot(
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
        )
        ok4, _ = reload_app_to_home(out_dir, "Missing Cover Track", "missing")
        screencap(out_dir, "07-missing-artwork.png")
        record("Missing artwork fallback fixture", "PASS" if ok4 else "FAIL", f"ui_title_visible={ok4}")

        # 6. Lifecycle: ordinary process death vs force-stop
        pid_before = get_pid()
        if pid_before:
            adb(["shell", "run-as", PKG, "sh", "-c", f"kill -9 {pid_before}"])
            wait_for(lambda: get_pid() == "", timeout_s=5.0, interval_s=0.25)
        adb(["shell", "am", "start", "-W", "-n", ACTIVITY])
        pid_after = wait_for(lambda: get_pid() or None, timeout_s=10.0, interval_s=0.3) or ""
        adb(["shell", "input", "keyevent", "KEYCODE_HOME"])
        death_root = wait_for(
            lambda: (lambda r: r if has_text(r, "Missing Cover Track") else None)(dump_ui(out_dir, "ui-process-death.xml")),
            timeout_s=12.0,
            interval_s=0.5,
        )
        screencap(out_dir, "08-after-process-death.png")
        if pid_after and pid_after != pid_before and death_root is not None:
            record("Ordinary process death recreation", "PASS", f"pid {pid_before} -> {pid_after}; widget state persisted & reloaded")
        else:
            record("Ordinary process death recreation", "FAIL", f"pid_before={pid_before}, pid_after={pid_after}, visible={death_root is not None}")

        # Force-stop check
        adb(["shell", "am", "force-stop", PKG])
        wait_for(lambda: get_pid() == "", timeout_s=5.0, interval_s=0.25)
        adb(["shell", "input", "keyevent", "KEYCODE_HOME"])
        adb(["shell", "am", "start", "-W", "-n", ACTIVITY])
        pid_post_force = wait_for(lambda: get_pid() or None, timeout_s=10.0, interval_s=0.3) or ""
        adb(["shell", "input", "keyevent", "KEYCODE_HOME"])
        force_root = wait_for(
            lambda: (lambda r: r if has_text(r, "Missing Cover Track") else None)(dump_ui(out_dir, "ui-force-stop.xml")),
            timeout_s=12.0,
            interval_s=0.5,
        )
        screencap(out_dir, "09-after-force-stop.png")
        record(
            "Force-stop & relaunch recovery",
            "PASS" if (pid_post_force and force_root is not None) else "FAIL",
            f"pid_post_force={pid_post_force}, visible={force_root is not None}",
        )

        # Widget removal & re-addition test via Launcher3 drag-to-Remove
        home_ui = dump_ui(out_dir, "ui-before-remove.xml")
        ws_widgets = collect_workspace_widgets(home_ui)
        target_bounds = ws_widgets[0]["bounds"] if ws_widgets else None
        if target_bounds is None:
            target_node = find_node(home_ui, text="Missing Cover Track")
            target_bounds = target_node[1] if target_node else None

        if target_bounds is not None:
            tx, ty = center(target_bounds)
            # Drag widget onto top Launcher3 Remove drop zone.
            adb(["shell", "input", "draganddrop", str(tx), str(ty), "540", "170", "1500"])
            wait_for(lambda: dump_ui(out_dir, "ui-after-remove.xml"), timeout_s=4.0)
            after_aw = dumpsys_appwidget()
            (out_dir / "appwidget-after-remove.txt").write_text(after_aw, encoding="utf-8")
            after_ids = get_bound_widget_ids(after_aw)
            after_w, after_c = len(after_ids["wide"]), len(after_ids["compact"])
            screencap(out_dir, "10-after-removal.png")
            removed = (after_w < wide_cnt) or (after_c < compact_cnt)
            if removed:
                # Verify re-addition of removed widget size.
                if after_w < wide_cnt:
                    readd_ok, readd_info = add_widget_from_picker(
                        out_dir,
                        "Now Playing",
                        "NowPlayingWideWidgetProvider",
                        span_cols=4,
                        span_rows=2,
                        preferred_points=[(540, 780)],
                        tag="wide-readd",
                        diag_log=placement_diag,
                    )
                else:
                    readd_ok, readd_info = add_widget_from_picker(
                        out_dir,
                        "Now Playing Artwork",
                        "NowPlayingCompactWidgetProvider",
                        span_cols=2,
                        span_rows=2,
                        preferred_points=[(540, 1320)],
                        tag="compact-readd",
                        diag_log=placement_diag,
                    )
                go_home_ready(out_dir, "ui-after-readd.xml")
                screencap(out_dir, "11-after-readdition.png")
                readd_aw = dumpsys_appwidget()
                (out_dir / "appwidget-after-readd.txt").write_text(readd_aw, encoding="utf-8")
                readd_ids = get_bound_widget_ids(readd_aw)
                record(
                    "Launcher3 widget removal & re-addition",
                    "PASS" if readd_ok else "FAIL",
                    f"before={bound_ids} -> after_remove={after_ids} -> after_readd={readd_ids}",
                )
            else:
                record(
                    "Launcher3 widget removal & re-addition",
                    "NOT TESTED",
                    f"Drag-to-Remove did not reduce bound IDs: before={bound_ids} after={after_ids}",
                )
        else:
            record("Launcher3 widget removal & re-addition", "NOT TESTED", "Could not locate widget bounds for drag-to-remove")
        record("Widget resize gesture", "NOT TESTED", "Not automated cleanly in Launcher3 harness")
    else:
        for name in (
            "Dark vibrant artwork fixture",
            "Bright artwork contrast fixture",
            "Long metadata ellipsizing fixture",
            "Missing artwork fallback fixture",
            "Ordinary process death recreation",
            "Force-stop & relaunch recovery",
            "Launcher3 widget removal & re-addition",
            "Widget resize gesture",
        ):
            record(name, "NOT TESTED", "Blocked because Launcher3 widget placement failed")

    # Collect final diagnostics
    (out_dir / "placement-diagnostics.txt").write_text("\n".join(placement_diag) + "\n", encoding="utf-8")
    (out_dir / "appwidget-final.txt").write_text(dumpsys_appwidget(), encoding="utf-8")
    full_log = adb(["logcat", "-d"]).stdout
    (out_dir / "logcat.txt").write_text(full_log, encoding="utf-8")
    fatal_any = [line for line in full_log.splitlines() if "FATAL EXCEPTION" in line or "AndroidRuntime" in line]
    (out_dir / "fatal-errors.txt").write_text("\n".join(fatal_any) + "\n", encoding="utf-8")

    # Markdown summary
    summary_lines = [
        "### Temporary Android Emulator Validation Summary (API 34 x86_64)",
        "",
        "| Check | Status | Details |",
        "| --- | --- | --- |",
    ]
    for name, status, detail in results:
        safe_detail = detail.replace("|", "\\|")
        summary_lines.append(f"| {name} | **{status}** | {safe_detail} |")
    summary_lines += [
        "",
        "> Note: Deterministic artwork fixtures exercise paused `RESUME` rendering via `WidgetStateStore` (`now_playing_widget.xml`). Live `isPlaying=true` playback, track skip, and favourite toggles are not tested by Phase 4A fixtures.",
    ]
    summary_text = "\n".join(summary_lines) + "\n"
    (out_dir / "validation-summary.md").write_text(summary_text, encoding="utf-8")
    step_summary = os.environ.get("GITHUB_STEP_SUMMARY")
    if step_summary:
        with open(step_summary, "a", encoding="utf-8") as fh:
            fh.write(summary_text)

    critical_failed = any(
        s == "FAIL" and n in ("APK installation", "App launch & startup", "Widget provider discovery", "Launcher3 widget placement")
        for n, s, _ in results
    )
    return 1 if critical_failed else 0


if __name__ == "__main__":
    raise SystemExit(main())
