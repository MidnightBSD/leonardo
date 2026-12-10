/*
 * Copyright 2026 The Leonardo Authors.
 * Licensed under the Apache License, Version 2.0.
 * SPDX-License-Identifier: Apache-2.0
 */
package org.midnightbsd.leonardo.core.object;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.NavigableSet;
import java.util.concurrent.ConcurrentSkipListSet;

/** Memory-bounded cache of sorted live keys. All filesystem I/O takes place outside its monitor. */
final class ObjectKeyIndex {

    static final int MAX_BUCKETS = 16;
    private static final long MAX_CACHE_BYTES = 64L * 1024 * 1024;
    private static final long MAX_CHANGES_BYTES = 1024L * 1024;

    private final long budget;
    private final Map<String, BucketKeys> buckets = new LinkedHashMap<>(MAX_BUCKETS, 0.75f, true);
    private Build activeBuild;

    ObjectKeyIndex() {
        this(Math.min(MAX_CACHE_BYTES, Runtime.getRuntime().maxMemory() / 8));
    }

    ObjectKeyIndex(final long budget) {
        this.budget = budget;
    }

    synchronized NavigableSet<String> get(final String bucket) {
        final var cached = buckets.get(bucket);
        return cached == null ? null : cached.keys;
    }

    /** A single active build keeps the amount of temporary index state bounded. */
    synchronized Build start(final String bucket) {
        if (activeBuild != null || buckets.containsKey(bucket)) {
            return null;
        }
        activeBuild = new Build(bucket, budget);
        return activeBuild;
    }

    synchronized void update(final String bucket, final String key, final boolean live) {
        final var cached = buckets.get(bucket);
        if (cached != null && cached.keys != null && cached.update(key, live, budget)) {
            trim();
        }
        if (activeBuild != null && activeBuild.bucket.equals(bucket)) {
            activeBuild.recordChange(key, live, Math.min(budget, MAX_CHANGES_BYTES));
        }
    }

    synchronized void publish(final Build build) {
        if (build.changes == null) {
            return;
        }
        // A mutation may have changed an entry before or after its directory
        // read. Apply the latest committed state for each changed key.
        for (final var change : build.changes.entrySet()) {
            if (!change.getValue()) {
                build.result.update(change.getKey(), false, budget);
            }
        }
        for (final var change : build.changes.entrySet()) {
            if (change.getValue()) {
                build.result.update(change.getKey(), true, budget);
            }
        }
        buckets.put(build.bucket, build.result);
        trim();
    }

    synchronized void finish(final Build build) {
        if (activeBuild == build) {
            activeBuild = null;
        }
    }

    private void trim() {
        long bytes = buckets.values().stream().mapToLong(bucket -> bucket.bytes).sum();
        final var entries = buckets.values().iterator();
        while (buckets.size() > MAX_BUCKETS || bytes > budget) {
            bytes -= entries.next().bytes;
            entries.remove();
        }
    }

    /** Approximate the string, its backing array (worst case UTF-16), and index node overhead. */
    private static long weight(final String key) {
        return 128L + 2L * key.length();
    }

    static final class Build {
        private final String bucket;
        private final long budget;
        private final BucketKeys result = new BucketKeys();
        private Map<String, Boolean> changes = new HashMap<>();
        private long changesBytes;

        private Build(final String bucket, final long budget) {
            this.bucket = bucket;
            this.budget = budget;
        }

        void add(final String key) {
            result.update(key, true, budget);
        }

        private void recordChange(final String key, final boolean live, final long limit) {
            if (changes != null && changes.put(key, live) == null) {
                changesBytes += weight(key);
                if (changesBytes > limit) {
                    // A busy bucket can retry indexing after this request.
                    changes = null;
                }
            }
        }
    }

    private static final class BucketKeys {
        // A null set records that the bucket exceeded the budget. Keep only
        // the bucket name in the LRU and scan for its requested page.
        private NavigableSet<String> keys = new ConcurrentSkipListSet<>();
        private long bytes;

        private boolean update(final String key, final boolean live, final long budget) {
            if (keys == null) {
                return false;
            }
            if (live ? !keys.add(key) : !keys.remove(key)) {
                return false;
            }
            bytes += live ? weight(key) : -weight(key);
            if (bytes > budget) {
                keys = null;
                bytes = 0;
            }
            return true;
        }
    }
}
