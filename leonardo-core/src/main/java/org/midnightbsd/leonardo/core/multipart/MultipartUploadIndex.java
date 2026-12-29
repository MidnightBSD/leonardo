/*
 * Copyright 2026 The Leonardo Authors.
 * Licensed under the Apache License, Version 2.0.
 * SPDX-License-Identifier: Apache-2.0
 */
package org.midnightbsd.leonardo.core.multipart;

import java.nio.file.attribute.FileTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.concurrent.ConcurrentSkipListMap;

import org.midnightbsd.leonardo.core.multipart.MultipartUploadStore.UploadSummary;

/** A bounded, bucket-scoped cache of the fields returned by ListMultipartUploads. */
final class MultipartUploadIndex {
    private static final int MAX_BUCKETS = 16;
    private final long budget = Math.min(32L * 1024 * 1024, Runtime.getRuntime().maxMemory() / 16);
    private final Map<String, BucketUploads> buckets = new LinkedHashMap<>(MAX_BUCKETS, 0.75f, true);
    private Build active;

    record DirectoryId(Object fileKey, FileTime createdAt) {}

    record Cursor(String key, String uploadId) implements Comparable<Cursor> {
        @Override
        public int compareTo(final Cursor other) {
            final int byKey = key.compareTo(other.key);
            return byKey == 0 ? uploadId.compareTo(other.uploadId) : byKey;
        }
    }

    synchronized NavigableMap<Cursor, UploadSummary> get(final String bucket, final DirectoryId directory) {
        final var cached = buckets.get(bucket);
        if (cached != null && !cached.directory.equals(directory)) {
            buckets.remove(bucket);
            return null;
        }
        return cached == null ? null : cached.uploads;
    }

    synchronized Build start(final String bucket, final DirectoryId directory) {
        if (directory == null || active != null || buckets.containsKey(bucket)) {
            return null;
        }
        active = new Build(bucket, directory, budget);
        return active;
    }

    synchronized void finish(final Build build, final boolean complete, final DirectoryId directory) {
        if (build == null) {
            return;
        }
        active = null;
        if (complete && !build.changed && build.result.directory.equals(directory)) {
            buckets.put(build.bucket, build.result);
            trim();
        }
    }

    synchronized void invalidate(final String bucket) {
        markBuildChanged(bucket);
        buckets.remove(bucket);
    }

    synchronized void update(final String bucket, final DirectoryId before, final DirectoryId after,
                             final UploadSummary upload, final boolean present) {
        markBuildChanged(bucket);
        final var cached = buckets.get(bucket);
        if (cached == null) {
            return;
        }
        if (!Objects.equals(before, after) || !cached.directory.equals(after)) {
            buckets.remove(bucket);
            return;
        }
        if (cached.uploads == null) {
            if (!present) {
                buckets.remove(bucket);
            }
            return;
        }
        if (present) {
            cached.add(upload, budget);
        } else {
            final var removed = cached.uploads.remove(upload.cursor());
            if (removed != null) {
                cached.bytes -= weight(removed);
            }
        }
        trim();
    }

    private void markBuildChanged(final String bucket) {
        if (active != null && active.bucket.equals(bucket)) {
            active.changed = true;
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

    private static long weight(final UploadSummary upload) {
        final int ownerLength = upload.owner() == null ? 0 : upload.owner().length();
        return 256L + 2L * (upload.key().length() + upload.uploadId().length() + ownerLength);
    }

    static final class Build {
        private final String bucket;
        private final long budget;
        private final BucketUploads result;
        private boolean changed;

        private Build(final String bucket, final DirectoryId directory, final long budget) {
            this.bucket = bucket;
            this.budget = budget;
            this.result = new BucketUploads(directory);
        }

        void add(final UploadSummary upload) {
            result.add(upload, budget);
        }
    }

    private static final class BucketUploads {
        private final DirectoryId directory;
        // A null map suppresses repeated rebuilds for oversized buckets.
        private NavigableMap<Cursor, UploadSummary> uploads = new ConcurrentSkipListMap<>();
        private long bytes;

        private BucketUploads(final DirectoryId directory) {
            this.directory = directory;
        }

        private void add(final UploadSummary upload, final long budget) {
            if (uploads == null) {
                return;
            }
            final var previous = uploads.put(upload.cursor(), upload);
            bytes += weight(upload);
            if (previous != null) {
                bytes -= weight(previous);
            }
            if (bytes > budget) {
                uploads = null;
                bytes = 0;
            }
        }
    }
}
