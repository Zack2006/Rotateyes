#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-only
# Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)
# Usage: scripts/compare_motion.sh [baseline revision]. Requires JDK 17 and Kotlin CLI 2.0+.
set -euo pipefail
cd "$(dirname "$0")/.."
base=$(git rev-parse --verify "${1:-ea3b621}^{commit}")
work=$(mktemp -d "${TMPDIR:-/tmp}/rotateyes-motion.XXXXXX")
trap 'rm -rf -- "$work"' EXIT
src=app/src/main/java/dev/rotateyes/core
sources=(model/Models.kt math/CoordinateMapper.kt motion/MotionSettlementTracker.kt motion/PitchNudgeDetector.kt)
replay=app/src/test/java/dev/rotateyes/core/motion/replay/MotionReplay.kt
for file in "${sources[@]}"; do
    git show "$base:$src/$file" > "$work/${file##*/}"
done
kotlinc -jvm-target 17 scripts/MotionReplayBenchmark.kt "$replay" "$work"/*.kt -d "$work/old.jar"
kotlinc -jvm-target 17 scripts/MotionReplayBenchmark.kt "$replay" "${sources[@]/#/$src/}" -d "$work/new.jar"

# Alternate process order, independently warming each JVM before measuring. Results are
# descriptive only: host CPU time is not an Android battery or end-to-end latency metric.
export LC_ALL=C
echo "Comparing baseline $base (old) with the current working tree (new)"
for trial in 1 2 3 4 5; do
    order=(old new)
    if (( trial % 2 == 0 )); then order=(new old); fi
    for version in "${order[@]}"; do
        kotlin -J-Xbatch -J-XX:ActiveProcessorCount=2 -J-Xms256m -J-Xmx256m -J-XX:+UseSerialGC \
            -classpath "$work/$version.jar" dev.rotateyes.core.motion.replay.MotionReplayBenchmarkKt "$work/$version.txt" > "$work/result"
        if [[ "$trial/$version" == 1/old ]]; then sed '/^CPU /d' "$work/result"; fi
        ns=$(awk '/^CPU ns\/sample / {print $3}' "$work/result")
        echo "$ns" >> "$work/$version.ns"
        printf 'Trial %d %s %.1f ns/sample\n' "$trial" "$version" "$ns"
    done
    if ! cmp -s "$work/old.txt" "$work/new.txt"; then
        diff -u "$work/old.txt" "$work/new.txt" | sed -n '1,60p'
        exit 1
    fi
done
echo "Identical event and diagnostic traces for $(wc -l < "$work/new.txt") samples."
for version in old new; do
    printf 'Median %s %.1f ns/sample\n' "$version" "$(sort -n "$work/$version.ns" | sed -n '3p')"
done
