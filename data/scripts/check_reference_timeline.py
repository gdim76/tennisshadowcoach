#!/usr/bin/env python3
"""Audit the measured phases of every candidate swing in the M5 analysis JSON.

Checks that the phases are in chronological order and that the finish comes
before the end of the segmentation window (recovery / setup of the next swing).
Exits with an error when an approved scene breaks the order.
"""
import argparse
import json
import sys
from pathlib import Path


ORDER = ("ready", "unit_turn", "racket_drop", "impact", "early_follow", "finish", "window_end")
CHECKED = ("S1_front_regular", "S2_side_regular")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("analysis", type=Path)
    args = parser.parse_args()
    analysis = json.loads(args.analysis.read_text(encoding="utf-8"))
    failures = 0
    for scene in analysis["scenes"]:
        if scene["name"] not in CHECKED:
            continue
        print(scene["name"], scene["measured_view"])
        for window in scene["windows"]:
            if window["classification"] != "candidate":
                continue
            frames, times = window["frames"], window["times_s"]
            broken = [f"{a}>{b}" for a, b in zip(ORDER, ORDER[1:]) if frames[a] > frames[b]]
            if frames["finish"] >= frames["window_end"]:
                broken.append("finish>=window_end")
            failures += bool(broken)
            print(f"  #{window['number']}: " + " ".join(f"{p}={times[p]:.2f}" for p in ORDER)
                  + (f"  BROKEN {broken}" if broken else "  ok"))
    if failures:
        sys.exit(f"{failures} swing(s) with phases out of order")


if __name__ == "__main__":
    main()
