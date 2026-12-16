/*
 * Copyright (c) 2026, 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.  Oracle designates this
 * particular file as subject to the "Classpath" exception as provided
 * by Oracle in the LICENSE file that accompanied this code.
 *
 * This code is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General Public License
 * version 2 for more details (a copy is included in the LICENSE file that
 * accompanied this code).
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 *
 * Please contact Oracle, 500 Oracle Parkway, Redwood Shores, CA 94065 USA
 * or visit www.oracle.com if you need additional information or have any
 * questions.
 */
package com.oracle.svm.interpreter.metadata;

import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;

/**
 * This cache allows arrays with the same contents to be shared across multiple users. It is used
 * for interpreter signature kinds and for interface hash tables stored in metaspace. Interface
 * hash tables can be large, and classes with the same marker interfaces, such as array classes,
 * may have identical tables.
 * <p>
 * The arrays are held weakly so the cache does not become an additional root once runtime-loaded
 * classes can be unloaded. Callers must leave the shared arrays unchanged.
 */
public final class WeakArrayCache<T> {
    private final ConcurrentHashMap<Entry<T>, Entry<T>> canonicalMap = new ConcurrentHashMap<>();
    private final ReferenceQueue<T> queue = new ReferenceQueue<>();
    private final UnaryOperator<T> factory;

    private WeakArrayCache(UnaryOperator<T> factory) {
        this.factory = factory;
    }

    public static WeakArrayCache<byte[]> forByteArrays(UnaryOperator<byte[]> factory) {
        return new WeakArrayCache<>(factory);
    }

    public static WeakArrayCache<long[]> forLongArrays(UnaryOperator<long[]> factory) {
        return new WeakArrayCache<>(factory);
    }

    /**
     * Returns the cached array with matching contents. On a miss, the factory must return the
     * input array or a copy with the same contents. A null input returns null.
     */
    public T getOrCreate(T array) {
        if (array == null) {
            return null;
        }
        drainQueue();

        int hash = switch (array) {
            case byte[] bytes -> Arrays.hashCode(bytes);
            case long[] longs -> Arrays.hashCode(longs);
            default -> throw new IllegalArgumentException("Expected a byte[] or long[]");
        };
        Entry<T> probe = new Entry<>(array, null, hash);
        Entry<T> canonical = canonicalMap.get(probe);
        if (canonical != null) {
            T existing = canonical.get();
            if (existing != null) {
                return existing;
            }
            canonicalMap.remove(canonical, canonical);
        }

        T canonicalArray = factory.apply(array);
        Entry<T> entry = new Entry<>(canonicalArray, queue, hash);
        while (true) {
            Entry<T> concurrent = canonicalMap.putIfAbsent(entry, entry);
            if (concurrent == null) {
                return canonicalArray;
            }
            T existing = concurrent.get();
            if (existing != null) {
                return existing;
            }
            canonicalMap.remove(concurrent, concurrent);
        }
    }

    private void drainQueue() {
        Reference<? extends T> stale;
        while ((stale = queue.poll()) != null) {
            canonicalMap.remove(stale, stale);
        }
    }

    private static final class Entry<T> extends WeakReference<T> {
        private final int hash;

        private Entry(T referent, ReferenceQueue<T> queue, int hash) {
            super(referent, queue);
            this.hash = hash;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof Entry<?> other) || hash != other.hash) {
                return false;
            }
            // A map only compares entries for the same array type.
            Object otherArray = other.get();
            return switch (get()) {
                case byte[] bytes -> Arrays.equals(bytes, (byte[]) otherArray);
                case long[] longs -> Arrays.equals(longs, (long[]) otherArray);
                case null, default -> false;
            };
        }

        @Override
        public int hashCode() {
            return hash;
        }
    }
}
