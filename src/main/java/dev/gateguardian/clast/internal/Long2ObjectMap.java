// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast.internal;

import java.util.Objects;
import java.util.function.UnaryOperator;
import org.jspecify.annotations.Nullable;

/**
 * Open-addressing hash map from primitive 64-bit Clang AST IDs to non-null values, avoiding {@link Long} boxing.
 * Key {@code 0L} is reserved as the empty slot sentinel and ignored on lookup/insertion.
 */
public final class Long2ObjectMap<V> {
    private static final int MAX_CAPACITY = 1 << 30;

    private long[] keys;
    private @Nullable Object[] values;
    private int size;
    private int threshold;

    public Long2ObjectMap(int initialCapacity) {
        int cap = tableSizeFor(Math.max(initialCapacity, 16));
        this.keys = new long[cap];
        this.values = new Object[cap];
        this.threshold = computeThreshold(cap);
    }

    public int size() {
        return size;
    }

    @SuppressWarnings("unchecked")
    public @Nullable V get(long key) {
        if (key == 0L) {
            return null;
        }
        int mask = keys.length - 1;
        int idx = mix(key) & mask;
        while (true) {
            long k = keys[idx];
            if (k == 0L) {
                return null;
            }
            if (k == key) {
                return (V) values[idx];
            }
            idx = (idx + 1) & mask;
        }
    }

    public @Nullable V put(long key, V value) {
        return putInternal(key, Objects.requireNonNull(value, "value"), true);
    }

    public @Nullable V putIfAbsent(long key, V value) {
        return putInternal(key, Objects.requireNonNull(value, "value"), false);
    }

    public void replaceAll(UnaryOperator<V> operator) {
        Objects.requireNonNull(operator, "operator");
        for (int i = 0; i < keys.length; i++) {
            if (keys[i] != 0L) {
                @SuppressWarnings("unchecked")
                V current = (V) values[i];
                if (current != null) {
                    values[i] = Objects.requireNonNull(operator.apply(current), "replaced value");
                }
            }
        }
    }

    private @Nullable V putInternal(long key, V value, boolean overwrite) {
        if (key == 0L) {
            return null;
        }
        if (size >= threshold) {
            rehash();
        }
        return insert(keys, values, key, value, overwrite);
    }

    @SuppressWarnings("unchecked")
    private @Nullable V insert(long[] kArr, @Nullable Object[] vArr, long key, V value, boolean overwrite) {
        int mask = kArr.length - 1;
        int idx = mix(key) & mask;
        while (true) {
            long k = kArr[idx];
            if (k == 0L) {
                kArr[idx] = key;
                vArr[idx] = value;
                size++;
                return null;
            }
            if (k == key) {
                V prev = (V) vArr[idx];
                if (overwrite) {
                    vArr[idx] = value;
                }
                return prev;
            }
            idx = (idx + 1) & mask;
        }
    }

    private void rehash() {
        long[] oldKeys = keys;
        @Nullable Object[] oldValues = values;
        if (oldKeys.length >= MAX_CAPACITY) {
            if (size >= oldKeys.length - 1) {
                throw new IllegalStateException("Long2ObjectMap capacity exceeded");
            }
            threshold = oldKeys.length - 1;
            return;
        }
        int newCap = oldKeys.length << 1;
        long[] newKeys = new long[newCap];
        @Nullable Object[] newValues = new Object[newCap];
        size = 0;
        for (int i = 0; i < oldKeys.length; i++) {
            long k = oldKeys[i];
            if (k != 0L) {
                @SuppressWarnings("unchecked")
                V v = (V) oldValues[i];
                if (v != null) {
                    insert(newKeys, newValues, k, v, true);
                }
            }
        }
        this.keys = newKeys;
        this.values = newValues;
        this.threshold = computeThreshold(newCap);
    }

    private static int computeThreshold(int cap) {
        return Math.min(cap - 1, (int) (cap * 0.65));
    }

    static int mix(long key) {
        long h = key * 0x9E3779B97F4A7C15L;
        return Long.hashCode(h);
    }

    static int tableSizeFor(int cap) {
        int n = -1 >>> Integer.numberOfLeadingZeros(cap - 1);
        if (n < 15) {
            return 16;
        }
        return n >= MAX_CAPACITY ? MAX_CAPACITY : n + 1;
    }
}
