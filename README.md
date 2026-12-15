# Realizing Parallelism in SootUp

This repository is a fork of [SootUp](https://github.com/soot-oss/SootUp), a Java static analysis
framework, based on upstream commit **`cd16fde`** (October 2026).
SootUp's original README is in [`README-SootUp.md`](README-SootUp.md).

SootUp's README advertises a "Fully-Parallelizable Architecture". At the base commit, however, SootUp ran
nothing in parallel, and `JavaView` serialized all class loading behind one lock. This project removes that
lock, drives Jimple construction from many threads, and fixes what broke:

- a race that built duplicate classes;
- a bug that made SootUp's output differ between two identical single-threaded runs;
- two shared structures, `LRUCache` and `ViewTypeHierarchy`, that corrupted when used by several threads at once.

Every concurrency fix has a test that fails without the fix and passes with it, and the benchmark checks every
method body's output against a single-threaded run.

---

## What I changed

### SootUp code

| File | Change | Why |
|---|---|---|
| `sootup.java.core/.../views/JavaView.java` | Removed `synchronized` from `getClass`, `getClasses`, `buildClassFrom` and `forgetAbsence`. `buildClassFrom` now builds each class through the cache's atomic `computeIfAbsent`. `getClasses` is split into a list-and-parse step and a build step. | The single lock forced class loading to run one class at a time. Simply removing it let two threads build the same class. |
| `sootup.core/.../cache/ClassCache.java` | New default method `computeIfAbsent(type, builder)`. | Gives every cache a "build this class once" operation. |
| `sootup.core/.../cache/FullCache.java` | `HashMap` → `ConcurrentHashMap`; overrides `computeIfAbsent` with the map's atomic version. | Makes the default cache safe and fully parallel. |
| `sootup.java.core/.../views/OnDemandLoadingStrategy.java` | The set of classes known to be missing became a concurrent set. | It was written from several threads once the lock was gone. |
| `sootup.core/.../cache/LRUCache.java` | Every method is `synchronized`; `getClasses()` returns a snapshot; `computeIfAbsent` is overridden to build and store under the lock. | An access-ordered `LinkedHashMap` changes on every read, so a read is also a write. It was only safe because of `JavaView`'s lock, which this project removed. |
| `sootup.core/.../typehierarchy/ViewTypeHierarchy.java` | All 16 public methods are `synchronized`; the 5 methods that returned lazy streams now collect their results while holding the lock. | One hierarchy is shared by all threads. Its answer caches, lazy index and `addType` were all unsynchronized. |
| `sootup.java.core/.../views/JavaModuleView.java` | Overrides `getClass` and `getClasses` as `synchronized` wrappers, and locks `getModuleInfo` and `getNamedModules`. | Java module metadata isn't thread-safe. Module views keep their old lock: correct, but serialized. |
| `sootup.interceptors/.../typeresolving/CastCounter.java` | Visits statements with `graph.getStmts()` (program order) instead of `getNodes()`; `HashMap`/`HashSet` → `LinkedHashMap`/`LinkedHashSet`. | Temporary variable names depended on identity hash codes, so the output changed between runs, even on one thread. |

Full paths start with `src/main/java/sootup/...` inside each module: for example,
`sootup.core/src/main/java/sootup/core/cache/LRUCache.java`.

### Tests and benchmarks

All of these are in `sootup.examples/src/test/java/sootup/examples/demo/`:

| File | What it does |
|---|---|
| `ParallelBenchmark.java` | Loads every class in an input jar and builds every method body, at 1 to N threads. Records load and body time, per-thread blocked and parked time, GC time and CPU time per task. Checks that every body's Jimple is byte-identical to a single-threaded run. |
| `ConcurrencyTests.java` | 32 threads load the same classes at once. Checks there is exactly one object per class type and that the cache misses nothing. |
| `LRUCacheConcurrencyTest.java` | 16 threads run random operations against an `LRUCache` of capacity 50, for 10 rounds, plus a 1-thread control. |
| `TypeHierarchyStressTest.java` | 16 threads × 3,000 hierarchy queries with random pauses, for 20 rounds, checked against single-threaded answers. |
| `TypeHierarchyMutationStressTest.java` | 8 threads add all of Guava's classes with `addType` while 8 threads query, for 10 rounds, plus a 1-thread control. |
| `Demo.java` | Prints the Jimple of a small example class. |

The input classes for these tests are in `sootup.examples/src/test/resources/demo/` (sources) and
`demo/classes/` (compiled).

### Scripts

| File | Purpose |
|---|---|
| `run_final.sh` | Installs the modified modules, runs the benchmark on the core jar and Guava in both modes, runs the correctness tests and the regression suites. Results go to `~/final-results/`. |
| `fetch_jars.sh` | Downloads the ten benchmark input libraries from Maven Central into `bench-jars/`. |
| `run_projects.sh` | Runs the benchmark on every jar in a folder, in both modes, optionally several times. |
| `bench.slurm` | Slurm batch job for running `run_projects.sh` on a cluster node. |

### Tried and reverted

- **Parallel jar scanning** in `PathBasedAnalysisInputLocation.walkDirectory`: tried twice, no measurable gain.
- **Debugging edits** in `LocalSplitter`: removed; they broke an existing test.

---

## Building

Requires **JDK 17 or later** (this project used JDK 21) and Maven.

```bash
mvn install -DskipTests
```

The tests in `sootup.examples` use the *installed* jars of the other modules. **After changing any SootUp
code, run `mvn install` for that module again before testing**, or you will be testing the old code:

```bash
mvn install -pl sootup.core,sootup.java.core,sootup.interceptors -DskipTests -q
```

## Running the tests

Set the input jars once per terminal:

```bash
CORE=$(ls $(pwd)/sootup.core/target/sootup.core-*.jar | grep -v -e sources -e javadoc -e tests | head -1)
GUAVA=$(ls ~/.m2/repository/com/google/guava/guava/*/guava-*.jar | grep -v -e sources -e javadoc | sort -V | tail -1)
```

**Class-cache race:**

```bash
mvn test -pl sootup.examples -Dtest=ConcurrencyTests 2>&1 | grep -E "Tests run: [0-9]+, F.*$|BUILD"
```

**LRUCache:**

```bash
mvn test -pl sootup.examples -Dtest=LRUCacheConcurrencyTest -Dbench.cp=$CORE 2>&1 | grep -E "round|TOTAL|View\+LRU|Tests run: [0-9]+, F.*$|BUILD"
```

**Type hierarchy, queries only:**

```bash
mvn test -pl sootup.examples -Dtest=TypeHierarchyStressTest -Dbench.cp=$CORE 2>&1 | grep -E "Input:|round|TOTAL|Tests run: [0-9]+, F.*$|BUILD"
```

**Type hierarchy, adding types while querying:**

```bash
mvn test -pl sootup.examples -Dtest=TypeHierarchyMutationStressTest -Dbench.cp=$CORE -Dbench.extra=$GUAVA 2>&1 | grep -E "round|TOTAL|Tests run: [0-9]+, F.*$|BUILD"
```

**Passing output** shows `errors=0 hangs=0` (or `wrong=0`) on every round, a `TOTAL` of 0, and `BUILD SUCCESS`.

**SootUp's own test suites,** the regression check:

```bash
mvn test -pl sootup.core,sootup.java.core,sootup.interceptors,sootup.java.bytecode.frontend 2>&1 | grep -E "Tests run: [0-9]+, F.*$|BUILD"
```

### Seeing a fix matter

Each concurrency test fails without its fix. For example, remove the locks from `LRUCache`, reinstall, and run
its test. The 1-thread control still passes, while 16 threads corrupt the cache:

```bash
sed -i '' 's/public synchronized /public /' sootup.core/src/main/java/sootup/core/cache/LRUCache.java
mvn install -pl sootup.core -DskipTests -q
mvn test -pl sootup.examples -Dtest=LRUCacheConcurrencyTest -Dbench.cp=$CORE 2>&1 | grep -E "round  0|TOTAL|BUILD"
git checkout -- sootup.core/src/main/java/sootup/core/cache/LRUCache.java
mvn install -pl sootup.core -DskipTests -q
```

(`sed -i ''` is the macOS form. On Linux, use `sed -i`.)

## Running the benchmark

```bash
mvn test -pl sootup.examples -Dtest=ParallelBenchmark -Dbench.cp=$GUAVA \
  -Dorg.slf4j.simpleLogger.defaultLogLevel=error 2>&1 | grep -E "Baseline|sequential vs|^[0-9]+ +[0-9]|locks:"
```

Options:

| Option | Meaning | Default |
|---|---|---|
| `-Dbench.cp=<jar>` | Input jar to analyze (always set this) | — |
| `-Dbench.threads=1,2,4,8` | Thread counts to measure | `1,2,3,4,5,6,8` |
| `-Dbench.resolveAll=true` | "Scan-first": load all classes before the timed body phase | `false` (load class by class) |

**Output:** each row shows threads, load time (ms), body-construction time (ms), total time (ms), classes loaded,
and whether the output is identical to the single-threaded run. Each time is the median of 5 timed repetitions
after 10 warm-ups. The `locks:` line under each row gives blocked and parked time, summed across threads.

## Reproducing the results

**Laptop, core jar and Guava,** with the correctness and regression tests (about 5 minutes):

```bash
zsh run_final.sh
```

**Ten libraries:**

```bash
bash fetch_jars.sh
bash run_projects.sh bench-jars ~/project-results
```

**Cluster (Slurm).** Compute nodes usually have no internet, so build and download everything on the login node
first:

```bash
mvn install -DskipTests -q
mvn test -pl sootup.examples -Dtest=ConcurrencyTests -q
bash fetch_jars.sh
```

The `ConcurrencyTests` run makes Maven download its test-runner plugins. Then edit the paths at the top of
`bench.slurm` to match where you cloned the repository and where your Java/Maven environment script lives, and
submit:

```bash
sbatch --partition=short --time=12:00:00 bench.slurm
```

The job runs Maven offline (`-o`). It picks thread counts up to the node's core count and repeats every
configuration in 3 separate JVMs.

