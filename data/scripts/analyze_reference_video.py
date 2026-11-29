#!/usr/bin/env python3
"""Segment the approved M5 clip and derive its per-phase features for audit.

This is not a general video analyzer: the static-plan bounds correspond to
Forehand_all_view.mp4.  It uses the repository's Python reference segmentation
rules, measures the camera view the same way as the app (`estimateView` in
MotionMetrics.kt) and writes an ignored analysis JSON that
`build_reference_template.py` and `render_reference_sheets.py` read.

Sign and unit conventions (also written into the JSON):
- heights are in torso lengths and POSITIVE = ABOVE the reference point
  (MediaPipe world y points down, so the sign is flipped here);
- angles are 3D world angles in degrees (180 = straight limb);
- every phase frame is an index inside the scene, times are absolute seconds
  in the source file.
"""
import argparse
import json
import sys
from pathlib import Path

import numpy as np
import pandas as pd


FPS = 24.0
SCENES = (
    ("S1_front_regular", 0.0, 24.833333),
    ("S2_side_regular", 24.833333, 44.791667),
    ("S3_back_regular", 44.791667, 92.125),
    ("S4_front_slow", 92.125, 123.583333),
    ("S5_side_slow", 123.583333, 140.291667),
    ("S6_back_slow", 140.291667, 161.559683),
)
# Same constants as MotionMetricsEngine.estimateView.
VIEW_FACING_MAX_DEG = 20.0
VIEW_HALF_TURNED_MAX_DEG = 55.0
CAMERA_SIDE_MIN_DEPTH_M = 0.03
# Same constants as FramingCheck.
FRAMING_MARGIN = 0.02
FRAMING_MIN_VISIBILITY = 0.3
FRAMING_MIN_BODY_HEIGHT = 0.35
# Phase search windows.
TURN_SEARCH_BEFORE_START_S = 1.0   # the unit turn may start before the segmentation window
READY_MAX_BEFORE_TURN_S = 1.0
HEAD_WINDOW_S = 0.1                # head stability: impact +/- this
ELBOW_MIN_VISIBILITY = 0.3         # TechniqueConfig.elbowVisibilityThreshold
LEADING = dict(shoulder=12, elbow=14, wrist=16, hip=24, knee=26, ankle=28)
TRAILING = dict(shoulder=11, elbow=13, wrist=15, hip=23, knee=25, ankle=27)


def world(df, index):
    return np.c_[df[f"world_{index}_x"], df[f"world_{index}_y"], df[f"world_{index}_z"]]


def visible(df, indices, threshold):
    ok = np.ones(len(df), dtype=bool)
    for index in indices:
        ok &= df[f"image_{index}_visibility"].fillna(0).values >= threshold
    return ok


def angle(first, vertex, third):
    left, right = first - vertex, third - vertex
    denominator = np.linalg.norm(left, axis=1) * np.linalg.norm(right, axis=1)
    return np.degrees(np.arccos(np.clip(np.sum(left * right, axis=1) / denominator, -1, 1)))


def line_yaw(df, left, right):
    """Unwrapped yaw of a left-right landmark line in world x-z, degrees."""
    dx = (df[f"world_{left}_x"] - df[f"world_{right}_x"]).values
    dz = (df[f"world_{left}_z"] - df[f"world_{right}_z"]).values
    values = np.arctan2(dz, dx)
    usable = ~np.isnan(values)
    if not usable.any():
        return np.full(len(values), np.nan)
    index = np.arange(len(values))
    return np.degrees(np.interp(index, index[usable], np.unwrap(values[usable])))


def robust_range(values):
    values = np.asarray(values, dtype=float)
    values = values[~np.isnan(values)]
    if len(values) < 3:
        return None
    return float(np.percentile(values, 95) - np.percentile(values, 5))


def image_torso(df, aspect):
    """Image torso length with x scaled to the pixel aspect (as in the app)."""
    dx = (df.image_11_x + df.image_12_x - df.image_23_x - df.image_24_x).values / 2 * aspect
    dy = (df.image_11_y + df.image_12_y - df.image_23_y - df.image_24_y).values / 2
    return np.hypot(dx, dy)


