#!/usr/bin/env python3
"""
Parametric Adaptive + Monochrome App Icon Generator for GenAI System TTS.

Generates the Bridge 2 ("Sine-Wave Bridge") icon in the Quiet Vessels palette:
  - Radial background (#137D6E -> #095046)
  - Sculpted split ceramic vessels (#FFFFFF) bisected by a continuous
    analytical tangent-arc sinusoidal Mint waveform (#A2F2E2)
  - Material You 1-bit monochrome layer (#000000)

Invariants enforced on every run:
  - Foreground adaptive safe zone: max_r <= 33.0, min_feature >= 4.4, min_gap >= 4.0
  - Monochrome themed breathing room (0.88x baked around 54,54):
    max_r <= 29.5, min_feature >= 4.4, min_gap >= 3.6
  - Valid XML output for all 4 Android resource files

Usage:
  python3 scripts/generate_icon.py          # write XMLs into app/src/main/res
  python3 scripts/generate_icon.py --check  # verify checked-in XMLs match byte-for-byte
"""

from __future__ import annotations

import argparse
import math
import sys
import xml.etree.ElementTree as ET
from dataclasses import dataclass, field
from pathlib import Path
from typing import Iterable

DEFAULT_RES_DIR = Path(__file__).resolve().parent.parent / "app" / "src" / "main" / "res"

CX = 54.0
CY = 54.0
SAFE_R = 33.0
MONO_SCALE = 0.88
MONO_SAFE_R = 29.5
MIN_FEATURE_LIMIT = 4.4
MIN_FG_GAP_LIMIT = 4.0
MIN_MONO_GAP_LIMIT = 3.6

PALETTE = {
    "teal_hi": "#137D6E",
    "teal_lo": "#095046",
    "mint": "#A2F2E2",
    "white": "#FFFFFF",
}

ADAPTIVE_ICON_XML = """<?xml version="1.0" encoding="utf-8"?>
<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
    <background android:drawable="@drawable/ic_launcher_background" />
    <foreground android:drawable="@drawable/ic_launcher_foreground" />
    <monochrome android:drawable="@drawable/ic_launcher_monochrome" />
</adaptive-icon>
"""


def fmt(v: float) -> str:
    s = f"{v:.2f}"
    if "." in s:
        s = s.rstrip("0").rstrip(".")
    return "0" if s == "-0" else s


@dataclass
class Shape:
    """Single closed vector subpath plus densely sampled boundary points."""

    d: str
    points: list[tuple[float, float]] = field(default_factory=list)


@dataclass
class PathElem:
    d: str
    fill: str
    fill_rule: str = "nonzero"


@dataclass
class BackgroundSpec:
    color_start: str
    color_end: str


@dataclass
class IconSpec:
    background: BackgroundSpec
    foreground: list[PathElem]
    monochrome: list[PathElem]
    shapes_fg: list[Shape]
    shapes_mono: list[Shape]
    min_feature: float
    min_fg_gap: float
    min_mono_feature: float
    min_mono_gap: float


def sample_line_points(
    p1: tuple[float, float], p2: tuple[float, float], steps: int = 16
) -> list[tuple[float, float]]:
    return [
        (p1[0] + (p2[0] - p1[0]) * (i / steps), p1[1] + (p2[1] - p1[1]) * (i / steps))
        for i in range(steps + 1)
    ]


def sample_arc_points(
    cx: float,
    cy: float,
    r: float,
    a_start: float,
    a_end: float,
    steps: int = 28,
) -> list[tuple[float, float]]:
    return [
        (
            cx + r * math.cos(a_start + (a_end - a_start) * (i / steps)),
            cy + r * math.sin(a_start + (a_end - a_start) * (i / steps)),
        )
        for i in range(steps + 1)
    ]


def sample_cw(
    cx: float,
    cy: float,
    r: float,
    p_start: tuple[float, float],
    p_end: tuple[float, float],
    steps: int = 20,
) -> list[tuple[float, float]]:
    a1 = math.atan2(p_start[1] - cy, p_start[0] - cx)
    a2 = math.atan2(p_end[1] - cy, p_end[0] - cx)
    while a2 < a1:
        a2 += 2.0 * math.pi
    return sample_arc_points(cx, cy, r, a1, a2, steps)


def sample_ccw(
    cx: float,
    cy: float,
    r: float,
    p_start: tuple[float, float],
    p_end: tuple[float, float],
    steps: int = 20,
) -> list[tuple[float, float]]:
    a1 = math.atan2(p_start[1] - cy, p_start[0] - cx)
    a2 = math.atan2(p_end[1] - cy, p_end[0] - cx)
    while a2 > a1:
        a2 -= 2.0 * math.pi
    return sample_arc_points(cx, cy, r, a1, a2, steps)


