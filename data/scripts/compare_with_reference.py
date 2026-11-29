#!/usr/bin/env python3
"""Compare the owner's swings with the M5 reference template (step 8 of the M5 prompt).

For every landmark CSV (app export or live mirror log) the script segments the
swings with the reference rules, finds the same phases and features as
`analyze_reference_video.py` and applies the correction rules below.  It
prints one row per counted swing and, at the end, how often each correction
fired.  The rules and tolerances are the ones the app uses
(`TechniqueConfig` in TechniqueCheck.kt); keep the two in sync.

Only features whose phase is marked consistent_across_views in the template
are used; the reference range is the union of the views' p10..p90.

Usage:
  .venv-diag/bin/python -I data/scripts/compare_with_reference.py \
      app/src/main/assets/templates/forehand_intuitive_tennis_slow_motion.json \
      data/landmarks_*.csv data/live_*.csv
"""
import argparse
import json
import sys
from pathlib import Path

import numpy as np
import pandas as pd

sys.path.insert(0, str(Path(__file__).resolve().parent))
sys.path.insert(0, str(Path(__file__).resolve().parents[2]))
import analyze_reference_video as ref  # noqa: E402
import swing_segmentation_reference as rules  # noqa: E402

# Correction rules: (name, feature, phases that must all be outside, side, tolerance).
# side "above": the user's value is above the reference high + tolerance (e.g. a straighter knee).
RULES = (
    ("NO_SHOULDER_TURN", None, None, None, None),
    ("STRAIGHT_KNEES", "knee_load", ("unit_turn_to_racket_drop",), "above", 10.0),
    ("TRUNK_LEAN", "trunk_lean", ("impact",), "above", 10.0),
    ("ELBOW_LOW", "leading_elbow_height", ("takeback_max",), "below", 0.10),
    ("ELBOW_HIGH", "leading_elbow_height", ("takeback_max",), "above", 0.10),
)
FEATURE_KEYS = {
    "knee_load": "knee_load_angle",
    "trunk_lean": "trunk_lean_degrees",
    "leading_elbow_height": "leading_elbow_height",
    "stance_width": "stance_width",
}


def reference_ranges(template):
    """(metric, phase) -> (low, high) over all views, only for phases consistent across views."""
    out = {}
    for metric in {rule[1] for rule in RULES if rule[1]} | {"stance_width"}:
        phases = template["views"][0]["metrics"][metric]["phases"]
        for phase in phases:
            stats = [view["metrics"][metric]["phases"][phase] for view in template["views"]]
            if all(s.get("consistent_across_views") for s in stats):
                out[(metric, phase)] = (min(s["p10"] for s in stats), max(s["p90"] for s in stats))
    return out


def value(features, metric, phase):
    entry = features[FEATURE_KEYS[metric]]
    return entry.get(phase) if isinstance(entry, dict) else entry


def corrections(features, ranges, min_shoulder_turn):
    """All rules that fire, in priority order; the app says only the first."""
    fired = []
    for name, metric, phases, side, tolerance in RULES:
        if name == "NO_SHOULDER_TURN":
            if features["shoulder_turn_degrees"] < min_shoulder_turn:
                fired.append(name)
            continue
        outside = []
        for phase in phases:
            bounds = ranges.get((metric, phase))
            measured = value(features, metric, phase)
            if bounds is None or measured is None:
                outside.append(False)   # not measured -> no correction
                continue
            low, high = bounds
            outside.append(measured > high + tolerance if side == "above" else measured < low - tolerance)
        if outside and all(outside):
            fired.append(name)
    return fired


def analyse(path, ranges, cfg):
    df = pd.read_csv(path)
    fps = 1e6 / np.median(np.diff(df.timestamp_us.values))
    c = dict(cfg, fps=fps)
    t, z, windows, reason = rules.classify(str(path), c)
    yaw_s, yaw_h = ref.line_yaw(df, 11, 12), ref.line_yaw(df, 23, 24)
    torso = rules.torso_length(df)
    mask = rules.in_position(df, c)
    up = ref.rest_up(df, ref.rest_mask(mask, windows))
    _, unsmoothed = ref.coordinates(df, c, rules)
    rows, previous_end = [], 0
    for number, swing in enumerate(windows, 1):
        if reason[swing] is not None:
            previous_end = swing[2]
            continue
        frames = ref.phases(df, z, swing, previous_end, yaw_s, mask, c, rules, unsmoothed)
        previous_end = swing[2]
        features = ref.swing_features(df, frames, swing, yaw_s, yaw_h, torso, 9 / 16, c, rules, up)
        rows.append((number, t[swing[1]], features, corrections(features, ranges, c["min_shoulder_turn"])))
    return fps, rows


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("template", type=Path)
    parser.add_argument("csv", type=Path, nargs="+")
    parser.add_argument("--counts-json", type=Path,
                        help="Write {csv name: {correction: swings}} (all corrections said) for test metadata.")
    args = parser.parse_args()
    template = json.loads(args.template.read_text(encoding="utf-8"))
    ranges = reference_ranges(template)
    print("Reference ranges (union of views, consistent phases only):")
    for (metric, phase), (low, high) in sorted(ranges.items()):
        print(f"  {metric}.{phase}: {low:.2f} .. {high:.2f}")
    cfg = dict(rules.CFG, leading="right")
    totals, fired_first, fired_any, per_file = 0, {}, {}, {}
    for path in args.csv:
        fps, rows = analyse(path, ranges, cfg)
        per_file[path.name] = {}
        print(f"\n{path.name}  ({fps:.0f} fps, {len(rows)} counted swings)")
        for number, peak_s, f, fired in rows:
            knee = f["knee_load_angle"]["unit_turn_to_racket_drop"]
            print(f"  #{number:2d} {peak_s:6.1f}s turn {f['shoulder_turn_degrees']:5.0f}  "
                  f"knee load {knee or float('nan'):5.0f}  "
                  f"lean {f['trunk_lean_degrees']['impact'] or float('nan'):4.0f}  "
                  f"elbow_max {f['leading_elbow_height']['takeback_max'] or float('nan'):5.2f}  "
                  f"stance {f['stance_width']['impact'] or float('nan'):4.2f}  -> {fired[0] if fired else 'ok'}"
                  + (f"  (also {', '.join(fired[1:])})" if len(fired) > 1 else ""))
            totals += 1
            if fired:
                fired_first[fired[0]] = fired_first.get(fired[0], 0) + 1
            for name in fired:
                fired_any[name] = fired_any.get(name, 0) + 1
                per_file[path.name][name] = per_file[path.name].get(name, 0) + 1
    print(f"\nCounted swings: {totals}")
    for name, *_ in RULES:
        print(f"  {name:17s} said (first) {fired_first.get(name, 0):3d}   fired at all {fired_any.get(name, 0):3d}"
              f"  ({100 * fired_any.get(name, 0) / max(totals, 1):.0f}%)")
    if args.counts_json:
        args.counts_json.write_text(json.dumps({k: dict(sorted(v.items())) for k, v in per_file.items()}, indent=2) + "\n")


if __name__ == "__main__":
    main()