def framing(df):
    """Python mirror of FramingCheck.evaluate: per-frame issue name, "ok" for the whole body."""
    def present(index):
        vis = df[f"image_{index}_visibility"].fillna(-1).values
        return vis >= FRAMING_MIN_VISIBILITY, df[f"image_{index}_x"].values, df[f"image_{index}_y"].values
    out = np.full(len(df), "ok", dtype=object)
    (ls, _, _), (rs, _, _) = present(11), present(12)
    (lh, _, lhy), (rh, _, rhy) = present(23), present(24)
    nose, _, nose_y = present(0)
    (la, lax, lay), (ra, rax, ray) = present(27), present(28)
    edge = 1 - FRAMING_MARGIN
    legs_cut = ~(lh | rh) | (lh & (lhy > edge)) | (rh & (rhy > edge))
    head_cut = ~nose | (nose_y < FRAMING_MARGIN)
    feet_cut = np.zeros(len(df), dtype=bool)
    for ok, x, y in ((la, lax, lay), (ra, rax, ray)):
        feet_cut |= ~ok | (y > edge) | (x < FRAMING_MARGIN) | (x > edge)
    too_far = (np.fmax(lay, ray) - nose_y) < FRAMING_MIN_BODY_HEIGHT
    # Same order as the Kotlin checks: the first failing reason wins.
    for name, failed in reversed((("no_person", ~(ls | rs) & ~nose), ("legs_cut", legs_cut),
                                  ("head_cut", head_cut), ("feet_cut", feet_cut), ("too_far", too_far))):
        out[failed] = name
    return out


def estimate_view(df, rest, aspect):
    """Python mirror of MotionMetricsEngine.estimateView for a right-handed player."""
    if not rest.any():
        return {"view": "unknown", "rest_frames": 0}
    d = df[rest]

    def yaw(left, right):
        dx = (d[f"world_{left}_x"] - d[f"world_{right}_x"]).abs()
        dz = (d[f"world_{left}_z"] - d[f"world_{right}_z"]).abs()
        return np.degrees(np.arctan2(dz, dx)).median()

    hip_yaw, shoulder_yaw = yaw(23, 24), yaw(11, 12)
    torso = image_torso(d, aspect)
    width = np.hypot((d.image_11_x - d.image_12_x).values * aspect, (d.image_11_y - d.image_12_y).values)
    leading_closer = float(np.nanmedian(d[f"world_{TRAILING['shoulder']}_z"] - d[f"world_{LEADING['shoulder']}_z"]))
    if np.isnan(leading_closer) or abs(leading_closer) < CAMERA_SIDE_MIN_DEPTH_M:
        side = "unknown"
    else:
        side = "leading" if leading_closer > 0 else "trailing"
    if np.isnan(hip_yaw):
        view = "unknown"
    elif hip_yaw < VIEW_FACING_MAX_DEG:
        view = "facing"
    elif hip_yaw < VIEW_HALF_TURNED_MAX_DEG:
        view = "half_turned"
    else:
        view = "profile"
    return {
        "view": view,
        "hip_yaw_degrees": round(float(hip_yaw), 1),
        "shoulder_yaw_degrees": round(float(shoulder_yaw), 1),
        "image_shoulder_width_to_torso": round(float(np.nanmedian(width / torso)), 3),
        "camera_side": side,
        "rest_frames": int(rest.sum()),
    }


def raw_coordinate(track, smoothed):
    """The swing coordinate before smoothing (same axis and sign), as the app differentiates it."""
    ok = ~np.isnan(track[:, 0])
    centred = track[ok] - track[ok].mean(axis=0)
    _, _, vt = np.linalg.svd(centred, full_matrices=False)
    raw = np.full(len(track), np.nan)
    raw[ok] = centred @ vt[0]
    index = np.arange(len(raw))
    good = ~np.isnan(raw)
    filled = np.interp(index, index[good], raw[good])
    both = good & ~np.isnan(smoothed)
    if np.dot(filled[both], smoothed[both]) < 0:
        filled = -filled
    filled[~good] = np.nan
    return filled


