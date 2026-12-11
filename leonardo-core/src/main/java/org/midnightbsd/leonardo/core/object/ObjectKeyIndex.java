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

/** Memory-bounded cache of sorted object keys. All filesystem I/O takes place outside its monitor. */
final class ObjectKeyIndex {

    static final int MAX_BUCKETS = 16;
    private static final long MAX_CACHE_BYTES = 64L * 1024 * 1024;
    private static final long MAX_CHANGES_BYTES = 1024L * 1024;

    enum KeyState { LIVE, DELETE_MARKER, DELETED }

    private final long budget;
    private final Map<String, BucketKeys> buckets = new LinkedHashMap<>(MAX_BUCKETS, 0.75f, true);
    private Build activeBuild;

    ObjectKeyIndex() {
        this(Math.min(MAX_CACHE_BYTES, Runtime.getRuntime().maxMemory() / 8));
    }

    ObjectKeyIndex(final long budget) {
        this.budget = budget;
    }

    synchronized NavigableSet<String> get(final String bucket, final boolean includeDeleteMarkers) {
        final var cached = buckets.get(bucket);
        if (cached == null) {
            return null;
        }
        return includeDeleteMarkers ? cached.allKeys : cached.liveKeys;
    }

    /** A single active build keeps the amount of temporary index state bounded. */
    synchronized Build start(final String bucket, final boolean includeDeleteMarkers) {
        final var cached = buckets.get(bucket);
        if (activeBuild != null || (cached != null && !cached.needsBuild(includeDeleteMarkers))) {
            return null;
        }
        activeBuild = new Build(bucket, budget);
        return activeBuild;
    }

    synchronized void update(final String bucket, final String key, final KeyState state) {
        final var cached = buckets.get(bucket);
        if (cached != null && cached.applyMutation(key, state, budget)) {
            trim();
        }
        if (activeBuild != null && activeBuild.bucket.equals(bucket)) {
            activeBuild.recordChange(key, state, Math.min(budget, MAX_CHANGES_BYTES));
        }
    }

    synchronized void publish(final Build build) {
        if (build.changes == null) {
            return;
        }
        // A mutation may have changed an entry before or after its directory
        // read. Apply the latest committed state for each changed key.
        for (final var change : build.changes.entrySet()) {
            if (change.getValue() == KeyState.DELETED) {
                build.result.applyMutation(change.getKey(), KeyState.DELETED, budget);
            }
        }
        for (final var change : build.changes.entrySet()) {
            if (change.getValue() != KeyState.DELETED) {
                build.result.applyMutation(change.getKey(), change.getValue(), budget);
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
        long bytes = buckets.values().stream().mapToLong(BucketKeys::bytes).sum();
        final var entries = buckets.values().iterator();
        while (buckets.size() > MAX_BUCKETS || bytes > budget) {
            bytes -= entries.next().bytes();
            entries.remove();
        }
    }

    /** Approximate one set node and a key with a UTF-16 backing array. */
    private static long weight(final String key) {
        return 128L + 2L * key.length();
    }

    static final class Build {
        private final String bucket;
        private final long budget;
        private final BucketKeys result = new BucketKeys();
        private Map<String, KeyState> changes = new HashMap<>();
        private long changesBytes;

        private Build(final String bucket, final long budget) {
            this.bucket = bucket;
            this.budget = budget;
        }

        void add(final String key, final KeyState state) {
            result.update(key, state, budget);
        }

        private void recordChange(final String key, final KeyState state, final long limit) {
            if (changes != null && changes.put(key, state) == null) {
                changesBytes += weight(key);
                if (changesBytes > limit) {
                    // A busy bucket can retry indexing after this request.
                    changes = null;
                }
            }
        }
    }

    private static final class BucketKeys {
        // A null set records that the view exceeded the budget and needs a scan.
        private NavigableSet<String> allKeys = new ConcurrentSkipListSet<>();
        private NavigableSet<String> liveKeys = new ConcurrentSkipListSet<>();
        private long allBytes;
        private long liveBytes;
        private boolean retryAll;
        private boolean retryLive;

        private boolean needsBuild(final boolean includeDeleteMarkers) {
            return includeDeleteMarkers ? allKeys == null && retryAll : liveKeys == null && retryLive;
        }

        private boolean applyMutation(final String key, final KeyState state, final long budget) {
            // An oversized view stays disabled until a mutation could reduce
            // its footprint. Rebuild on demand, using the next listing's scan.
            final boolean liveCouldShrink = state == KeyState.DELETE_MARKER
                    && (liveKeys == null || liveKeys.contains(key));
            if (state == KeyState.DELETED || liveCouldShrink) {
                retryAll |= allKeys == null;
                retryLive |= liveKeys == null;
            }
            return update(key, state, budget);
        }

        private boolean update(final String key, final KeyState state, final long budget) {
            final long previousBytes = bytes();
            allBytes += updateSet(allKeys, key, state != KeyState.DELETED);
            liveBytes += updateSet(liveKeys, key, state == KeyState.LIVE);
            // Keep ordinary listings indexed when accumulated delete markers
            // make the combined views too large for the cache.
            if (bytes() > budget) {
                allKeys = null;
                allBytes = 0;
                retryAll = false;
            }
            if (liveBytes > budget) {
                liveKeys = null;
                liveBytes = 0;
                retryLive = false;
            }
            return bytes() != previousBytes;
        }

        private long bytes() {
            return allBytes + liveBytes;
        }

        private static long updateSet(final NavigableSet<String> keys, final String key, final boolean present) {
            if (keys == null || (present ? !keys.add(key) : !keys.remove(key))) {
                return 0;
            }
            return present ? weight(key) : -weight(key);
        }
    }
}