def max_radius(shapes: Iterable[Shape]) -> float:
    mr = 0.0
    for s in shapes:
        for x, y in s.points:
            r = math.hypot(x - CX, y - CY)
            if r > mr:
                mr = r
    return mr


def min_shape_distance(s1: Shape, s2: Shape) -> float:
    best = float("inf")
    for x1, y1 in s1.points:
        for x2, y2 in s2.points:
            d = math.hypot(x1 - x2, y1 - y2)
            if d < best:
                best = d
    return best


def min_pairwise_gap(groups: list[list[Shape]]) -> float:
    best = float("inf")
    for i in range(len(groups)):
        for j in range(i + 1, len(groups)):
            for sa in groups[i]:
                for sb in groups[j]:
                    d = min_shape_distance(sa, sb)
                    if d < best:
                        best = d
    return best


def to_android_argb(hex_color: str) -> str:
    c = hex_color.lstrip("#").upper()
    return f"#FF{c}" if len(c) == 6 else f"#{c}"


def render_android_bg_xml(bg: BackgroundSpec) -> str:
    c0 = to_android_argb(bg.color_start)
    c1 = to_android_argb(bg.color_end)
    grad = (
        '            <gradient\n'
        '                android:type="radial"\n'
        '                android:centerX="54.0"\n'
        '                android:centerY="49.68"\n'
        '                android:gradientRadius="66.96"\n'
        f'                android:startColor="{c0}"\n'
        f'                android:endColor="{c1}" />'
    )
    return (
        '<?xml version="1.0" encoding="utf-8"?>\n'
        '<vector xmlns:android="http://schemas.android.com/apk/res/android"\n'
        '    xmlns:aapt="http://schemas.android.com/aapt"\n'
        '    android:width="108dp"\n'
        '    android:height="108dp"\n'
        '    android:viewportWidth="108"\n'
        '    android:viewportHeight="108">\n'
        '    <path android:pathData="M 0 0 L 108 0 L 108 108 L 0 108 Z">\n'
        '        <aapt:attr name="android:fillColor">\n'
        f"{grad}\n"
        '        </aapt:attr>\n'
        '    </path>\n'
        '</vector>\n'
    )


def render_android_paths_xml(paths: list[PathElem]) -> str:
    lines = [
        '<?xml version="1.0" encoding="utf-8"?>',
        '<vector xmlns:android="http://schemas.android.com/apk/res/android"',
        '    android:width="108dp"',
        '    android:height="108dp"',
        '    android:viewportWidth="108"',
        '    android:viewportHeight="108">',
    ]
    for p in paths:
        lines.append("    <path")
        lines.append(f'        android:fillColor="{to_android_argb(p.fill)}"')
        if p.fill_rule == "evenodd":
            lines.append('        android:fillType="evenOdd"')
        lines.append(f'        android:pathData="{p.d}" />')
    lines.append("</vector>")
    return "\n".join(lines) + "\n"