def coordinates(df, cfg, rules):
    """Smoothed swing coordinate (segmentation) and the raw one (impact), as in the app."""
    mask = rules.in_position(df, cfg)
    pose = world(df, LEADING["wrist"])
    track = rules.clean_track(pose, np.where(mask, df["image_16_visibility"].fillna(0), 0.0), rules.torso_length(df), cfg)
    smoothed = rules.swing_coordinate(track, cfg, rules.trailing_side(df, mask, cfg))
    return smoothed, raw_coordinate(track, smoothed)


def phases(df, coordinate, swing, previous_end, shoulders_yaw, in_position, cfg, rules, impact_coordinate=None):
    """Measured phase frames of one swing, in chronological order.

    The impact is the steepest rise of the unsmoothed coordinate when it is given, as in the app
    (MotionMetricsEngine differentiates the raw projection): the elbow height changes fast around
    impact, and the smoothed coordinate put the impact a frame later.
    """
    start, peak, window_end = swing
    impact = rules.impact_moment(coordinate if impact_coordinate is None else impact_coordinate, swing, c=cfg)
    # Unit turn: shoulders farthest from where they end at the follow-through peak.
    turn_from = max(0, previous_end, start - int(TURN_SEARCH_BEFORE_START_S * cfg["fps"]))
    away = np.abs(shoulders_yaw[turn_from:impact + 1] - shoulders_yaw[peak])
    unit_turn = turn_from + int(np.nanargmax(away))
    # Racket drop: lowest point of the swing coordinate between the unit turn and impact.
    drop = unit_turn + int(np.nanargmin(coordinate[unit_turn:impact + 1]))
    # Ready: rest between the previous swing's recovery and the unit turn, with the player in position
    # (the first swing of a scene may follow an intro shot).
    ready = max(0, previous_end, unit_turn - int(READY_MAX_BEFORE_TURN_S * cfg["fps"]))
    while ready < unit_turn and not in_position[ready]:
        ready += 1
    early_follow = (impact + peak) // 2
    return {
        "ready": ready,
        "unit_turn": unit_turn,
        "racket_drop": drop,
        "impact": impact,
        "early_follow": early_follow,
        "follow_through_peak": peak,
        # The finish is the peak of the swing coordinate: checked frame by frame on S1 and S2.
        # The wrist height after it is recovery and the next setup, not a higher finish.
        "finish": peak,
        "window_end": window_end,
    }


def rest_up(df, rest):
    """The body's own vertical: median direction of the hips-to-shoulders line at rest.

    MediaPipe world axes follow the camera, so a phone tilted on its tripod tilts the world
    vertical too (live test 28.11.2026: 15° forward lean for the whole session).  Measuring the
    lean from the user's own standing posture removes the camera tilt; a lean during the swing
    stays visible.  None when there are no rest frames (then world vertical is used).
    """
    trunk = (world(df, 11) + world(df, 12)) / 2 - (world(df, 23) + world(df, 24)) / 2
    # Same frames as the app (TechniqueCheck.frame): shoulders and hips visible.
    trunk = trunk[np.asarray(rest, dtype=bool) & visible(df, (11, 12, 23, 24), 0.5)]
    trunk = trunk[~np.isnan(trunk).any(axis=1)]
    if len(trunk) == 0:
        return None
    unit = trunk / np.linalg.norm(trunk, axis=1, keepdims=True)
    up = np.median(unit, axis=0)
    return up / np.linalg.norm(up)


def rest_mask(mask, windows):
    """In position and outside every swing window."""
    rest = np.asarray(mask, dtype=bool).copy()
    for start, _, window_end in windows:
        rest[start:window_end + 1] = False
    return rest


