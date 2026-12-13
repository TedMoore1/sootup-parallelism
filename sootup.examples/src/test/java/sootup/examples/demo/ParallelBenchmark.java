package sootup.examples.demo;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.*;

import org.junit.jupiter.api.Test;

import sootup.core.inputlocation.AnalysisInputLocation;
import sootup.core.model.SootMethod;
import sootup.core.model.SourceType;
import sootup.core.types.ClassType;
import sootup.java.bytecode.frontend.inputlocation.JavaClassPathAnalysisInputLocation;
import sootup.java.core.JavaSootClass;
import sootup.java.core.views.JavaView;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.util.concurrent.atomic.LongAdder;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ThreadInfo;
/**
 * Measures the two phases of whole-program Jimple construction at varying
 * thread counts, and checks that parallel runs produce identical Jimple.
 *
 *   Phase A — class resolution   (JavaView.getClass / buildClassFrom)
 *   Phase B — body construction  (SootMethod.getBody, interceptor pipeline)
 *
 * Reports median wall-clock over REPEATS trials and writes bench-results.csv.
 *
 * Point CLASSPATH at a directory of .class files or a .jar.
 */
public class ParallelBenchmark {
    private static final ThreadMXBean BEAN = ManagementFactory.getThreadMXBean();
    private final LongAdder wallNs = new LongAdder();
    private final LongAdder cpuNs = new LongAdder();
    private final LongAdder tasks = new LongAdder();
    private final Map<Long, long[]> lockTimes = new ConcurrentHashMap<>();

  /** Code under analysis. Override with -Dbench.cp=/path/to/thing.jar */
  private static final String CLASSPATH =
      System.getProperty("bench.cp", "src/test/resources/demo/classes");

    private static final int[] THREAD_COUNTS =
            java.util.Arrays.stream(System.getProperty("bench.threads", "1,2,3,4,5,6,8").split(","))
                    .map(String::trim).mapToInt(Integer::parseInt).toArray();
    private static final int REPEATS = 5;
    private static final int WARMUP_RUNS = 10;
    private static final boolean RESOLVE_ALL =
            Boolean.getBoolean("bench.resolveAll");

  // ---------------------------------------------------------------- helpers

  private JavaView freshView() {
    AnalysisInputLocation in =
        new JavaClassPathAnalysisInputLocation(CLASSPATH, SourceType.Application);
    return new JavaView(in);
  }

  /** Every class the input location offers, discovered once up front. */
  private List<ClassType> discoverTypes() {
    JavaView v = freshView();
    return v.getClasses()
        .map(c -> (ClassType) c.getType())
        .sorted(Comparator.comparing(Object::toString))
        .collect(Collectors.toList());
  }

