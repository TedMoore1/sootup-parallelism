#!/bin/bash
# Runs ParallelBenchmark on every jar in a folder, in both modes, optionally several times.
# Works on your Mac and on Lemhi. Run from the SootUp folder:
#   bash run_projects.sh <jar-folder> <output-folder> [thread-list]
# Examples:
#   bash run_projects.sh bench-jars ~/project-results                      (laptop: 1,2,3,4,5,6,8)
#   MVN_FLAGS=-o REPEAT=3 bash run_projects.sh bench-jars /lfs/$USER/out 1,2,4,8,16,32
# Env vars: REPEAT (default 1) = separate JVM runs per configuration; MVN_FLAGS (-o = offline).

set -u
JARS_DIR=${1:-bench-jars}
OUT=${2:-$HOME/project-results}
THREADS=${3:-1,2,3,4,5,6,8}
REPEAT=${REPEAT:-1}
MVN_FLAGS=${MVN_FLAGS:-}
QUIET="-Dorg.slf4j.simpleLogger.defaultLogLevel=error"

mkdir -p "$OUT"
{
  echo "host: $(hostname)"; date; echo "threads: $THREADS  repeats: $REPEAT"
  git log -1 --oneline; java -version 2>&1
  if command -v lscpu >/dev/null; then lscpu; else
    sysctl -n machdep.cpu.brand_string; sysctl hw.perflevel0.physicalcpu hw.perflevel1.physicalcpu; fi
} > "$OUT/machine.txt" 2>&1

for r in $(seq 1 "$REPEAT"); do
  for jar in "$JARS_DIR"/*.jar; do
    jar="$(cd "$(dirname "$jar")" && pwd)/$(basename "$jar")"
    name=$(basename "$jar" .jar)
    for mode in false true; do
      if [ "$mode" = true ]; then m=scanfirst; else m=perclass; fi
      tag="$name-$m-run$r"
      echo "== $tag  ($(date +%H:%M:%S))"
      mvn $MVN_FLAGS test -pl sootup.examples -Dtest=ParallelBenchmark -Dbench.cp="$jar" \
        -Dbench.resolveAll=$mode -Dbench.threads="$THREADS" $QUIET > "$OUT/$tag.txt" 2>&1
      cp sootup.examples/bench-results.csv "$OUT/$tag.csv" 2>/dev/null
      if grep -q "Baseline" "$OUT/$tag.txt"; then
        grep -E "Baseline|sequential vs|^[0-9]+ +[0-9]" "$OUT/$tag.txt"
      else
        echo "   FAILED - see $OUT/$tag.txt"; grep -m3 -E "Exception|ERROR" "$OUT/$tag.txt"
      fi
    done
  done
done
echo "== Done. Results in $OUT"
