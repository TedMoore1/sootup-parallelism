package sootup.examples.demo;

import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.stream.*;

import org.junit.jupiter.api.Test;

import sootup.core.inputlocation.AnalysisInputLocation;
import sootup.core.model.SourceType;
import sootup.core.types.ClassType;
import sootup.java.bytecode.frontend.inputlocation.JavaClassPathAnalysisInputLocation;
import sootup.java.core.JavaSootClass;
import sootup.java.core.views.JavaView;

/**
 * Concurrency correctness tests for JavaView's class resolution path.
 *
 * These FAIL on an unsynchronized-but-unfixed JavaView and PASS once the
 * cache and loading strategy are made thread-safe. They are the evidence
 * that removing `synchronized` alone is not a fix.
 */
public class ConcurrencyTests {

  private static final String CLASSPATH =
      System.getProperty("bench.cp", "src/test/resources/demo/classes");

  private JavaView freshView() {
    AnalysisInputLocation in =
        new JavaClassPathAnalysisInputLocation(CLASSPATH, SourceType.Application);
    return new JavaView(in);
  }

  private List<ClassType> allTypes(JavaView v) {
    return v.getClasses()
        .map(c -> (ClassType) c.getType())
        .collect(Collectors.toList());
  }

  /**
   * Many threads request the SAME class at the same instant.
   *
   * Unfixed: both threads miss the cache, both call buildClass, and because
   * FullCache.putClass uses putIfAbsent only the first is stored — the others
   * return instances that are not in the cache. Two distinct SootClass objects
   * then exist for one ClassType.
   */
  @Test
  public void oneInstancePerClassType() throws Exception {
    JavaView view = freshView();
    ClassType type = allTypes(freshView()).get(0);

    int threads = 32;
    CyclicBarrier gate = new CyclicBarrier(threads);
    ExecutorService pool = Executors.newFixedThreadPool(threads);

    List<Future<JavaSootClass>> fs = new ArrayList<>();
    for (int i = 0; i < threads; i++) {
      fs.add(pool.submit(() -> {
        gate.await();                       // release all at once
        return view.getClass(type).orElseThrow();
      }));
    }

    Set<JavaSootClass> distinct = Collections.newSetFromMap(new IdentityHashMap<>());
    for (Future<JavaSootClass> f : fs) distinct.add(f.get());
    pool.shutdown();

    System.out.printf(">>> distinct instances for %s: %d (want 1)%n", type, distinct.size());
    assertEquals(1, distinct.size(),
        "duplicate SootClass instances for one ClassType");
  }

  /**
   * Many threads resolve many DIFFERENT classes.
   *
   * Unfixed: concurrent writes to FullCache's plain HashMap can drop entries,
   * throw, or hang. absentClasses (a plain HashSet) races the same way.
   */
  @Test
  public void cacheHoldsEveryResolvedClass() throws Exception {
    JavaView view = freshView();
    List<ClassType> types = allTypes(freshView());
    assertFalse(types.isEmpty(), "no classes found — check bench.cp");

    ExecutorService pool = Executors.newFixedThreadPool(16);
    List<Future<?>> fs = types.stream()
        .map(t -> pool.submit(() -> view.getClass(t).orElseThrow()))
        .collect(Collectors.toList());
    for (Future<?> f : fs) f.get();          // surfaces any thrown exception
    pool.shutdown();

    long cached = view.getClasses().count();
    System.out.printf(">>> resolved %d, cache holds %d%n", types.size(), cached);
    assertEquals(types.size(), cached, "classes lost from the cache");
  }

  /** Run the race repeatedly — concurrency bugs are probabilistic. */
  @Test
  public void repeatedRunsAreStable() throws Exception {
    for (int i = 0; i < 20; i++) {
      oneInstancePerClassType();
      cacheHoldsEveryResolvedClass();
    }
  }
}
