#!/usr/bin/env python3
"""Build the M5 reference template JSON from `analyze_reference_video.py` output.

Only the swings the owner approved (listed below by their follow-through peak
time in the source file) go into the template.  Every number in the JSON comes
from the analysis JSON; nothing is typed in by hand.  The script also checks
that view-independent 3D features agree between the two views and records the
result, because a disagreement means the pose model, not the player, differs.
"""
import argparse
import hashlib
import json
from pathlib import Path

import numpy as np


TEMPLATE_ID = "forehand_intuitive_tennis_slow_motion"
SOURCE = {
    "title": "Forehand Slow Motion - Front, Back, And Side View",
    "author": "Intuitive Tennis",
    "local_filename": "Forehand_all_view.mp4",
    "rights": "External video. The owner is responsible for lawful local use; the video is not committed.",
}
# Owner-approved reference swings (28.11.2026), absolute follow-through peak times in seconds.
APPROVED = {
    "S1_front_regular": {
        "id": "front_45",
        "label": "Спереди под 45° (по корту)",
        "peaks_s": [11.083, 13.375, 15.625, 17.875, 20.125, 22.5],
    },
    "S2_side_regular": {
        "id": "side",
        "label": "Сбоку (по корту); в покое игрок стоит к камере грудью",
        "peaks_s": [26.958, 29.291, 31.916, 34.125, 36.75, 39.166, 41.75],
    },
}
PEAK_MATCH_S = 0.05
# name in analysis features -> (template name, unit, sign note, how much to trust it)
METRICS = {
    "shoulder_turn_degrees": ("shoulder_turn", "degrees", "p95-p5 of shoulder-line yaw from 1.2 s before to 0.1 s after the follow-through peak", "view_dependent_depth"),
    "shoulder_hip_separation_degrees": ("shoulder_hip_separation", "degrees", "p95-p5 of (shoulder yaw - hip yaw) in the same window", "view_dependent_depth"),
    "leading_elbow_angle": ("leading_elbow_angle", "degrees", "3D angle shoulder-elbow-wrist, 180 = straight; impact is the mean of impact +/- 2 frames as in the app", "check_cross_view"),
    "leading_elbow_height": ("leading_elbow_height", "torso_lengths", "leading elbow relative to the leading shoulder, positive = above; takeback_max is the highest from the unit turn to impact", "check_cross_view"),
    "leading_knee_angle": ("leading_knee_angle", "degrees", "3D angle hip-knee-ankle of the racket-side leg, 180 = straight", "check_cross_view"),
    "trailing_knee_angle": ("trailing_knee_angle", "degrees", "3D angle hip-knee-ankle of the other leg, 180 = straight", "check_cross_view"),
    "most_bent_knee_angle": ("most_bent_knee_angle", "degrees", "the smaller of the two 3D knee angles; robust to MediaPipe swapping the legs", "check_cross_view"),
    "knee_load_angle": ("knee_load", "degrees", "median over the unit turn to the racket drop of the smaller of the two knee angles", "check_cross_view"),
    "trunk_lean_degrees": ("trunk_lean", "degrees", "3D angle between the hip-to-shoulder line and the body's own vertical (median direction at rest)", "check_cross_view"),
    "finish_wrist_height": ("finish_wrist_height", "torso_lengths", "leading wrist relative to the shoulder midpoint, positive = above; the wrist is often hidden behind the head here", "occlusion_prone"),
    "stance_width": ("stance_width", "shoulder_widths", "3D ankle distance / 3D shoulder width", "check_cross_view"),
    "head_displacement": ("head_displacement", "torso_lengths", "max image shift of the nose within impact +/- 0.1 s; image-based, depends on the view", "view_dependent_image"),
}
# A view-independent 3D feature whose medians differ by more than this between views is not
# trusted for corrections: the difference comes from the pose model, not from the player.
CROSS_VIEW_TOLERANCE = {"degrees": 10.0, "torso_lengths": 0.15, "shoulder_widths": 0.2}


def summary(values):
    values = np.array([v for v in values if v is not None], dtype=float)
    if len(values) == 0:
        return None
    return {
        "median": round(float(np.median(values)), 3),
        "p10": round(float(np.percentile(values, 10)), 3),
        "p90": round(float(np.percentile(values, 90)), 3),
        "n": int(len(values)),
    }


def approved_windows(scene, peaks):
    chosen = []
    for peak in peaks:
        matches = [w for w in scene["windows"]
                   if abs(w["times_s"]["follow_through_peak"] - peak) <= PEAK_MATCH_S]
        if len(matches) != 1:
            raise SystemExit(f"{scene['name']}: approved peak {peak}s matches {len(matches)} windows")
        if matches[0]["classification"] != "candidate":
            raise SystemExit(f"{scene['name']}: approved peak {peak}s is {matches[0]['classification']}")
        chosen.append(matches[0])
    return chosen


def view_metrics(windows):
    metrics = {}
    for key, (name, unit, definition, trust) in METRICS.items():
        values = [w["features"][key] for w in windows]
        if isinstance(values[0], dict):
            phases = {phase: summary([v[phase] for v in values]) for phase in values[0]}
        else:
            phases = {"around_follow_through_peak": summary(values)}
        metrics[name] = {"unit": unit, "definition": definition, "reliability": trust, "phases": phases}
    valid = {part: round(float(np.median([w["features"]["valid_fraction"][part] for w in windows])), 3)
             for part in windows[0]["features"]["valid_fraction"]}
    return metrics, valid


