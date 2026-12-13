#!/bin/zsh
# Final measurement + regression run for "Realizing Parallelism in SootUp".
# Run from the SootUp repo root:   zsh run_final.sh
# Everything lands in ~/final-results/ (outside the repo, so it never gets committed).
# Before running: WARMUP_RUNS = 10 in ParallelBenchmark.java, laptop plugged in, other apps closed.

set -u
OUT=~/final-results
mkdir -p $OUT
QUIET="-Dorg.slf4j.simpleLogger.defaultLogLevel=error"

echo "== Machine info" | tee $OUT/machine.txt
{ sysctl -n machdep.cpu.brand_string; sysctl hw.perflevel0.physicalcpu hw.perflevel1.physicalcpu
  java -version 2>&1; git log -1 --oneline; date; } >> $OUT/machine.txt

echo "== Installing modules (so tests use current code)"
mvn install -pl sootup.core,sootup.java.core,sootup.interceptors,sootup.java.bytecode.frontend -DskipTests -q || exit 1

CORE=$(ls $(pwd)/sootup.core/target/sootup.core-*.jar | grep -v -e sources -e javadoc -e tests | head -1)
GUAVA=$(ls ~/.m2/repository/com/google/guava/guava/*/guava-*.jar | grep -v -e sources -e javadoc | sort -V | tail -1)
echo "core jar : $CORE"  | tee -a $OUT/machine.txt
echo "guava jar: $GUAVA" | tee -a $OUT/machine.txt

bench () {   # $1 = name, $2 = jar, $3 = resolveAll true/false
  echo "== Benchmark: $1"
  mvn test -pl sootup.examples -Dtest=ParallelBenchmark -Dbench.cp=$2 -Dbench.resolveAll=$3 $QUIET \
      > $OUT/bench-$1.txt 2>&1
  cp sootup.examples/bench-results.csv $OUT/bench-$1.csv 2>/dev/null
  grep -E "Baseline|sequential vs sequential|^[0-9]+ +[0-9]|locks:|gc:|Tests run" $OUT/bench-$1.txt | head -40
}

bench core-perclass   $CORE  false
bench core-resolveall $CORE  true
bench guava-perclass  $GUAVA false
bench guava-resolveall $GUAVA true

echo "== Correctness tests"
mvn test -pl sootup.examples -Dtest='ConcurrencyTests,TypeHierarchyStressTest' -Dbench.cp=$CORE $QUIET \
    > $OUT/correctness.txt 2>&1
grep -E "TOTAL|Tests run|FAIL" $OUT/correctness.txt

echo "== Regression: existing SootUp test suites of every module we changed"
mvn test -pl sootup.core,sootup.java.core,sootup.interceptors,sootup.java.bytecode.frontend \
    > $OUT/regression.txt 2>&1
grep -E "Tests run:.*Fail|BUILD|Reactor Summary" -A0 $OUT/regression.txt | tail -15

echo "== Done. Results in $OUT"
ls -la $OUT
