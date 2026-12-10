/*
 * Copyright 2026 The Leonardo Authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * SPDX-License-Identifier: Apache-2.0
 */
package org.midnightbsd.leonardo.core.object;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.inject.Singleton;
import org.midnightbsd.leonardo.storage.AtomicFileWriter;
import org.midnightbsd.leonardo.storage.layout.StorageLayout;
import org.midnightbsd.leonardo.storage.lock.StripedLockManager;
import org.midnightbsd.leonardo.yaml.YamlMappers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Optional;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentSkipListSet;

/**
 * Reads and writes per-object YAML metadata files under
 * {@code <base_dir>/buckets/<bucket>/_meta/objects/<sha256-of-key>.yaml}.
 */
@Singleton
public final class ObjectMetadataStore {

    private static final Logger LOG = LoggerFactory.getLogger(ObjectMetadataStore.class);
    private static final int DEFAULT_MAX_KEYS = 1000;
    private static final int MAX_INDEXED_BUCKETS = 16;

    private final StorageLayout layout;
    private final AtomicFileWriter writer;
    private final ObjectMapper yaml = YamlMappers.get();
    private final StripedLockManager objectLocks = new StripedLockManager();
    private final StripedLockManager indexLocks = new StripedLockManager();
    private final Map<String, NavigableSet<String>> liveKeys = Collections.synchronizedMap(
            new LinkedHashMap<>(MAX_INDEXED_BUCKETS, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(final Map.Entry<String, NavigableSet<String>> eldest) {
                    return size() > MAX_INDEXED_BUCKETS;
                }
            });

    public ObjectMetadataStore(
            final StorageLayout layout,
            final AtomicFileWriter writer) {
        this.layout = layout;
        this.writer = writer;
    }

    /** Shared with callers that hold the key lock across read-modify-write operations. */
    StripedLockManager objectLocks() {
        return objectLocks;
    }

    /** Writes (or overwrites) the object metadata YAML atomically. */
    public void write(final String bucket, final ObjectMetadata meta) throws IOException {
        final Path target = layout.objectMetaFile(bucket, meta.key());
        final var keyLock = objectLocks.lockFor(bucket + "/" + meta.key()).writeLock();
        final var indexLock = indexLocks.lockFor(bucket).readLock();
        keyLock.lock();
        indexLock.lock();
        try {
            writer.write(target, out -> {
                try {
                    yaml.writeValue(out, meta);
                } catch (final IOException ex) {
                    throw new UncheckedIOException(ex);
                }
            });
            final var keys = liveKeys.get(bucket);
            if (keys != null) {
                if (meta.isDeleteMarker()) {
                    keys.remove(meta.key());
                } else {
                    keys.add(meta.key());
                }
            }
        } finally {
            indexLock.unlock();
            keyLock.unlock();
        }
    }