def build_bridge_2_layer(scale: float = 1.0) -> tuple[Shape, Shape, Shape, float, float]:
    x0 = CX + (31.8 - CX) * scale
    x1 = CX + (76.2 - CX) * scale
    y0 = CY + (31.4 - CY) * scale
    y1 = CY + (76.6 - CY) * scale
    r_outer = 9.4 * scale

    r_mid = 11.8 * scale
    stroke_w = 5.6 * scale
    gap = 4.4 * scale
    d_offset = stroke_w / 2.0 + gap  # exact centerline-to-ceramic offset

    alpha = math.radians(17.0)
    dx_c = r_mid * math.cos(alpha)
    dy_c = r_mid * math.sin(alpha)
    c1 = (CX - dx_c, CY + dy_c)  # left crest center
    c2 = (CX + dx_c, CY - dy_c)  # right trough center

    a_inflect = -alpha
    a1_start = math.radians(-163.0)
    a2_end = math.radians(17.0)

    # Exact constant-thickness tangent-arc Mint sinusoidal wave ribbon
    cap_r = stroke_w / 2.0
    r_out = r_mid + cap_r
    r_in = r_mid - cap_r

    p_l_top = (c1[0] + r_out * math.cos(a1_start), c1[1] + r_out * math.sin(a1_start))
    p_mid_top = (
        c1[0] + r_out * math.cos(a_inflect),
        c1[1] + r_out * math.sin(a_inflect),
    )
    p_r_top = (c2[0] + r_in * math.cos(a2_end), c2[1] + r_in * math.sin(a2_end))
    p_r_bot = (c2[0] + r_out * math.cos(a2_end), c2[1] + r_out * math.sin(a2_end))
    p_mid_bot = (
        c1[0] + r_in * math.cos(a_inflect),
        c1[1] + r_in * math.sin(a_inflect),
    )
    p_l_bot = (c1[0] + r_in * math.cos(a1_start), c1[1] + r_in * math.sin(a1_start))

    c_l = (c1[0] + r_mid * math.cos(a1_start), c1[1] + r_mid * math.sin(a1_start))
    c_r = (c2[0] + r_mid * math.cos(a2_end), c2[1] + r_mid * math.sin(a2_end))

    d_wave = (
        f"M {fmt(p_l_top[0])} {fmt(p_l_top[1])} "
        f"A {fmt(r_out)} {fmt(r_out)} 0 0 1 {fmt(p_mid_top[0])} {fmt(p_mid_top[1])} "
        f"A {fmt(r_in)} {fmt(r_in)} 0 0 0 {fmt(p_r_top[0])} {fmt(p_r_top[1])} "
        f"A {fmt(cap_r)} {fmt(cap_r)} 0 0 1 {fmt(p_r_bot[0])} {fmt(p_r_bot[1])} "
        f"A {fmt(r_out)} {fmt(r_out)} 0 0 1 {fmt(p_mid_bot[0])} {fmt(p_mid_bot[1])} "
        f"A {fmt(r_in)} {fmt(r_in)} 0 0 0 {fmt(p_l_bot[0])} {fmt(p_l_bot[1])} "
        f"A {fmt(cap_r)} {fmt(cap_r)} 0 0 1 {fmt(p_l_top[0])} {fmt(p_l_top[1])} Z"
    )
    pts_wave = (
        sample_cw(c1[0], c1[1], r_out, p_l_top, p_mid_top, 28)
        + sample_ccw(c2[0], c2[1], r_in, p_mid_top, p_r_top, 28)
        + sample_cw(c_r[0], c_r[1], cap_r, p_r_top, p_r_bot, 14)
        + sample_cw(c2[0], c2[1], r_out, p_r_bot, p_mid_bot, 28)
        + sample_ccw(c1[0], c1[1], r_in, p_mid_bot, p_l_bot, 28)
        + sample_cw(c_l[0], c_l[1], cap_r, p_l_bot, p_l_top, 14)
    )
    mint_wave = Shape(d=d_wave, points=pts_wave)

    # Exact concentric offset curves for the Upper & Lower Sculpted Ceramic Vessels
    r_crest_off = r_mid + d_offset
    r_trough_off = r_mid - d_offset

    rf_r = 4.6 * scale
    fc_rx = x1 - rf_r
    fc_ry = c_r[1] - math.sqrt((d_offset + rf_r) ** 2 - (fc_rx - c_r[0]) ** 2)
    t_r_wall = (x1, fc_ry)
    ang_cr_to_f = math.atan2(fc_ry - c_r[1], fc_rx - c_r[0])
    t_r_arc = (
        c_r[0] + d_offset * math.cos(ang_cr_to_f),
        c_r[1] + d_offset * math.sin(ang_cr_to_f),
    )

    p_trough_end = (
        c2[0] + r_trough_off * math.cos(a2_end),
        c2[1] + r_trough_off * math.sin(a2_end),
    )

    r_nose = 4.2 * scale
    nc_y = y0 + r_nose
    nc_x = c1[0] - math.sqrt((r_crest_off + r_nose) ** 2 - (nc_y - c1[1]) ** 2)
    p_nose_top = (nc_x, y0)
    ang_c1_nose = math.atan2(nc_y - c1[1], nc_x - c1[0])
    p_nose_arc = (
        c1[0] + r_crest_off * math.cos(ang_c1_nose),
        c1[1] + r_crest_off * math.sin(ang_c1_nose),
    )
    p_inf_up = (
        c1[0] + r_crest_off * math.cos(a_inflect),
        c1[1] + r_crest_off * math.sin(a_inflect),
    )

    assert fc_ry > y0 + r_outer, f"Right wall overlap: {fc_ry} <= {y0 + r_outer}"

    def build_half(rot180: bool) -> Shape:
        def tr(p: tuple[float, float]) -> tuple[float, float]:
            return (2 * CX - p[0], 2 * CY - p[1]) if rot180 else p

        p_nt = tr(p_nose_top)
        p_tr1 = tr((x1 - r_outer, y0))
        p_tr2 = tr((x1, y0 + r_outer))
        p_rw = tr(t_r_wall)
        p_ra = tr(t_r_arc)
        p_te = tr(p_trough_end)
        p_iu = tr(p_inf_up)
        p_na = tr(p_nose_arc)

        d = (
            f"M {fmt(p_nt[0])} {fmt(p_nt[1])} "
            f"L {fmt(p_tr1[0])} {fmt(p_tr1[1])} "
            f"A {fmt(r_outer)} {fmt(r_outer)} 0 0 1 {fmt(p_tr2[0])} {fmt(p_tr2[1])} "
            f"L {fmt(p_rw[0])} {fmt(p_rw[1])} "
            f"A {fmt(rf_r)} {fmt(rf_r)} 0 0 1 {fmt(p_ra[0])} {fmt(p_ra[1])} "
            f"A {fmt(d_offset)} {fmt(d_offset)} 0 0 0 {fmt(p_te[0])} {fmt(p_te[1])} "
            f"A {fmt(r_trough_off)} {fmt(r_trough_off)} 0 0 1 {fmt(p_iu[0])} {fmt(p_iu[1])} "
            f"A {fmt(r_crest_off)} {fmt(r_crest_off)} 0 0 0 {fmt(p_na[0])} {fmt(p_na[1])} "
            f"A {fmt(r_nose)} {fmt(r_nose)} 0 0 1 {fmt(p_nt[0])} {fmt(p_nt[1])} Z"
        )

        raw_pts: list[tuple[float, float]] = []
        raw_pts.extend(sample_line_points(p_nose_top, (x1 - r_outer, y0), 16))
        raw_pts.extend(
            sample_cw(
                x1 - r_outer,
                y0 + r_outer,
                r_outer,
                (x1 - r_outer, y0),
                (x1, y0 + r_outer),
                18,
            )
        )
        raw_pts.extend(sample_line_points((x1, y0 + r_outer), t_r_wall, 10))
        raw_pts.extend(sample_cw(fc_rx, fc_ry, rf_r, t_r_wall, t_r_arc, 14))
        raw_pts.extend(sample_ccw(c_r[0], c_r[1], d_offset, t_r_arc, p_trough_end, 14))
        raw_pts.extend(
            sample_cw(c2[0], c2[1], r_trough_off, p_trough_end, p_inf_up, 22)
        )
        raw_pts.extend(
            sample_ccw(c1[0], c1[1], r_crest_off, p_inf_up, p_nose_arc, 24)
        )
        raw_pts.extend(sample_cw(nc_x, nc_y, r_nose, p_nose_arc, p_nose_top, 18))
        return Shape(d=d, points=[tr(p) for p in raw_pts])

    upper_vessel = build_half(rot180=False)
    lower_vessel = build_half(rot180=True)
    measured_gap = min_pairwise_gap([[upper_vessel], [lower_vessel], [mint_wave]])
    return upper_vessel, lower_vessel, mint_wave, round(stroke_w, 2), round(measured_gap, 2)


