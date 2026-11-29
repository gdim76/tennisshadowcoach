#!/usr/bin/env python3
"""Feasibility check: can the MediaPipe hand model see the wrist lag ("whip")?

The pose model's hand points (index, pinky) are too coarse: on the reference
forehand the forearm-to-hand angle comes out 15-35 degrees where a laid-back
wrist is expected.  This script runs the separate MediaPipe Hand Landmarker
(`data/models/hand_landmarker.task`, downloaded once, not committed) on a video
next to its pose CSV and writes per-frame wrist angles:

- lag_3d: angle between the forearm (pose world elbow -> wrist) and the hand
  (hand world wrist -> middle-finger knuckle), degrees, 0 = straight wrist;
- lag_2d: the same in the image plane (x scaled to pixels), degrees.

The racket hand is the detected hand whose wrist is nearest to the pose's
leading wrist in the image.  Nothing is downloaded or sent anywhere.
"""
import argparse
import csv
import math
from pathlib import Path

import cv2
import mediapipe as mp
import numpy as np
import pandas as pd
from mediapipe.tasks import python
from mediapipe.tasks.python import vision

LEAD = {"right": (14, 16), "left": (13, 15)}  # pose elbow, wrist
HAND_WRIST, HAND_MIDDLE_MCP = 0, 9


