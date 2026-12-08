package sootup.examples.demo;

import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import sootup.core.cache.LRUCache;
import sootup.core.cache.provider.LRUCacheProvider;
import sootup.core.inputlocation.AnalysisInputLocation;
import sootup.core.model.SootClass;
import sootup.core.model.SourceType;
import sootup.core.types.ClassType;
import sootup.java.bytecode.frontend.inputlocation.JavaClassPathAnalysisInputLocation;
import sootup.java.core.views.JavaView;

/**
 * LRUCache was only safe because JavaView locked every call. With that lock removed, the cache's
 * access-ordered LinkedHashMap is written on every get. These tests fail on the old LRUCache and
 * pass once its methods are synchronized.
 */
public class LRUCacheConcurrencyTest {

  private static final String CLASSPATH =
      System.getProperty("bench.cp", "src/test/resources/demo/classes");
  private static final int CAPACITY = 50, THREADS = 16, OPS = 20_000, ROUNDS = 10;

  private static AnalysisInputLocation input() {
    return new JavaClassPathAnalysisInputLocation(CLASSPATH, SourceType.Application);
  }

  /** Control: the same workload on ONE thread must give zero errors, before and after the fix. */
  @Test
  public void singleThreadControl() throws Exception {
    List<SootClass> classes = new JavaView(input()).getClasses().collect(Collectors.toList());
    int failures = hammer(classes, 1, "LRU control (1 thread)");
    assertEquals(0, failures);
  }

  /** Hammer one LRUCache directly with real classes from many threads; check its invariants hold. */
  @Test
  public void cacheStaysConsistent() throws Exception {
    List<SootClass> classes = new JavaView(input()).getClasses().collect(Collectors.toList());
    int failures = hammer(classes, THREADS, "LRU");
    System.out.println("LRU TOTAL failures: " + failures);
    assertEquals(0, failures);
  }

  private static int hammer(List<SootClass> classes, int THREADS, String name) throws Exception {
    int failures = 0;
    for (int round = 0; round < ROUNDS; round++) {
      LRUCache cache = new LRUCache(CAPACITY);
      AtomicInteger errors = new AtomicInteger();
      CyclicBarrier gate = new CyclicBarrier(THREADS);
      ExecutorService pool = Executors.newFixedThreadPool(THREADS);
      List<Future<?>> fs = new ArrayList<>();
      for (int t = 0; t < THREADS; t++) {
        final long seed = round * 100L + t;
        fs.add(pool.submit(() -> {
          Random rnd = new Random(seed);
          if (THREADS > 1) gate.await();
          for (int i = 0; i < OPS; i++) {
            SootClass c = classes.get(rnd.nextInt(classes.size()));
            ClassType type = (ClassType) c.getType();
            try {
              switch (rnd.nextInt(4)) {
                case 0: cache.putClass(type, c); break;
                case 1: { SootClass got = cache.getClass(type);
                          if (got != null && !got.getType().equals(type)) errors.incrementAndGet(); break; }
                case 2: if (cache.computeIfAbsent(type, x -> c) != c) errors.incrementAndGet(); break;
                default: if (cache.getClasses().count() > CAPACITY) errors.incrementAndGet();
              }
              if (cache.size() > CAPACITY) errors.incrementAndGet();
            } catch (RuntimeException e) {
              errors.incrementAndGet();
            }
            if (rnd.nextInt(64) == 0) LockSupport.parkNanos(rnd.nextInt(20_000));
          }
          return null;
        }));
      }
      int hangs = 0;
      for (Future<?> f : fs) {
        try { f.get(1, TimeUnit.MINUTES); } catch (TimeoutException e) { hangs++; }
      }
      pool.shutdownNow();
      System.out.printf("%s round %2d: errors=%d hangs=%d size=%d%n", name, round, errors.get(), hangs, cache.size());
      failures += errors.get() + hangs;
    }
    return failures;
  }

  /** The realistic case: a JavaView configured with an LRU cache, used from many threads. */
  @Test
  public void viewWithLruCacheReturnsRightClasses() throws Exception {
    List<ClassType> types = new JavaView(input()).getClasses()
        .map(c -> (ClassType) c.getType()).collect(Collectors.toList());
    JavaView view = new JavaView(Collections.singletonList(input()), new LRUCacheProvider(CAPACITY));
    AtomicInteger wrong = new AtomicInteger();
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    List<Future<?>> fs = new ArrayList<>();
    for (int t = 0; t < THREADS; t++) {
      final long seed = t;
      fs.add(pool.submit(() -> {
        Random rnd = new Random(seed);
        for (int i = 0; i < 2_000; i++) {
          ClassType type = types.get(rnd.nextInt(types.size()));
          try {
            SootClass c = view.getClass(type).orElse(null);
            if (c == null || !c.getType().equals(type)) wrong.incrementAndGet();
          } catch (RuntimeException e) {
            wrong.incrementAndGet();
          }
        }
        return null;
      }));
    }
    for (Future<?> f : fs) f.get(2, TimeUnit.MINUTES);
    pool.shutdownNow();
    System.out.println("View+LRU wrong or failed lookups: " + wrong.get());
    assertEquals(0, wrong.get());
  }
}
