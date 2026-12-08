package sootup.examples.demo;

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

public class Demo {

    private static final String CLASSES = "src/test/resources/demo/classes";
    private static final int N = 8;

    private JavaView newView() {
        return new JavaView(
                new JavaClassPathAnalysisInputLocation(CLASSES, SourceType.Application));
    }

    private List<ClassType> types(JavaView view) {
        return IntStream.rangeClosed(1, N)
                .mapToObj(i -> view.getIdentifierFactory().getClassType("C" + i))
                .collect(Collectors.toList());
    }

    @Test
    public void classResolutionIsSerial() throws Exception {
        JavaView view = newView();
        List<ClassType> types = types(view);

        ExecutorService pool = Executors.newFixedThreadPool(N);
        long start = System.nanoTime();

        List<Future<?>> futures = types.stream()
                .map(t -> pool.submit(() -> view.getClass(t)))
                .collect(Collectors.toList());
        for (Future<?> f : futures) f.get();
        pool.shutdown();

        System.out.printf("%n>>> RESOLUTION: %d classes on %d threads = %d ms%n%n",
                N, N, (System.nanoTime() - start) / 1_000_000);
    }

    @Test
    public void bodyConstructionIsParallel() {
        JavaView view = newView();

        List<JavaSootClass> classes = types(view).stream()
                .map(t -> view.getClass(t).get())
                .collect(Collectors.toList());

        long seq = System.nanoTime();
        classes.forEach(c -> c.getMethods().forEach(SootMethod::getBody));
        long seqMs = (System.nanoTime() - seq) / 1_000_000;

        JavaView view2 = newView();
        List<JavaSootClass> classes2 = types(view2).stream()
                .map(t -> view2.getClass(t).get())
                .collect(Collectors.toList());

        long par = System.nanoTime();
        classes2.parallelStream()
                .forEach(c -> c.getMethods().forEach(SootMethod::getBody));
        long parMs = (System.nanoTime() - par) / 1_000_000;

        System.out.printf("%n>>> BODIES: sequential %d ms, parallel %d ms%n%n", seqMs, parMs);
    }
}