def angle(u, v):
    denominator = np.linalg.norm(u) * np.linalg.norm(v)
    if denominator <= 1e-9:
        return math.nan
    return math.degrees(math.acos(max(-1.0, min(1.0, float(np.dot(u, v) / denominator)))))


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("video", type=Path)
    parser.add_argument("pose_csv", type=Path, help="Pose landmarks of the same video (app export format).")
    parser.add_argument("output", type=Path)
    parser.add_argument("--model", type=Path, default=Path("data/models/hand_landmarker.task"))
    parser.add_argument("--start", type=float, default=0.0, help="Seconds.")
    parser.add_argument("--end", type=float, default=float("inf"), help="Seconds.")
    parser.add_argument("--hand", choices=("right", "left"), default="right")
    parser.add_argument("--crop", type=float, default=0.0,
                        help="Run the hand model on a square crop around the pose wrist, this many torso "
                             "lengths wide (0 = whole frame).  A full-body frame makes the hand too small.")
    args = parser.parse_args()

    pose = pd.read_csv(args.pose_csv)
    elbow, wrist = LEAD[args.hand]
    options = vision.HandLandmarkerOptions(
        base_options=python.BaseOptions(model_asset_path=str(args.model)),
        running_mode=vision.RunningMode.IMAGE if args.crop > 0 else vision.RunningMode.VIDEO,
        num_hands=2,
        min_hand_detection_confidence=0.3,
        min_hand_presence_confidence=0.3,
        min_tracking_confidence=0.3,
    )
    capture = cv2.VideoCapture(str(args.video))
    fps = capture.get(cv2.CAP_PROP_FPS)
    rows = []
    with vision.HandLandmarker.create_from_options(options) as landmarker:
        index = 0
        while True:
            ok, bgr = capture.read()
            if not ok:
                break
            t = index / fps
            if t > args.end:
                break
            if t < args.start or index >= len(pose):
                index += 1
                continue
            height, width = bgr.shape[:2]
            aspect = width / height
            p = pose.iloc[index]
            # Crop: hand landmarks come back in crop coordinates and are mapped back to the frame.
            x0, y0, scale_x, scale_y = 0.0, 0.0, 1.0, 1.0
            frame = bgr
            if args.crop > 0:
                torso = math.hypot((p.image_11_x + p.image_12_x - p.image_23_x - p.image_24_x) / 2 * width,
                                   (p.image_11_y + p.image_12_y - p.image_23_y - p.image_24_y) / 2 * height)
                cx, cy = p[f"image_{wrist}_x"] * width, p[f"image_{wrist}_y"] * height
                half = max(16, int(args.crop * torso / 2)) if not math.isnan(torso) else 0
                outside = math.isnan(cx) or math.isnan(cy) or not (-half < cx < width + half and -half < cy < height + half)
                if math.isnan(torso) or outside:
                    rows.append({"frame_index": index, "time_s": round(t, 3), "hands": 0, "lag_3d": math.nan,
                                 "lag_2d": math.nan, "distance": math.nan, "score": math.nan})
                    index += 1
                    continue
                left, top = int(max(0, cx - half)), int(max(0, cy - half))
                right, bottom = int(min(width, cx + half)), int(min(height, cy + half))
                if right - left < 8 or bottom - top < 8:  # the wrist is at the frame edge
                    rows.append({"frame_index": index, "time_s": round(t, 3), "hands": 0, "lag_3d": math.nan,
                                 "lag_2d": math.nan, "distance": math.nan, "score": math.nan})
                    index += 1
                    continue
                frame = cv2.resize(bgr[top:bottom, left:right], (256, 256), interpolation=cv2.INTER_CUBIC)
                x0, y0 = left / width, top / height
                scale_x, scale_y = (right - left) / width, (bottom - top) / height
            rgb = mp.Image(image_format=mp.ImageFormat.SRGB, data=cv2.cvtColor(frame, cv2.COLOR_BGR2RGB))
            result = landmarker.detect(rgb) if args.crop > 0 else landmarker.detect_for_video(rgb, int(round(t * 1000)))

            def frame_xy(point):
                return x0 + point.x * scale_x, y0 + point.y * scale_y
            row = {"frame_index": index, "time_s": round(t, 3), "hands": len(result.hand_landmarks),
                   "lag_3d": math.nan, "lag_2d": math.nan, "distance": math.nan, "score": math.nan}
            pose_wrist = np.array([p[f"image_{wrist}_x"] * aspect, p[f"image_{wrist}_y"]])
            if result.hand_landmarks and not np.isnan(pose_wrist).any():
                distances = [np.linalg.norm(np.array([frame_xy(h[HAND_WRIST])[0] * aspect, frame_xy(h[HAND_WRIST])[1]]) - pose_wrist)
                             for h in result.hand_landmarks]
                k = int(np.argmin(distances))
                image_hand, world_hand = result.hand_landmarks[k], result.hand_world_landmarks[k]
                forearm_3d = np.array([p[f"world_{wrist}_{a}"] - p[f"world_{elbow}_{a}"] for a in "xyz"])
                hand_3d = np.array([getattr(world_hand[HAND_MIDDLE_MCP], a) - getattr(world_hand[HAND_WRIST], a) for a in "xyz"])
                forearm_2d = np.array([(p[f"image_{wrist}_x"] - p[f"image_{elbow}_x"]) * aspect, p[f"image_{wrist}_y"] - p[f"image_{elbow}_y"]])
                (mx, my), (wx, wy) = frame_xy(image_hand[HAND_MIDDLE_MCP]), frame_xy(image_hand[HAND_WRIST])
                hand_2d = np.array([(mx - wx) * aspect, my - wy])
                row.update(lag_3d=round(angle(forearm_3d, hand_3d), 2), lag_2d=round(angle(forearm_2d, hand_2d), 2),
                           distance=round(float(distances[k]), 4),
                           score=round(result.handedness[k][0].score, 3))
            rows.append(row)
            index += 1
    capture.release()
    args.output.parent.mkdir(parents=True, exist_ok=True)
    with args.output.open("w", newline="") as destination:
        writer = csv.DictWriter(destination, fieldnames=list(rows[0]))
        writer.writeheader()
        writer.writerows(rows)
    detected = sum(1 for r in rows if not math.isnan(r["lag_3d"]))
    print(f"{args.output}: {len(rows)} frames, racket hand found on {detected} ({100 * detected / max(len(rows), 1):.0f}%)")


if __name__ == "__main__":
    main()