def cross_view_check(views):
    first, second = views
    out = {}
    for name, metric in first["metrics"].items():
        if metric["reliability"] != "check_cross_view":
            continue
        tolerance = CROSS_VIEW_TOLERANCE[metric["unit"]]
        for phase, stats in metric["phases"].items():
            other = second["metrics"][name]["phases"].get(phase)
            if not stats or not other:
                continue
            difference = round(other["median"] - stats["median"], 3)
            out[f"{name}.{phase}"] = {
                "difference": difference, "tolerance": tolerance, "consistent": abs(difference) <= tolerance,
            }
    for name, metric in first["metrics"].items():
        if metric["reliability"] != "check_cross_view":
            continue
        flags = {k.split(".", 1)[1]: v["consistent"] for k, v in out.items() if k.startswith(name + ".")}
        if flags and all(flags.values()):
            verdict = "consistent_across_views"
        elif any(flags.values()):
            verdict = "partly_consistent_across_views"
        else:
            verdict = "view_dependent_3d"
        for view in views:
            view["metrics"][name]["reliability"] = verdict
            for phase, consistent in flags.items():
                view["metrics"][name]["phases"][phase]["consistent_across_views"] = consistent
    return out


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("analysis", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--video", type=Path, help="Local source video, to record its SHA-256.")
    parser.add_argument("--created", default="2026-11-28")
    args = parser.parse_args()

    analysis = json.loads(args.analysis.read_text(encoding="utf-8"))
    scenes = {scene["name"]: scene for scene in analysis["scenes"]}
    views = []
    for scene_name, approved in APPROVED.items():
        scene = scenes[scene_name]
        windows = approved_windows(scene, approved["peaks_s"])
        metrics, valid = view_metrics(windows)
        views.append({
            "id": approved["id"],
            "label": approved["label"],
            "source_scene": scene_name,
            "measured_view": scene["measured_view"],
            "quality": {
                "static_camera": True,
                "pose_frame_fraction": scene["pose_frame_fraction"],
                "full_body_frame_fraction": scene["full_body_frame_fraction"],
                "framing_issues": scene["framing_issues"],
                "valid_fraction_median": valid,
                "approved_by_owner": True,
            },
            "approved_sample_count": len(windows),
            "approved_peak_seconds": approved["peaks_s"],
            "swings": [{"peak_s": w["times_s"]["follow_through_peak"], "phase_times_s": w["times_s"]} for w in windows],
            "reliability": "experimental_external_reference",
            "metrics": metrics,
        })
    consistency = cross_view_check(views)

    source = dict(SOURCE)
    if args.video:
        source["sha256"] = hashlib.sha256(args.video.read_bytes()).hexdigest()
    template = {
        "schema_version": "tennis-shadow-coach.reference-template/v2",
        "template_id": TEMPLATE_ID,
        "status": "approved_reference_data_only",
        "stroke": "forehand",
        "leading_hand": "right",
        "created": args.created,
        "source": source,
        "extraction": {
            "pose_model_asset": "pose_landmarker_lite.task",
            "python_mediapipe_version": "1.2.3",
            "video_fps": analysis["video_fps"],
            "pose_pipeline_comparison_to_android": "not_yet_verified",
            "segmentation": "swing_segmentation_reference.py with fps 24, Savitzky-Golay window 9",
            "generated_by": "data/scripts/analyze_reference_video.py + data/scripts/build_reference_template.py",
        },
        "conventions": analysis["conventions"],
        "phase_definitions": {
            "ready": "End of the previous swing window (hand back at rest), at most 1 s before the unit turn.",
            "unit_turn": "Shoulder line farthest from its follow-through orientation, searched from 1 s before the window to impact.",
            "racket_drop": "Lowest point of the swing coordinate between the unit turn and impact.",
            "impact": "Maximum derivative of the swing coordinate before its peak (app rule); within 1 frame of the visible ball contact on S1 swing 2.",
            "early_follow": "Midpoint between impact and the follow-through peak.",
            "follow_through_peak": "Peak of the swing coordinate.",
            "finish": "Same frame as the follow-through peak: checked frame by frame on S1 and S2; later frames are recovery.",
        },
        "comparison_rules": {
            "view_matching": "Compare only with the view whose measured_view matches the app's ViewEstimate of the user.",
            "measured_view_note": "The app's ViewEstimate uses |yaw| and cannot tell front from back.",
            "thresholds": "Reference ranges are not user-facing pass/fail limits until M5 comparison validation.",
            "reliability": "Use for corrections only metrics marked consistent_across_views; others need validation on the owner's data first.",
            "coach_priority": "Coach guidance overrides this external reference.",
            "one_correction": "Not implemented in this data-only stage.",
        },
        "cross_view_consistency": consistency,
        "deferred_features": {
            "contact_ahead_of_body": "The ball and racket are not tracked; a body-forward axis is not validated across these views.",
            "pelvis_leads_shoulders": "The exact temporal order requires a repeatability study before it becomes a correction rule.",
        },
        "views": views,
    }
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(template, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(args.output)
    for key, check in consistency.items():
        print(f"  {key:40s} diff {check['difference']:+8.3f}  tol {check['tolerance']}  {'ok' if check['consistent'] else 'VIEW-DEPENDENT'}")


if __name__ == "__main__":
    main()
