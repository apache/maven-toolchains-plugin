/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package org.apache.maven.plugins.toolchain.jdk;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

import org.apache.maven.toolchain.model.ToolchainModel;
import org.codehaus.plexus.util.xml.Xpp3Dom;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Regression tests for the race between {@code parallelStream()} workers and
 * {@code writeCache()} on the {@code cacheModified} flag (GH-173).
 *
 * <p>{@link ToolchainDiscoverer#getToolchainModel(Path)} used to update the
 * cache and set {@code cacheModified = true} without synchronizing against
 * {@code writeCache()}, which is a synchronized method that persists the cache
 * file and then clears the flag. A worker could therefore mark the cache dirty
 * <em>while</em> {@code writeCache()} was persisting it; the subsequent
 * {@code cacheModified = false} swallowed that update and the newly discovered
 * toolchain was silently dropped from the cache file. {@code cacheModified}
 * being volatile only guarantees visibility of the write, it does not make the
 * check-then-act sequence atomic.</p>
 *
 * <p>The first test forces that exact interleaving deterministically: a spy
 * cache blocks {@code writeCache()} inside its critical section, and a worker
 * must not be able to complete its cache update until the writer leaves. With
 * the fix the worker blocks on the discoverer monitor and its dirty flag is
 * set after the clear; without the fix the worker completes inside the window
 * and the test fails.</p>
 */
public class ToolchainDiscovererConcurrencyTest {

    /** Generous enough that an un-synchronized worker always completes; short enough to keep the test fast. */
    private static final long BLOCKED_GRACE_MS = 750;

    /** Discovers fake JDKs instantly: the real implementation forks a JVM per JDK. */
    private static class FakeDiscoverer extends ToolchainDiscoverer {
        @Override
        ToolchainModel doGetToolchainModel(Path jdk) {
            ToolchainModel model = new ToolchainModel();
            model.setType("jdk");
            model.addProvide(ToolchainDiscoverer.VERSION, "17.0.21.1");
            model.addProvide(ToolchainDiscoverer.VENDOR, "test-vendor");
            Xpp3Dom config = new Xpp3Dom("configuration");
            Xpp3Dom home = new Xpp3Dom(ToolchainDiscoverer.JDK_HOME);
            home.setValue(jdk.toString());
            config.addChild(home);
            model.setConfiguration(config);
            return model;
        }
    }

    /**
     * Delegating map whose {@code values()} view blocks once, pinning the
     * writer thread inside the writeCache() critical section.
     */
    private static class SpyMap<K, V> implements Map<K, V> {
        private final Map<K, V> delegate = new ConcurrentHashMap<>();
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final AtomicBoolean armed = new AtomicBoolean(true);

        @Override
        public Collection<V> values() {
            if (armed.compareAndSet(true, false)) {
                entered.countDown();
                try {
                    if (!release.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("test: writer never released");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            }
            return delegate.values();
        }

        @Override
        public int size() {return delegate.size();}
        @Override
        public boolean isEmpty() {return delegate.isEmpty();}
        @Override
        public boolean containsKey(Object key) {return delegate.containsKey(key);}
        @Override
        public boolean containsValue(Object value) {return delegate.containsValue(value);}
        @Override
        public V get(Object key) {return delegate.get(key);}
        @Override
        public V put(K key, V value) {return delegate.put(key, value);}
        @Override
        public V remove(Object key) {return delegate.remove(key);}
        @Override
        public void putAll(Map<? extends K, ? extends V> m) {delegate.putAll(m);}
        @Override
        public void clear() {delegate.clear();}
        @Override
        public Set<K> keySet() {return delegate.keySet();}
        @Override
        public Set<Map.Entry<K, V>> entrySet() {return delegate.entrySet();}
    }

    private static Field findField(Class<?> type, String name) throws NoSuchFieldException {
        Class<?> c = type;
        while (c != null) {
            try {
                return c.getDeclaredField(name);
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field f = findField(target.getClass(), name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static Object getField(Object target, String name) throws Exception {
        Field f = findField(target.getClass(), name);
        f.setAccessible(true);
        return f.get(target);
    }

    private static void invokeWriteCache(Object discoverer) throws Exception {
        Class<?> c = discoverer.getClass();
        Method m = null;
        while (c != null && m == null) {
            try {
                m = c.getDeclaredMethod("writeCache");
            } catch (NoSuchMethodException e) {
                c = c.getSuperclass();
            }
        }
        if (m == null) {
            throw new NoSuchMethodException("writeCache");
        }
        m.setAccessible(true);
        try {
            m.invoke(discoverer);
        } catch (InvocationTargetException e) {
            throw new RuntimeException(e.getCause());
        }
    }

    private static Path cacheFile(Path tempDir) {
        return tempDir.resolve(".m2").resolve("discovered-jdk-toolchains-cache.xml");
    }

    @Test
    void workerMustNotUpdateCacheWhileWriterIsPersisting(@TempDir Path tempDir) throws Exception {
        String originalUserHome = System.getProperty(ToolchainDiscoverer.USER_HOME);
        System.setProperty(ToolchainDiscoverer.USER_HOME, tempDir.toString());
        try {
            FakeDiscoverer discoverer = new FakeDiscoverer();
            SpyMap<Path, ToolchainModel> spy = new SpyMap<>();
            // cache == spy, cacheModified == true -> writeCache() persists
            // (and blocks inside values()) instead of taking the fast path.
            setField(discoverer, "cache", spy);
            setField(discoverer, "cacheModified", Boolean.TRUE);

            // Writer thread: enters writeCache() and blocks inside its
            // critical section at spy.values(), holding the discoverer
            // monitor (writeCache() is synchronized).
            Thread writer = new Thread(() -> {
                try {
                    invokeWriteCache(discoverer);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }, "cache-writer");
            writer.start();
            assertTrue(spy.entered.await(5, TimeUnit.SECONDS),
                    "writer never reached the persistence section");

            // Worker thread: mimics a parallelStream() element recording a new
            // toolchain discovery while the writer is inside writeCache().
            Path fakeJdk = Paths.get(tempDir.toString(), "fake-jdk");
            Files.createDirectories(fakeJdk);
            AtomicBoolean workerDone = new AtomicBoolean(false);
            Thread worker = new Thread(() -> {
                discoverer.getToolchainModel(fakeJdk);
                workerDone.set(true);
            }, "discovery-worker");
            worker.start();

            // The fix serializes cache updates against persistence: while
            // writeCache() holds the discoverer monitor the worker must not
            // complete. Without the fix (no synchronization around the
            // cache.put/cacheModified update) it completes immediately and
            // its dirty flag is swallowed by the writer's clear.
            Thread.sleep(BLOCKED_GRACE_MS);
            assertFalse(workerDone.get(),
                    "worker updated the cache while writeCache() was persisting it "
                            + "- the dirty flag it sets will be swallowed by the writer "
                            + "and the new toolchain lost (GH-173)");

            // Release the writer; it finishes its critical section (clearing
            // the flag), then the worker records the discovery afterwards.
            spy.release.countDown();
            writer.join(TimeUnit.SECONDS.toMillis(10));
            worker.join(TimeUnit.SECONDS.toMillis(10));
            assertTrue(workerDone.get(), "worker did not complete after the writer finished");
            assertEquals(Boolean.TRUE, getField(discoverer, "cacheModified"),
                    "discovery completed after persistence but did not mark the cache dirty");

            // The surviving dirty flag must be consumable: a follow-up
            // writeCache() persists the discovered toolchain.
            invokeWriteCache(discoverer);
            Path file = cacheFile(tempDir);
            assertTrue(Files.isRegularFile(file), "cache file was not written");
            assertTrue(Files.readString(file).contains(fakeJdk.toString()),
                    "newly discovered toolchain missing from the cache file");
            assertEquals(Boolean.FALSE, getField(discoverer, "cacheModified"),
                    "dirty flag not cleared after a successful write");
        } finally {
            System.setProperty(ToolchainDiscoverer.USER_HOME, originalUserHome);
        }
    }

    @Test
    void parallelDiscoveryKeepsEveryEntryAfterRepeatedWrites(@TempDir Path tempDir) throws Exception {
        String originalUserHome = System.getProperty(ToolchainDiscoverer.USER_HOME);
        System.setProperty(ToolchainDiscoverer.USER_HOME, tempDir.toString());
        try {
            FakeDiscoverer discoverer = new FakeDiscoverer();
            Map<Path, ToolchainModel> cache = new ConcurrentHashMap<>();
            setField(discoverer, "cache", cache);
            setField(discoverer, "cacheModified", Boolean.FALSE);

            int jdkCount = 24;
            List<Path> jdks = java.util.stream.IntStream.range(0, jdkCount)
                    .mapToObj(i -> Paths.get(tempDir.toString(), "jdk-" + i))
                    .collect(Collectors.toList());

            // Hammer getToolchainModel() from a parallel stream (as
            // discoverToolchains() does) while the main thread keeps
            // persisting, mimicking overlapping singleton invocations.
            AtomicBoolean writerRun = new AtomicBoolean(true);
            Thread writer = new Thread(() -> {
                while (writerRun.get()) {
                    try {
                        invokeWriteCache(discoverer);
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }
            }, "hammering-writer");
            writer.start();

            jdks.parallelStream().forEach(discoverer::getToolchainModel);

            writerRun.set(false);
            writer.join(TimeUnit.SECONDS.toMillis(10));
            invokeWriteCache(discoverer);

            // Every discovery must be observable in the cache file after the
            // final write, and the dirty flag must be clear.
            assertEquals(jdkCount, cache.size(), "cache entries missing");
            Path file = cacheFile(tempDir);
            assertTrue(Files.isRegularFile(file), "cache file not written");
            String xml = Files.readString(file);
            for (Path jdk : jdks) {
                assertTrue(xml.contains(jdk.toString()),
                        "toolchain " + jdk + " lost from the cache file");
            }
            assertEquals(Boolean.FALSE, getField(discoverer, "cacheModified"),
                    "dirty flag still set after final write");
        } finally {
            System.setProperty(ToolchainDiscoverer.USER_HOME, originalUserHome);
        }
    }
}