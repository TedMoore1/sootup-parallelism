package sootup.examples.demo;

import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import sootup.core.model.SootClass;
import sootup.core.model.SourceType;
import sootup.core.typehierarchy.ViewTypeHierarchy;
import sootup.core.types.ClassType;
import sootup.java.bytecode.frontend.inputlocation.JavaClassPathAnalysisInputLocation;
import sootup.java.core.views.JavaView;

/**
 * ViewTypeHierarchy is mutable: addType() appends to shared lists and maps. This test adds the
 * classes of a second jar from several threads while other threads query the hierarchy, then
 * checks the final hierarchy against what the classes declare.
 *
 * <p>Run with -Dbench.cp=<core jar> -Dbench.extra=<guava jar>.
 */
public class TypeHierarchyMutationStressTest {

  private static final String BASE = System.getProperty("bench.cp");
  private static final String EXTRA = System.getProperty("bench.extra");
  private static final int ADDERS = 8, QUERIERS = 8, ROUNDS = 10;

  private static JavaView view(String cp) {
    return new JavaView(new JavaClassPathAnalysisInputLocation(cp, SourceType.Application));
  }

  /** Control: the same adds and checks on one thread must give zero failures. */
  @Test
  public void singleThreadControl() throws Exception {
    assertEquals(0, run(1, 0, "control (1 thread)"));
  }

  @Test
  public void concurrentAddTypeAndQueries() throws Exception {
    int failures = run(ADDERS, QUERIERS, "concurrent");
    System.out.println("MUTATION TOTAL failures: " + failures);
    assertEquals(0, failures);
  }

  private static int run(int adders, int queriers, String name) throws Exception {
    assertNotNull(BASE, "pass -Dbench.cp");
    assertNotNull(EXTRA, "pass -Dbench.extra");
    List<SootClass> extra = view(EXTRA).getClasses().collect(Collectors.toList());
    List<ClassType> baseTypes =
        view(BASE).getClasses().map(c -> (ClassType) c.getType()).collect(Collectors.toList());
    int total = 0;

    for (int round = 0; round < ROUNDS; round++) {
      ViewTypeHierarchy h = new ViewTypeHierarchy(view(BASE));
      h.contains(baseTypes.get(0)); // build the initial hierarchy before the threads start
      AtomicInteger exceptions = new AtomicInteger();
      CountDownLatch addersDone = new CountDownLatch(adders);
      CyclicBarrier gate = new CyclicBarrier(adders + queriers);
      ExecutorService pool = Executors.newFixedThreadPool(adders + queriers);
      List<Future<?>> fs = new ArrayList<>();

      List<SootClass> shuffled = new ArrayList<>(extra);
      Collections.shuffle(shuffled, new Random(round));
      for (int t = 0; t < adders; t++) {
        List<SootClass> mine = new ArrayList<>();
        for (int i = t; i < shuffled.size(); i += adders) mine.add(shuffled.get(i));
        final long seed = round * 1000L + t;
        fs.add(pool.submit(() -> {
          Random rnd = new Random(seed);
          if (adders + queriers > 1) gate.await();
          try {
            for (SootClass c : mine) {
              try {
                h.addType(c);
              } catch (RuntimeException e) {
                exceptions.incrementAndGet();
              }
              if (rnd.nextInt(16) == 0) LockSupport.parkNanos(rnd.nextInt(20_000));
            }
          } finally {
            addersDone.countDown();
          }
          return null;
        }));
      }
      for (int t = 0; t < queriers; t++) {
        final long seed = round * 1000L + 500 + t;
        fs.add(pool.submit(() -> {
          Random rnd = new Random(seed);
          gate.await();
          while (addersDone.getCount() > 0) {
            ClassType a = baseTypes.get(rnd.nextInt(baseTypes.size()));
            ClassType b = baseTypes.get(rnd.nextInt(baseTypes.size()));
            try {
              h.getLowestCommonAncestors(a, b);
              h.subtypesOf(a).count();
              h.isClassSubtype(a, b);
            } catch (RuntimeException e) {
              exceptions.incrementAndGet();
            }
          }
          return null;
        }));
      }

      int hangs = 0;
      for (Future<?> f : fs) {
        try {
          f.get(2, TimeUnit.MINUTES);
        } catch (TimeoutException e) {
          hangs++;
        }
      }
      pool.shutdownNow();

      // After all adds: every added class must be present with the superclass it declares,
      // and must appear among its superclass's subtypes.
      int wrong = 0;
      for (SootClass c : extra) {
        ClassType type = (ClassType) c.getType();
        try {
          if (!h.contains(type)) {
            wrong++;
            continue;
          }
          if (!c.isInterface() && c.getSuperclass().isPresent()) {
            ClassType sup = (ClassType) c.getSuperclass().get();
            if (!h.superClassOf(type).equals(Optional.of(sup))) wrong++;
            else if (h.subtypesOf(sup).noneMatch(type::equals)) wrong++;
          }
        } catch (RuntimeException e) {
          wrong++;
        }
      }
      System.out.printf(
          "%s round %2d: exceptions=%d hangs=%d wrong=%d%n",
          name, round, exceptions.get(), hangs, wrong);
      total += exceptions.get() + hangs + wrong;
    }
    return total;
  }
}