def swing_features(df, frames, swing, shoulders_yaw, hips_yaw, torso, aspect, cfg, rules, up=None):
    vis = cfg["vis_thr"]
    lead, trail = LEADING, TRAILING
    mid_shoulders = (world(df, 11) + world(df, 12)) / 2
    mid_hips = (world(df, 23) + world(df, 24)) / 2
    elbow = angle(world(df, lead["shoulder"]), world(df, lead["elbow"]), world(df, lead["wrist"]))
    knees = {
        "leading_knee": angle(world(df, lead["hip"]), world(df, lead["knee"]), world(df, lead["ankle"])),
        "trailing_knee": angle(world(df, trail["hip"]), world(df, trail["knee"]), world(df, trail["ankle"])),
    }
    trunk = mid_shoulders - mid_hips
    vertical = np.array([0.0, -1.0, 0.0]) if up is None else up
    trunk_lean = np.degrees(np.arccos(np.clip(np.abs(trunk @ vertical) / np.linalg.norm(trunk, axis=1), 0, 1)))
    # Heights along the body's own vertical (points up, i.e. negative world y), positive = above.
    elbow_height = ((world(df, lead["elbow"]) - world(df, lead["shoulder"])) @ vertical) / torso
    wrist_height = ((world(df, lead["wrist"]) - mid_shoulders) @ vertical) / torso
    stance = (np.linalg.norm(world(df, 27) - world(df, 28), axis=1)
              / np.linalg.norm(world(df, 11) - world(df, 12), axis=1))
    image_torso_length = np.nanmedian(image_torso(df, aspect))
    nose = np.c_[df.image_0_x.values * aspect, df.image_0_y.values]

    # The elbow's visibility often hovers around 0.5 in a half-turned view (live test 29.11.2026:
    # 0.33-0.6 on a clearly visible lowered elbow); 0.3 as in FramingCheck.  An elbow hidden
    # behind the trunk stays mostly below it and is not measured.
    arm_ok = visible(df, (lead["shoulder"], lead["elbow"], lead["wrist"]), ELBOW_MIN_VISIBILITY)
    leg_ok = {
        "leading_knee": visible(df, (lead["hip"], lead["knee"], lead["ankle"]), vis),
        "trailing_knee": visible(df, (trail["hip"], trail["knee"], trail["ankle"]), vis),
    }
    feet_ok = visible(df, (27, 28, 11, 12), vis)
    body_ok = visible(df, (11, 12, 23, 24), vis)

    def at(series, ok, index, radius=0):
        """Mean over index +/- radius of the valid frames; None when fewer than half are valid."""
        span = range(max(0, index - radius), min(len(series), index + radius + 1))
        values = [series[i] for i in span if ok[i] and not np.isnan(series[i])]
        return round(float(np.mean(values)), 4) if len(values) * 2 > len(span) else None

    def span_max(series, ok, first, last):
        """Maximum over first..last of the valid frames; None unless more than half are valid."""
        values = [series[i] for i in range(first, last + 1) if ok[i] and not np.isnan(series[i])]
        return round(float(max(values)), 4) if len(values) * 2 > last - first + 1 else None

    start, peak, window_end = swing
    around_peak = slice(max(0, peak - int(cfg["shoulder_pre_s"] * cfg["fps"])),
                        min(len(shoulders_yaw), peak + int(cfg["shoulder_post_s"] * cfg["fps"]) + 1))
    head_radius = int(round(HEAD_WINDOW_S * cfg["fps"]))
    head_span = slice(max(0, frames["impact"] - head_radius), frames["impact"] + head_radius + 1)
    head_path = nose[head_span]
    head_ok = visible(df, (0,), vis)[head_span]
    head = None
    if head_ok.all():
        head = round(float(np.max(np.linalg.norm(head_path - head_path[0], axis=1)) / image_torso_length), 4)
    window = slice(start, window_end + 1)
    out = {
        "shoulder_turn_degrees": round(rules.shoulder_turn(shoulders_yaw, swing, cfg), 3),
        "shoulder_hip_separation_degrees": robust_range(shoulders_yaw[around_peak] - hips_yaw[around_peak]),
        "leading_elbow_angle": {
            phase: at(elbow, arm_ok, frames[phase], radius=2 if phase == "impact" else 0)
            for phase in ("unit_turn", "racket_drop", "impact")
        },
        "leading_elbow_height": {
            **{phase: at(elbow_height, arm_ok, frames[phase]) for phase in ("unit_turn", "racket_drop", "impact")},
            # Highest elbow from the unit turn to impact: a learner lifts the elbow later in the
            # takeback than at the shoulder-turn extreme (live test 28.11.2026).
            "takeback_max": span_max(elbow_height, arm_ok, frames["unit_turn"], frames["impact"]),
        },
        "trunk_lean_degrees": {"impact": at(trunk_lean, body_ok, frames["impact"])},
        "finish_wrist_height": {"finish": at(wrist_height, arm_ok, frames["finish"])},
        "stance_width": {phase: at(stance, feet_ok, frames[phase]) for phase in ("ready", "racket_drop", "impact")},
        "head_displacement": {"impact": head},
        "valid_fraction": {
            "leading_arm": round(float(arm_ok[window].mean()), 3),
            "leading_knee": round(float(leg_ok["leading_knee"][window].mean()), 3),
            "trailing_knee": round(float(leg_ok["trailing_knee"][window].mean()), 3),
            "feet": round(float(feet_ok[window].mean()), 3),
            "head": round(float(visible(df, (0,), vis)[window].mean()), 3),
        },
    }
    for name, series in knees.items():
        out[name + "_angle"] = {
            phase: at(series, leg_ok[name], frames[phase]) for phase in ("unit_turn", "racket_drop", "impact")
        }
    # MediaPipe may swap the legs between views; the more bent knee does not depend on which is which.
    out["most_bent_knee_angle"] = {
        phase: min(v for v in (out["leading_knee_angle"][phase], out["trailing_knee_angle"][phase]) if v is not None)
        if any(out[k][phase] is not None for k in ("leading_knee_angle", "trailing_knee_angle")) else None
        for phase in ("unit_turn", "racket_drop", "impact")
    }
    # Knee load: median of the more bent knee from the unit turn to the racket drop.  Robust to the
    # exact phase frame, which moves by a few frames between the offline and the live analysis
    # (a minimum over the span picks single-frame dips and differs between the views by 10°).
    load_span = range(frames["unit_turn"], frames["racket_drop"] + 1)
    bent = [min(v for v in (knees["leading_knee"][i] if leg_ok["leading_knee"][i] else np.nan,
                            knees["trailing_knee"][i] if leg_ok["trailing_knee"][i] else np.nan) if not np.isnan(v))
            if leg_ok["leading_knee"][i] or leg_ok["trailing_knee"][i] else None for i in load_span]
    valid = [v for v in bent if v is not None]
    out["knee_load_angle"] = {"unit_turn_to_racket_drop": round(float(np.median(valid)), 4) if len(valid) * 2 > len(bent) else None}
    if out["shoulder_hip_separation_degrees"] is not None:
        out["shoulder_hip_separation_degrees"] = round(out["shoulder_hip_separation_degrees"], 3)
    return out


