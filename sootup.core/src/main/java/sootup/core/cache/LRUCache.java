package sootup.core.cache;

/*-
 * #%L
 * SootUp
 * %%
 * Copyright (C) 1997 - 2024 Raja Vallée-Rai and others
 * %%
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as
 * published by the Free Software Foundation, either version 2.1 of the
 * License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Lesser Public License for more details.
 *
 * You should have received a copy of the GNU General Lesser Public
 * License along with this program.  If not, see
 * <http://www.gnu.org/licenses/lgpl-2.1.html>.
 * #L%
 */

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Stream;
import org.jspecify.annotations.NonNull;
import sootup.core.model.SootClass;
import sootup.core.types.ClassType;

/**
 * Cache that implements a least recently used strategy. If the amount of stored classes exceeds a
 * specified amount, the lest recently used class will be overwritten.
 *
 * <p>Thread-safe: every method locks this cache. The backing {@link LinkedHashMap} runs in access
 * order, so even {@link #getClass} reorders its internal list and is a write. JavaView used to
 * serialize all access with its own lock; since JavaView no longer does, the cache must.
 */
public class LRUCache implements ClassCache {
  private final LinkedHashMap<ClassType, SootClass> cache;

  public LRUCache(int cacheSize) {
    cache =
        new LinkedHashMap<ClassType, SootClass>(cacheSize, 1, true) {
          @Override
          protected boolean removeEldestEntry(Map.Entry<ClassType, SootClass> eldest) {
            return size() > cacheSize;
          }
        };
  }

  @Override
  public synchronized SootClass getClass(ClassType classType) {
    return cache.get(classType);
  }

  /** Returns a snapshot, so callers can stream it while other threads use the cache. */
  @NonNull
  @Override
  public synchronized Stream<SootClass> getClasses() {
    return new ArrayList<>(cache.values()).stream();
  }

  @Override
  public synchronized void putClass(ClassType classType, SootClass sootClass) {
    cache.putIfAbsent(classType, sootClass);
  }

  /**
   * Builds and stores the class at most once. The build runs under the lock, so builds through an
   * LRUCache stay one at a time, as they were before JavaView's lock was removed.
   */
  @Override
  public synchronized SootClass computeIfAbsent(
      ClassType classType, Function<ClassType, SootClass> builder) {
    SootClass c = cache.get(classType);
    if (c == null) {
      c = builder.apply(classType);
      cache.put(classType, c);
    }
    return c;
  }

  @Override
  public synchronized boolean hasClass(ClassType classType) {
    return cache.containsKey(classType);
  }

  @Override
  public synchronized int size() {
    return cache.size();
  }
}
