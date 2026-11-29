#!/usr/bin/env python3
"""Extract MediaPipe landmarks from a local reference video for M5.

The extractor uses the same .task model file as the Android application and
writes only a caller-selected local CSV.  It neither downloads a video nor
contacts a remote service.  The CSV format matches VideoPoseAnalyzer exports:
frame/timestamp followed by image and world fields for all 33 landmarks.
"""
import argparse
import csv
import math
import sys
from pathlib import Path

import cv2
import mediapipe as mp
from mediapipe.tasks import python
from mediapipe.tasks.python import vision


LANDMARKS = 33


def header():
    out = ["frame_index", "timestamp_us"]
    for index in range(LANDMARKS):
        out.extend((f"image_{index}_x", f"image_{index}_y", f"image_{index}_z", f"image_{index}_visibility"))
        out.extend((f"world_{index}_x", f"world_{index}_y", f"world_{index}_z"))
    return out


def row(index, timestamp_us, result):
    image = result.pose_landmarks[0] if result.pose_landmarks else []
    world = result.pose_world_landmarks[0] if result.pose_world_landmarks else []
    out = [index, timestamp_us]
    for landmark_index in range(LANDMARKS):
        image_landmark = image[landmark_index] if landmark_index < len(image) else None
        world_landmark = world[landmark_index] if landmark_index < len(world) else None
        out.extend((
            image_landmark.x if image_landmark else math.nan,
            image_landmark.y if image_landmark else math.nan,
            image_landmark.z if image_landmark else math.nan,
            getattr(image_landmark, "visibility", math.nan) if image_landmark else math.nan,
            world_landmark.x if world_landmark else math.nan,
            world_landmark.y if world_landmark else math.nan,
            world_landmark.z if world_landmark else math.nan,
        ))
    return out


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("video", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--model", required=True, type=Path)
    args = parser.parse_args()

    capture = cv2.VideoCapture(str(args.video))
    if not capture.isOpened():
        raise RuntimeError(f"Cannot open {args.video}")
    fps = capture.get(cv2.CAP_PROP_FPS)
    if fps <= 0:
        raise RuntimeError("Video has no usable frame rate")
    total = int(capture.get(cv2.CAP_PROP_FRAME_COUNT))
    args.output.parent.mkdir(parents=True, exist_ok=True)

    options = vision.PoseLandmarkerOptions(
        base_options=python.BaseOptions(model_asset_path=str(args.model)),
        running_mode=vision.RunningMode.VIDEO,
        num_poses=1,
        min_pose_detection_confidence=0.5,
        min_pose_presence_confidence=0.5,
        min_tracking_confidence=0.5,
    )
    with vision.PoseLandmarker.create_from_options(options) as landmarker, args.output.open(
        "w", newline="", encoding="utf-8"
    ) as destination:
        writer = csv.writer(destination)
        writer.writerow(header())
        frame_index = 0
        last_ms = -1
        while True:
            ok, bgr = capture.read()
            if not ok:
                break
            timestamp_us = int(round(frame_index * 1_000_000 / fps))
            timestamp_ms = max(timestamp_us // 1_000, last_ms + 1)
            last_ms = timestamp_ms
            rgb = cv2.cvtColor(bgr, cv2.COLOR_BGR2RGB)
            result = landmarker.detect_for_video(
                mp.Image(image_format=mp.ImageFormat.SRGB, data=rgb), timestamp_ms
            )
            writer.writerow(row(frame_index, timestamp_us, result))
            frame_index += 1
            if frame_index % 120 == 0 or frame_index == total:
                print(f"{frame_index}/{total}", file=sys.stderr, flush=True)
    capture.release()


if __name__ == "__main__":
    main()