def analyse_scene(name, begin, end, all_frames, aspect, rules):
    df = all_frames[(all_frames.timestamp_us >= int(begin * 1e6)) & (all_frames.timestamp_us < int(end * 1e6))].copy()
    df.reset_index(drop=True, inplace=True)
    cfg = dict(rules.CFG)
    cfg.update(fps=FPS, leading="right")
    pose_visible = df["image_0_visibility"].fillna(0) >= cfg["vis_thr"]
    visible_fraction = float(pose_visible.mean()) if len(df) else 0.0
    result = {
        "name": name, "start_s": begin, "end_s": end,
        "frames": int(len(df)), "pose_frame_fraction": round(visible_fraction, 4),
    }
    if len(df) < int(FPS) or visible_fraction < 0.3:
        result["windows"] = []
        return result
    mask = rules.in_position(df, cfg)
    pose = world(df, LEADING["wrist"])
    torso = rules.torso_length(df)
    if not np.isfinite(torso) or torso <= 0:
        result.update(windows=[], error="No usable torso length")
        return result
    track = rules.clean_track(pose, np.where(mask, df["image_16_visibility"].fillna(0), 0.0), torso, cfg)
    coordinate = rules.swing_coordinate(track, cfg, rules.trailing_side(df, mask, cfg))
    unsmoothed = raw_coordinate(track, coordinate)
    windows = rules.detect_swings(coordinate, cfg)
    reason = {swing: None if rules.is_complete(swing, coordinate, cfg) else "truncated" for swing in windows}
    full = [swing for swing in windows if reason[swing] is None]
    if full:
        speeds = np.array([rules.rise_speed(coordinate, swing, c=cfg) for swing in full])
        for swing, speed in zip(full, speeds):
            if speed < cfg["min_speed_frac"] * np.median(speeds):
                reason[swing] = "slow"
    shoulders_yaw, hips_yaw = line_yaw(df, 11, 12), line_yaw(df, 23, 24)
    rest = rest_mask(mask, windows)
    result["measured_view"] = estimate_view(df, rest, aspect)
    up = rest_up(df, rest)
    if up is not None:
        result["rest_trunk_tilt_degrees"] = round(float(np.degrees(np.arccos(abs(up[1])))), 2)

    seconds = lambda index: round(begin + float(df.timestamp_us.iloc[index] - df.timestamp_us.iloc[0]) / 1e6, 3)
    issues = framing(df)
    rendered, previous_end = [], 0
    for number, swing in enumerate(windows, 1):
        frames = phases(df, coordinate, swing, previous_end, shoulders_yaw, mask, cfg, rules, unsmoothed)
        previous_end = swing[2]
        rendered.append({
            "number": number,
            "classification": reason[swing] or "candidate",
            "frames": frames,
            "times_s": {phase: seconds(index) for phase, index in frames.items()},
            "features": swing_features(df, frames, swing, shoulders_yaw, hips_yaw, torso, aspect, cfg, rules, up),
        })
    result.update(
        in_position_fraction=round(float(mask.mean()), 4),
        full_body_frame_fraction=round(float((issues == "ok").mean()), 4),
        framing_issues={str(k): round(float(v), 4) for k, v in pd.Series(issues).value_counts(normalize=True).items()},
        torso_length_median_m=round(float(torso), 4),
        windows=rendered,
    )
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("csv", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--aspect", type=float, default=1280 / 720,
                        help="Video width / height; image x is scaled by it like in the app.")
    parser.add_argument(
        "--repo-root", type=Path, default=Path(__file__).resolve().parents[2],
        help="Repository root containing swing_segmentation_reference.py.",
    )
    args = parser.parse_args()
    sys.path.insert(0, str(args.repo_root))
    import swing_segmentation_reference as rules  # noqa: PLC0415

    all_frames = pd.read_csv(args.csv)
    report = {
        "video_fps": FPS,
        "extracted_frames": int(len(all_frames)),
        "conventions": {
            "heights": "torso lengths, positive = above the reference point",
            "leading_elbow_height": "leading elbow relative to the leading shoulder",
            "finish_wrist_height": "leading wrist relative to the shoulder midpoint",
            "stance_width": "3D ankle distance / 3D shoulder width",
            "head_displacement": f"max image nose shift within impact +/- {HEAD_WINDOW_S} s, image torso lengths",
            "angles": "3D world angles, degrees, 180 = straight",
            "trunk_lean": "angle to the body's own vertical: median hips-to-shoulders direction at rest (removes camera tilt)",
        },
        "scenes": [analyse_scene(*scene, all_frames, args.aspect, rules) for scene in SCENES],
    }
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(args.output)


if __name__ == "__main__":
    main()