def build_bridge_2() -> IconSpec:
    fg_upper, fg_lower, fg_wave, fg_feat, fg_gap = build_bridge_2_layer(scale=1.0)
    mono_upper, mono_lower, mono_wave, mono_feat, mono_gap = build_bridge_2_layer(
        scale=MONO_SCALE
    )

    fg = [
        PathElem(fg_upper.d, PALETTE["white"]),
        PathElem(fg_lower.d, PALETTE["white"]),
        PathElem(fg_wave.d, PALETTE["mint"]),
    ]
    mono = [
        PathElem(mono_upper.d, "#000000"),
        PathElem(mono_lower.d, "#000000"),
        PathElem(mono_wave.d, "#000000"),
    ]
    return IconSpec(
        background=BackgroundSpec(PALETTE["teal_hi"], PALETTE["teal_lo"]),
        foreground=fg,
        monochrome=mono,
        shapes_fg=[fg_upper, fg_lower, fg_wave],
        shapes_mono=[mono_upper, mono_lower, mono_wave],
        min_feature=fg_feat,
        min_fg_gap=fg_gap,
        min_mono_feature=mono_feat,
        min_mono_gap=mono_gap,
    )


def build_expected_files() -> tuple[dict[Path, bytes], dict[str, float]]:
    spec = build_bridge_2()
    mr_fg = max_radius(spec.shapes_fg)
    mr_mono = max_radius(spec.shapes_mono)

    assert mr_fg <= SAFE_R, f"Foreground exceeds safe zone: {mr_fg:.2f} > {SAFE_R}"
    assert mr_mono <= MONO_SAFE_R, (
        f"Monochrome exceeds themed safe zone: {mr_mono:.2f} > {MONO_SAFE_R}"
    )
    assert spec.min_feature >= MIN_FEATURE_LIMIT, (
        f"min_feature {spec.min_feature} < {MIN_FEATURE_LIMIT}"
    )
    assert spec.min_fg_gap >= MIN_FG_GAP_LIMIT, (
        f"min_fg_gap {spec.min_fg_gap} < {MIN_FG_GAP_LIMIT}"
    )
    assert spec.min_mono_feature >= MIN_FEATURE_LIMIT, (
        f"min_mono_feature {spec.min_mono_feature} < {MIN_FEATURE_LIMIT}"
    )
    assert spec.min_mono_gap >= MIN_MONO_GAP_LIMIT, (
        f"min_mono_gap {spec.min_mono_gap} < {MIN_MONO_GAP_LIMIT}"
    )

    bg_xml = render_android_bg_xml(spec.background)
    fg_xml = render_android_paths_xml(spec.foreground)
    mono_xml = render_android_paths_xml(spec.monochrome)

    for xml_text in (bg_xml, fg_xml, mono_xml, ADAPTIVE_ICON_XML):
        ET.fromstring(xml_text)

    files = {
        Path("drawable/ic_launcher_background.xml"): bg_xml.encode("utf-8"),
        Path("drawable/ic_launcher_foreground.xml"): fg_xml.encode("utf-8"),
        Path("drawable/ic_launcher_monochrome.xml"): mono_xml.encode("utf-8"),
        Path("mipmap-anydpi/ic_launcher.xml"): ADAPTIVE_ICON_XML.encode("utf-8"),
    }
    metrics = {
        "max_r_fg": mr_fg,
        "max_r_mono": mr_mono,
        "min_feature": spec.min_feature,
        "min_fg_gap": spec.min_fg_gap,
        "min_mono_feature": spec.min_mono_feature,
        "min_mono_gap": spec.min_mono_gap,
    }
    return files, metrics


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Generate or verify Bridge 2 adaptive + monochrome icon XMLs."
    )
    parser.add_argument(
        "--check",
        action="store_true",
        help="Verify checked-in icon XML files match generated output byte-for-byte.",
    )
    parser.add_argument(
        "--res-dir",
        type=Path,
        default=DEFAULT_RES_DIR,
        help=f"Target Android res directory (default: {DEFAULT_RES_DIR}).",
    )
    args = parser.parse_args(argv)

    expected, metrics = build_expected_files()
    res_dir: Path = args.res_dir

    if args.check:
        mismatches: list[str] = []
        for rel_path, want in expected.items():
            dest = res_dir / rel_path
            if not dest.is_file():
                mismatches.append(f"missing: {dest}")
                continue
            actual = dest.read_bytes()
            if actual != want:
                mismatches.append(f"differs: {dest}")
        if mismatches:
            for msg in mismatches:
                print(f"[FAIL] {msg}", file=sys.stderr)
            print(
                "Run `python3 scripts/generate_icon.py` to regenerate icon resources.",
                file=sys.stderr,
            )
            return 1
        print(
            f"[OK] Icon resources match byte-for-byte "
            f"(fg: max_r={metrics['max_r_fg']:.2f}/{SAFE_R:.1f}, "
            f"min_feat={metrics['min_feature']:.2f}, min_gap={metrics['min_fg_gap']:.2f}; "
            f"mono@{MONO_SCALE:.2f}x: max_r={metrics['max_r_mono']:.2f}/{MONO_SAFE_R:.1f}, "
            f"min_feat={metrics['min_mono_feature']:.2f}, min_gap={metrics['min_mono_gap']:.2f})"
        )
        return 0

    for rel_path, content in expected.items():
        dest = res_dir / rel_path
        dest.parent.mkdir(parents=True, exist_ok=True)
        dest.write_bytes(content)
        print(f"[WROTE] {dest}")

    print(
        f"[OK] Bridge 2 icon generated "
        f"(fg: max_r={metrics['max_r_fg']:.2f}/{SAFE_R:.1f}, "
        f"min_feat={metrics['min_feature']:.2f}, min_gap={metrics['min_fg_gap']:.2f}; "
        f"mono@{MONO_SCALE:.2f}x: max_r={metrics['max_r_mono']:.2f}/{MONO_SAFE_R:.1f}, "
        f"min_feat={metrics['min_mono_feature']:.2f}, min_gap={metrics['min_mono_gap']:.2f})"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
