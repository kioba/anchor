#!/usr/bin/env bash
# Runs two JMH benchmark jars on this machine in alternating rounds (ABBA...), so slow drift in machine
# speed affects both sides alike. Writes <out>/base-<n>.json, <out>/head-<n>.json and <out>/env.txt.
# Usage: run_ab.sh <base-jar or -> <head-jar> <out-dir> [rounds=5] [benchmark-regex=.*]
set -euo pipefail

BASE_JAR="$1"
HEAD_JAR="$2"
OUT="$3"
ROUNDS="${4:-5}"
INCLUDE="${5:-.*}"
JVM_ARGS="-Xms1g -Xmx1g -XX:+AlwaysPreTouch -XX:+UseParallelGC -XX:-DoEscapeAnalysis"

mkdir -p "$OUT"
CPU=$(grep -m1 'model name' /proc/cpuinfo 2>/dev/null | cut -d: -f2- || sysctl -n machdep.cpu.brand_string 2>/dev/null || echo unknown)
{
  java -version 2>&1
  echo "cpu: ${CPU# }"
  echo "cores: $(getconf _NPROCESSORS_ONLN)"
  echo "rounds: $ROUNDS"
  echo "jvm args: $JVM_ARGS"
} > "$OUT/env.txt"

run() {
  local side="$1" jar="$2" round="$3" fail_on_error="$4"
  java -jar "$jar" -f 1 -wi 3 -w 300ms -i 5 -r 300ms -bm avgt -tu ns -prof gc -to 60s \
    -foe "$fail_on_error" -rf json -rff "$OUT/$side-$round.json" -jvmArgsAppend "$JVM_ARGS" "$INCLUDE"
}

for round in $(seq 1 "$ROUNDS"); do
  if [ $((round % 2)) -eq 1 ]; then order="base head"; else order="head base"; fi
  for side in $order; do
    if [ "$side" = "head" ]; then
      run head "$HEAD_JAR" "$round" true
    elif [ "$BASE_JAR" != "-" ]; then
      run base "$BASE_JAR" "$round" false || echo "::warning::base round $round exited non-zero; missing base results count as no baseline"
    fi
  done
done
