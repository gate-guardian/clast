// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast.internal;

/**
 * Open-addressing hash set for primitive non-zero 64-bit Clang AST IDs, avoiding {@link Long} boxing. Key {@code 0L} is
 * reserved as the empty slot sentinel and ignored.
 */
public final class LongHashSet {
    private static final int MAX_CAPACITY = 1 << 30;

    private long[] keys;
    private int size;
    private int threshold;

    public LongHashSet(int initialCapacity) {
        int cap = Long2ObjectMap.tableSizeFor(Math.max(initialCapacity, 16));
        this.keys = new long[cap];
        this.threshold = computeThreshold(cap);
    }

    public int size() {
        return size;
    }

    public boolean contains(long key) {
        if (key == 0L) {
            return false;
        }
        int mask = keys.length - 1;
        int idx = Long2ObjectMap.mix(key) & mask;
        while (true) {
            long k = keys[idx];
            if (k == 0L) {
                return false;
            }
            if (k == key) {
                return true;
            }
            idx = (idx + 1) & mask;
        }
    }

    public boolean add(long key) {
        if (key == 0L) {
            return false;
        }
        if (size >= threshold) {
            rehash();
        }
        return insert(keys, key);
    }

    private boolean insert(long[] kArr, long key) {
        int mask = kArr.length - 1;
        int idx = Long2ObjectMap.mix(key) & mask;
        while (true) {
            long k = kArr[idx];
            if (k == 0L) {
                kArr[idx] = key;
                size++;
                return true;
            }
            if (k == key) {
                return false;
            }
            idx = (idx + 1) & mask;
        }
    }

    private void rehash() {
        long[] oldKeys = keys;
        if (oldKeys.length >= MAX_CAPACITY) {
            if (size >= oldKeys.length - 1) {
                throw new IllegalStateException("LongHashSet capacity exceeded");
            }
            threshold = oldKeys.length - 1;
            return;
        }
        int newCap = oldKeys.length << 1;
        long[] newKeys = new long[newCap];
        size = 0;
        for (long k : oldKeys) {
            if (k != 0L) {
                insert(newKeys, k);
            }
        }
        this.keys = newKeys;
        this.threshold = computeThreshold(newCap);
    }

    private static int computeThreshold(int cap) {
        return Math.min(cap - 1, (int) (cap * 0.65));
    }
}