    /** Reads object metadata. Returns empty if the object doesn't exist. */
    public Optional<ObjectMetadata> read(final String bucket, final String key) {
        final Path path = layout.objectMetaFile(bucket, key);
        if (!Files.exists(path)) {
            return Optional.empty();
        }
        try {
            return Optional.of(yaml.readValue(path.toFile(), ObjectMetadata.class));
        } catch (final IOException ex) {
            LOG.warn("Failed to read object metadata for '{}/{}': {}", bucket, key, ex.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Reads a specific version of an object. Returns the current metadata if the
     * versionId matches, or reconstructs a partial ObjectMetadata from the version
     * history. Returns empty when no match is found.
     */
    public Optional<ObjectMetadata> readVersion(
            final String bucket,
            final String key,
            final String versionId) {
        final Optional<ObjectMetadata> current = read(bucket, key);
        if (current.isEmpty()) return Optional.empty();
        final ObjectMetadata meta = current.get();

        // Check if the request is for the current version
        if (versionId == null || sameVersionId(versionId, meta.versionId())) {
            return current;
        }

        // Search historical versions
        if (meta.versions() == null) return Optional.empty();
        for (final ObjectMetadata.ObjectVersion v : meta.versions()) {
            if (sameVersionId(versionId, v.versionId())) {
                final ObjectMetadata versioned = new ObjectMetadata(
                        meta.key(), v.objectId(), v.size(), meta.contentType(),
                        v.etag(), v.createdAt(), v.createdAt(), meta.storageClass(),
                        null, meta.userMetadata(), meta.tags(), meta.aclCanned(),
                        meta.legalHold(), meta.retention(), v.versionId(),
                        meta.checksums(), meta.partsCount(), meta.contentHeaders());
                return Optional.of(versioned);
            }
        }
        return Optional.empty();
    }

    /**
     * Compares version ids the way S3 does: an object written while versioning
     * was disabled or suspended has the version id {@code "null"}, which this
     * server stores as a Java {@code null} on the current record and as the
     * literal string in version history.
     */
    public static boolean sameVersionId(final String requested, final String actual) {
        final String a = requested == null ? "null" : requested;
        final String b = actual == null ? "null" : actual;
        return a.equals(b);
    }

    /** Deletes the object metadata file. Silently succeeds if it doesn't exist. */
    public void delete(final String bucket, final String key) throws IOException {
        final Path target = layout.objectMetaFile(bucket, key);
        final var keyLock = objectLocks.lockFor(bucket + "/" + key).writeLock();
        final var indexLock = indexLocks.lockFor(bucket).readLock();
        keyLock.lock();
        indexLock.lock();
        try {
            Files.deleteIfExists(target);
            final var keys = liveKeys.get(bucket);
            if (keys != null) {
                keys.remove(key);
            }
        } finally {
            indexLock.unlock();
            keyLock.unlock();
        }
    }

    /** Returns {@code true} if the metadata file exists. */
    public boolean exists(final String bucket, final String key) {
        return Files.exists(layout.objectMetaFile(bucket, key));
    }

    /**
     * Lists objects in the bucket, applying prefix filtering, delimiter grouping,
     * and pagination (marker or continuation-token based).
     *
     * <p>The first listing scans the bucket to build a sorted index of live
     * keys. Later listings seek to the prefix or marker and read metadata only
     * for the matching objects needed to fill the page and detect truncation.
     */
    public ListPage list(
            final String bucket,
            final String prefix,
            final String delimiter,
            final int maxKeys,
            final String startAfterKey) throws IOException {

        final String keyPrefix = prefix == null ? "" : prefix;
        var keys = indexedLiveKeys(bucket);
        if (startAfterKey != null && !startAfterKey.isEmpty() && startAfterKey.compareTo(keyPrefix) >= 0) {
            keys = keys.tailSet(startAfterKey, false);
        } else if (!keyPrefix.isEmpty()) {
            keys = keys.tailSet(keyPrefix, true);
        }

        final int limit = maxKeys > 0 ? Math.min(maxKeys, DEFAULT_MAX_KEYS) : DEFAULT_MAX_KEYS;
        final var objects = new ArrayList<ObjectMetadata>();
        final var commonPrefixes = new TreeSet<String>();
        boolean truncated = false;
        String nextKey = null;

        for (final String key : keys) {
            if (!key.startsWith(keyPrefix)) {
                break;
            }

            if (delimiter != null && !delimiter.isEmpty()) {
                final int delimIdx = key.indexOf(delimiter, keyPrefix.length());
                if (delimIdx >= 0) {
                    commonPrefixes.add(key.substring(0, delimIdx + delimiter.length()));
                    continue;
                }
            }

            final var meta = read(bucket, key);
            if (meta.isEmpty() || meta.get().isDeleteMarker()) {
                continue;
            }
            if (objects.size() >= limit) {
                truncated = true;
                break;
            }
            objects.add(meta.get());
        }

        if (truncated && !objects.isEmpty()) {
            nextKey = objects.get(objects.size() - 1).key();
        }

        return new ListPage(objects, new ArrayList<>(commonPrefixes), truncated, nextKey);
    }

    private NavigableSet<String> indexedLiveKeys(final String bucket) throws IOException {
        final var cached = liveKeys.get(bucket);
        if (cached != null) {
            return cached;
        }

        // Block metadata mutations while loading so the scan cannot lose a
        // concurrent write or delete. Warm listings never take this lock.
        final var lock = indexLocks.lockFor(bucket).writeLock();
        lock.lock();
        try {
            final var existing = liveKeys.get(bucket);
            if (existing != null) {
                return existing;
            }
            final Path objectsDir = layout.bucketObjectsMetaDir(bucket);
            final var keys = new ConcurrentSkipListSet<String>();
            if (Files.exists(objectsDir)) {
                try (DirectoryStream<Path> ds = Files.newDirectoryStream(objectsDir, "*.yaml")) {
                    for (final Path path : ds) {
                        try {
                            final ObjectMetadata meta = yaml.readValue(path.toFile(), ObjectMetadata.class);
                            if (meta != null && meta.key() != null && !meta.isDeleteMarker()) {
                                keys.add(meta.key());
                            }
                        } catch (final IOException ex) {
                            LOG.warn("Skipping unreadable object metadata '{}': {}", path, ex.getMessage());
                        }
                    }
                }
            }
            liveKeys.put(bucket, keys);
            return keys;
        } finally {
            lock.unlock();
        }
    }

    /** Result of a paginated object listing. */
    public record ListPage(
            List<ObjectMetadata> objects,
            List<String> commonPrefixes,
            boolean truncated,
            String nextKey) {}

    public record VersionEntry(
            String key,
            String versionId,
            String etag,
            long size,
            boolean deleteMarker,
            boolean isLatest,
            Instant lastModified,
            String storageClass) {}

    public record ListVersionsPage(
            List<VersionEntry> versions,
            List<String> commonPrefixes,
            boolean truncated,
            String nextKeyMarker,
            String nextVersionIdMarker) {}

    /**
     * Lists all versions of all objects in a bucket.  The current metadata is
     * the "latest" version; historical entries in {@link ObjectMetadata#versions()}
     * are emitted as older versions.
     */
    public ListVersionsPage listVersions(
            final String bucket,
            final String prefix,
            final String delimiter,
            final int maxKeys,
            final String keyMarker,
            final String versionIdMarker) throws IOException {

        final Path objectsDir = layout.bucketObjectsMetaDir(bucket);
        final var all = new ArrayList<ObjectMetadata>();

        if (Files.exists(objectsDir)) {
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(objectsDir, "*.yaml")) {
                for (final Path p : ds) {
                    try {
                        all.add(yaml.readValue(p.toFile(), ObjectMetadata.class));
                    } catch (final IOException ex) {
                        LOG.warn("Skipping unreadable object metadata '{}': {}", p, ex.getMessage());
                    }
                }
            }
        }

        all.sort(Comparator.comparing(ObjectMetadata::key));

        final int limit = maxKeys > 0 ? Math.min(maxKeys, DEFAULT_MAX_KEYS) : DEFAULT_MAX_KEYS;
        final var versions = new ArrayList<VersionEntry>();
        final var commonPrefixes = new java.util.TreeSet<String>();
        boolean truncated = false;
        String nextKeyMarkerResult = null;
        String nextVersionIdResult = null;

        outer:
        for (final ObjectMetadata meta : all) {
            final String key = meta.key();

            if (keyMarker != null && !keyMarker.isEmpty() && key.compareTo(keyMarker) < 0) {
                continue;
            }
            if (keyMarker != null && key.equals(keyMarker)
                    && (versionIdMarker == null || versionIdMarker.isEmpty())) {
                continue;
            }
            if (prefix != null && !prefix.isEmpty() && !key.startsWith(prefix)) {
                continue;
            }

            if (delimiter != null && !delimiter.isEmpty()) {
                final String afterPrefix = prefix != null ? key.substring(prefix.length()) : key;
                final int delimIdx = afterPrefix.indexOf(delimiter);
                if (delimIdx >= 0) {
                    commonPrefixes.add((prefix != null ? prefix : "")
                            + afterPrefix.substring(0, delimIdx + delimiter.length()));
                    continue;
                }
            }

            final boolean isMarker = meta.objectId() == null || meta.objectId().isEmpty();
            final var entries = new ArrayList<VersionEntry>();
            entries.add(new VersionEntry(key, meta.versionId(),
                    isMarker ? "" : meta.etag(),
                    isMarker ? 0 : meta.size(),
                    isMarker, true, meta.lastModified(),
                    meta.storageClass() != null ? meta.storageClass() : "STANDARD"));

            // Historical versions (oldest first within the same key)
            if (meta.versions() != null) {
                final var hist = new ArrayList<>(meta.versions());
                hist.sort(Comparator.comparing(ObjectMetadata.ObjectVersion::createdAt).reversed());
                for (final ObjectMetadata.ObjectVersion v : hist) {
                    entries.add(new VersionEntry(key, v.versionId(), v.etag(), v.size(),
                            v.deleteMarker(), false, v.createdAt(), "STANDARD"));
                }
            }

            boolean resumeAfterMarker = key.equals(keyMarker);
            for (final VersionEntry entry : entries) {
                if (resumeAfterMarker) {
                    // ListObjectVersions uses the key/version pair as one cursor.  Do not
                    // skip this key wholesale: later versions of the same key must remain
                    // reachable when a page ended in the middle of its version history.
                    if (!sameVersionId(versionIdMarker, entry.versionId())) {
                        continue;
                    }
                    resumeAfterMarker = false;
                    continue;
                }
                if (versions.size() >= limit) {
                    truncated = true;
                    break outer;
                }
                versions.add(entry);
            }
        }

        if (truncated && !versions.isEmpty()) {
            final VersionEntry last = versions.get(versions.size() - 1);
            nextKeyMarkerResult = last.key();
            nextVersionIdResult = last.versionId();
        }

        return new ListVersionsPage(versions, new ArrayList<>(commonPrefixes),
                truncated, nextKeyMarkerResult, nextVersionIdResult);
    }
}