  /** Resolve every type, optionally across a pool. Returns the resolved classes. */
  private List<JavaSootClass> resolve(JavaView view, List<ClassType> types, int threads)
      throws Exception {
    if (threads == 1) {
      return types.stream()
          .map(t -> view.getClass(t).orElseThrow())
          .collect(Collectors.toList());
    }
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      List<Future<JavaSootClass>> fs = types.stream()
          .map(t -> pool.submit(() -> view.getClass(t).orElseThrow()))
          .collect(Collectors.toList());
      List<JavaSootClass> out = new ArrayList<>(fs.size());
      for (Future<JavaSootClass> f : fs) out.add(f.get());   // ExecutionException surfaces here
      return out;
    } finally {
      pool.shutdown();
      pool.awaitTermination(5, TimeUnit.MINUTES);
    }
  }

  /** Build every body, optionally across a pool. Returns signature -> Jimple text. */
  private Map<String, String> buildBodies(List<JavaSootClass> classes, int threads)
      throws Exception {
    Map<String, String> out = new ConcurrentHashMap<>();

    List<SootMethod> methods = classes.stream()
        .flatMap(c -> c.getMethods().stream())
        .filter(SootMethod::hasBody)
        .collect(Collectors.toList());

      if (threads == 1) {
          methods.forEach(m -> timedBody(m, out));
          return out;
      }

    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
        List<Future<?>> fs = methods.stream()
                .map(m -> pool.submit(() -> timedBody(m, out)))
                .collect(Collectors.toList());
      for (Future<?> f : fs) f.get();
      return out;
    } finally {
      pool.shutdown();
      pool.awaitTermination(5, TimeUnit.MINUTES);
    }
  }

  private static long median(List<Long> xs) {
    List<Long> s = new ArrayList<>(xs);
    Collections.sort(s);
    return s.get(s.size() / 2);
  }

  private static String ms(long nanos) {
    return String.format("%.1f", nanos / 1_000_000.0);
  }

  // ------------------------------------------------------------------- main

  @Test
  public void benchmark() throws Exception {
      if (BEAN.isThreadContentionMonitoringSupported())
          BEAN.setThreadContentionMonitoringEnabled(true);
    List<ClassType> types = discoverTypes();
    System.out.printf("%nInput:   %s%n", CLASSPATH);
    System.out.printf("Classes: %d%n", types.size());
    System.out.printf("Cores:   %d%n%n", Runtime.getRuntime().availableProcessors());

    if (types.isEmpty()) {
      System.out.println("No classes found — check bench.cp.");
      return;
    }

    // ---- warmup: let the JIT compile the conversion paths -----------------
    for (int i = 0; i < WARMUP_RUNS; i++) {
      JavaView v = freshView();
      buildBodies(resolve(v, types, 1), 1);
    }

    // ---- sequential baseline, also the correctness reference --------------
    JavaView base = freshView();
    List<JavaSootClass> baseClasses = resolve(base, types, 1);
    Map<String, String> baseline = buildBodies(baseClasses, 1);
    System.out.printf("Baseline: %d classes, %d method bodies%n%n",
        baseClasses.size(), baseline.size());

      JavaView base2 = freshView();
      Map<String, String> baseline2 = buildBodies(resolve(base2, types, 1), 1);
      boolean seqStable = baseline.equals(baseline2);
      System.out.printf("sequential vs sequential identical: %s%n%n",
              seqStable ? "yes" : "NO");
      if (!seqStable) reportDifference(baseline, baseline2, 1, -1);

    // timed runs -------------------------------------------------------
    StringBuilder csv = new StringBuilder("threads,resolve_ms,bodies_ms,total_ms,cached,bodies,identical\n");

    System.out.printf("%-8s %12s %12s %12s   %8s %10s%n",
        "threads", "resolve(ms)", "bodies(ms)", "total(ms)", "cached", "identical");
    System.out.println("-".repeat(72));

    for (int threads : THREAD_COUNTS) {
        long gc0 = gcMillis();
        wallNs.reset(); cpuNs.reset(); tasks.reset(); lockTimes.clear();
      List<Long> resolveTimes = new ArrayList<>();
      List<Long> bodyTimes = new ArrayList<>();
      long cached = -1;
      boolean allIdentical = true;

      for (int r = 0; r < REPEATS; r++) {
        JavaView view = freshView();        // fresh: nothing is memoized yet

        long t0 = System.nanoTime();
        // changed from resolve to get classes to test lock
          List<JavaSootClass> classes = RESOLVE_ALL
                  ? view.getClasses().collect(Collectors.toList())   // sets isFullyResolved
                  : resolve(view, types, threads);                   // one class at a time
        long t1 = System.nanoTime();
        Map<String, String> bodies = buildBodies(classes, threads);
        long t2 = System.nanoTime();

        resolveTimes.add(t1 - t0);
        bodyTimes.add(t2 - t1);
        cached = view.getClasses().count();

        if (!bodies.equals(baseline)) {
          allIdentical = false;
          reportDifference(baseline, bodies, threads, r);
        }
      }

      long res = median(resolveTimes), bod = median(bodyTimes);
      System.out.printf("%-8d %12s %12s %12s   %8d %10s%n",
          threads, ms(res), ms(bod), ms(res + bod), cached,
          allIdentical ? "yes" : "NO");

        double n = tasks.sum();
        System.out.printf("         per task: wall %.0f µs, cpu %.0f µs, stalled %.0f µs (%.0f%% waiting)%n",
                wallNs.sum() / n / 1e3, cpuNs.sum() / n / 1e3,
                (wallNs.sum() - cpuNs.sum()) / n / 1e3,
                100.0 * (wallNs.sum() - cpuNs.sum()) / wallNs.sum());
        System.out.printf("         gc: %.1f ms per run%n", (gcMillis() - gc0) / (double) REPEATS);
        long blocked = 0, waited = 0;
        for (long[] v : lockTimes.values()) { blocked += v[2] - v[0]; waited += v[3] - v[1]; }
        System.out.printf("         locks: blocked %.1f ms, parked %.1f ms per run%n",
                blocked / (double) REPEATS, waited / (double) REPEATS);

      csv.append(String.format("%d,%s,%s,%s,%d,%d,%s%n",
          threads, ms(res), ms(bod), ms(res + bod), cached, baseline.size(), allIdentical));
    }

    Files.write(Paths.get("bench-results.csv"), csv.toString().getBytes());
    System.out.printf("%nWrote bench-results.csv%n");
    System.out.printf("Expected classes in cache: %d%n", types.size());
  }

  /** Print the first few divergences so a failure is actionable. */
  private void reportDifference(Map<String, String> baseline,
                                Map<String, String> actual,
                                int threads, int run) {
    System.out.printf("%n!! OUTPUT DIFFERS  threads=%d run=%d%n", threads, run);

    Set<String> missing = new TreeSet<>(baseline.keySet());
    missing.removeAll(actual.keySet());
    Set<String> extra = new TreeSet<>(actual.keySet());
    extra.removeAll(baseline.keySet());

    if (!missing.isEmpty())
      System.out.printf("   missing %d methods, e.g. %s%n",
          missing.size(), missing.iterator().next());
    if (!extra.isEmpty())
      System.out.printf("   unexpected %d methods, e.g. %s%n",
          extra.size(), extra.iterator().next());

      int shown = 0;
      for (String sig : baseline.keySet()) {
          if (!actual.containsKey(sig)) continue;
          String a = baseline.get(sig), b = actual.get(sig);
          if (a.equals(b)) continue;

          System.out.printf("   body differs: %s%n", sig);
          String[] al = a.split("\n"), bl = b.split("\n");
          for (int i = 0; i < Math.max(al.length, bl.length); i++) {
              String x = i < al.length ? al[i] : "<missing>";
              String y = i < bl.length ? bl[i] : "<missing>";
              if (!x.equals(y)) {
                  System.out.printf("      seq: %s%n", x);
                  System.out.printf("      par: %s%n", y);
              }
          }
          if (++shown >= 2) break;
      }
    System.out.println();
  }


    private void timedBody(SootMethod m, Map<String, String> out) {
        long w0 = System.nanoTime(), c0 = BEAN.getCurrentThreadCpuTime();
        var body = m.getBody();                       // conversion only
        wallNs.add(System.nanoTime() - w0);
        cpuNs.add(BEAN.getCurrentThreadCpuTime() - c0);
        tasks.increment();
        out.put(m.getSignature().toString(), body.toString());
        ThreadInfo ti = BEAN.getThreadInfo(Thread.currentThread().getId());
        long b = ti.getBlockedTime(), w = ti.getWaitedTime();
        lockTimes.compute(ti.getThreadId(), (id, v) ->
                v == null ? new long[]{b, w, b, w} : new long[]{v[0], v[1], b, w});
    }

    private static long gcMillis() {
        long t = 0;
        for (GarbageCollectorMXBean g : ManagementFactory.getGarbageCollectorMXBeans())
            t += Math.max(0, g.getCollectionTime());
        return t;
    }
}
