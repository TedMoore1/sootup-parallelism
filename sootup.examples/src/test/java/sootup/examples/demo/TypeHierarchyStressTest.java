package sootup.examples.demo;

import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import sootup.core.model.SourceType;
import sootup.core.typehierarchy.TypeHierarchy;
import sootup.core.types.ClassType;
import sootup.java.bytecode.frontend.inputlocation.JavaClassPathAnalysisInputLocation;
import sootup.java.core.views.JavaView;

/**
 * Stress test for ViewTypeHierarchy under concurrent queries.
 *
 * ViewTypeHierarchy is shared by every thread of a View, and during parallel body construction
 * TypeAssigner asks it for lowest common ancestors. Its caches (lcaCache, subtypeClassesCache)
 * are plain HashMaps written without a lock, and a query for an unknown type can call addType,
 * which mutates the shared graph.
 *
 * The test computes a reference answer for every query on one thread, then has many threads ask
 * the same questions at once on a fresh View (cold caches), each in its own random order and with
 * random short pauses between queries so threads interleave in many different ways. Any wrong
 * answer, exception or hang is a concurrency defect.
 */
public class TypeHierarchyStressTest {

  private static final String CLASSPATH =
      System.getProperty("bench.cp", "src/test/resources/demo/classes");

  private static final int THREADS = 16;
  private static final int PAIRS = 3000;
  private static final int ROUNDS = 20;
  private static final long SEED = 42;

  private JavaView freshView() {
    return new JavaView(
        new JavaClassPathAnalysisInputLocation(CLASSPATH, SourceType.Application));
  }

  /** The classes to query about, by name, so each round can look them up in its own View. */
  private List<String> typeNames() {
    return freshView().getClasses()
        .map(c -> c.getType().getFullyQualifiedName())
        .sorted()
        .collect(Collectors.toList());
  }

  /** Random but reproducible pairs of type names. */
  private List<String[]> pairs(List<String> names) {
    Random rnd = new Random(SEED);
    List<String[]> out = new ArrayList<>(PAIRS);
    for (int i = 0; i < PAIRS; i++) {
      out.add(new String[] {
          names.get(rnd.nextInt(names.size())), names.get(rnd.nextInt(names.size()))});
    }
    return out;
  }

  /** One query, answered as a string that does not depend on set or stream order. */
  private static String answer(JavaView view, TypeHierarchy h, String a, String b) {
    ClassType ta = view.getIdentifierFactory().getClassType(a);
    ClassType tb = view.getIdentifierFactory().getClassType(b);
    String lca = h.getLowestCommonAncestors(ta, tb).stream()
        .map(Object::toString).sorted().collect(Collectors.joining(","));
    String subs = h.subtypesOf(ta)
        .map(Object::toString).sorted().collect(Collectors.joining(","));
    return "lca=" + lca + " subtypes=" + subs;
  }

  /** Every answer, computed on one thread in a fresh View. */
  private List<String> reference(List<String[]> pairs) {
    JavaView view = freshView();
    TypeHierarchy h = view.getTypeHierarchy();
    List<String> out = new ArrayList<>(pairs.size());
    for (String[] p : pairs) out.add(answer(view, h, p[0], p[1]));
    return out;
  }

  @Test
  public void concurrentQueriesMatchSequentialAnswers() throws Exception {
    List<String> names = typeNames();
    assertFalse(names.isEmpty(), "no classes found - check bench.cp");
    List<String[]> pairs = pairs(names);

    // The reference must itself be stable, or the comparison means nothing.
    List<String> expected = reference(pairs);
    assertEquals(expected, reference(pairs), "single-threaded answers differ between runs");

    System.out.printf("%nInput: %s (%d classes), %d query pairs, %d threads, %d rounds%n",
        CLASSPATH, names.size(), PAIRS, THREADS, ROUNDS);

    int totalWrong = 0, totalErrors = 0, totalHangs = 0;

    for (int round = 0; round < ROUNDS; round++) {
      JavaView view = freshView();                 // cold caches every round
      TypeHierarchy h = view.getTypeHierarchy();
      CyclicBarrier gate = new CyclicBarrier(THREADS);
      AtomicInteger wrong = new AtomicInteger();
      Queue<String> examples = new ConcurrentLinkedQueue<>();
      Queue<Throwable> errors = new ConcurrentLinkedQueue<>();
      ExecutorService pool = Executors.newFixedThreadPool(THREADS);
      final int r = round;

      List<Future<?>> futures = new ArrayList<>();
      for (int t = 0; t < THREADS; t++) {
        final int thread = t;
        futures.add(pool.submit(() -> {
          Random rnd = new Random(SEED + 1000L * r + thread);
          List<Integer> order = IntStream.range(0, pairs.size()).boxed()
              .collect(Collectors.toList());
          Collections.shuffle(order, rnd);         // each thread asks in its own order
          gate.await();                            // all threads start together

          for (int i : order) {
            // random interleaving: sometimes pause up to 50 µs, sometimes yield the core
            int roll = rnd.nextInt(8);
            if (roll == 0) LockSupport.parkNanos(rnd.nextInt(50_000));
            else if (roll == 1) Thread.yield();

            String[] p = pairs.get(i);
            try {
              String got = answer(view, h, p[0], p[1]);
              if (!got.equals(expected.get(i))) {
                wrong.incrementAndGet();
                if (examples.size() < 3) {
                  examples.add(p[0] + " , " + p[1]
                      + "\n      expected: " + expected.get(i)
                      + "\n      got:      " + got);
                }
              }
            } catch (Throwable e) {
              errors.add(e);
            }
          }
          return null;
        }));
      }

      int hangs = 0;
      for (Future<?> f : futures) {
        try {
          f.get(2, TimeUnit.MINUTES);
        } catch (TimeoutException e) {
          hangs++;                                 // a corrupted HashMap can loop forever
        }
      }
      pool.shutdownNow();

      System.out.printf("round %2d: wrong=%d exceptions=%d hangs=%d%n",
          round, wrong.get(), errors.size(), hangs);
      for (String ex : examples) System.out.println("   wrong answer for " + ex);
      errors.stream().limit(3).forEach(e -> System.out.println("   exception: " + e));

      totalWrong += wrong.get();
      totalErrors += errors.size();
      totalHangs += hangs;
    }

    System.out.printf("TOTAL: wrong=%d exceptions=%d hangs=%d%n%n",
        totalWrong, totalErrors, totalHangs);
    assertEquals(0, totalWrong + totalErrors + totalHangs,
        "ViewTypeHierarchy gave wrong answers, threw, or hung under concurrent use");
  }
}
