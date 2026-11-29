#!/usr/bin/env python3
"""Render owner-review frame sheets from an M5 reference analysis JSON.

The script is intentionally specific to the approved M5 reference clip's
scene names.  It shows the measured phases (see the phase definitions in
analyze_reference_video.py); the finish is the follow-through peak, not the
segment window end, which may already be setup for the next swing.  It writes derived local JPGs only.
"""
import argparse
import json
from pathlib import Path

import cv2
import numpy as np


CELL_W, CELL_H = 200, 112
# Measured phases from analyze_reference_video.py, in chronological order.
PHASES = ("ready", "unit_turn", "racket_drop", "impact", "early_follow", "finish")
SHEETS = ("S1_front_regular", "S2_side_regular", "S3_back_regular")


def read_frame(capture, time_s):
    capture.set(cv2.CAP_PROP_POS_MSEC, time_s * 1_000)
    ok, frame = capture.read()
    if not ok:
        raise RuntimeError(f"Cannot decode frame at {time_s:.3f}s")
    return cv2.resize(frame, (CELL_W, CELL_H))


def label(frame, text):
    cv2.rectangle(frame, (0, 0), (CELL_W, 26), (0, 0, 0), thickness=-1)
    cv2.putText(frame, text, (6, 19), cv2.FONT_HERSHEY_SIMPLEX, 0.45, (255, 255, 255), 1, cv2.LINE_AA)
    return frame


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--video", required=True, type=Path)
    parser.add_argument("--analysis", required=True, type=Path)
    parser.add_argument("--output-dir", required=True, type=Path)
    args = parser.parse_args()

    data = json.loads(args.analysis.read_text(encoding="utf-8"))
    args.output_dir.mkdir(parents=True, exist_ok=True)
    capture = cv2.VideoCapture(str(args.video))
    if not capture.isOpened():
        raise RuntimeError(f"Cannot open {args.video}")
    try:
        for scene in data["scenes"]:
            if scene["name"] not in SHEETS:
                continue
            candidates = [window for window in scene["windows"] if window["classification"] == "candidate"]
            rows = []
            for window in candidates:
                times = window["times_s"]
                frames = [
                    label(read_frame(capture, times[phase]), f"#{window['number']} {phase} {times[phase]:.2f}s")
                    for phase in PHASES
                ]
                rows.append(np.hstack(frames))
            if rows:
                output = args.output_dir / f"{scene['name']}_candidates.jpg"
                cv2.imwrite(str(output), np.vstack(rows), [cv2.IMWRITE_JPEG_QUALITY, 90])
                print(output)
    finally:
        capture.release()


if __name__ == "__main__":
    main()
