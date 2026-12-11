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
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.midnightbsd.leonardo.storage.AtomicFileWriter;
import org.midnightbsd.leonardo.storage.layout.StorageLayout;
import org.midnightbsd.leonardo.storage.lock.StripedLockManager;
import org.midnightbsd.leonardo.yaml.YamlMappers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.NavigableSet;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.Consumer;

import static org.midnightbsd.leonardo.core.object.ObjectKeyIndex.KeyState.DELETED;
import static org.midnightbsd.leonardo.core.object.ObjectKeyIndex.KeyState.DELETE_MARKER;
import static org.midnightbsd.leonardo.core.object.ObjectKeyIndex.KeyState.LIVE;

/**
 * Reads and writes per-object YAML metadata files under
 * {@code <base_dir>/buckets/<bucket>/_meta/objects/<sha256-of-key>.yaml}.
 */
@Singleton
public final class ObjectMetadataStore {

    private static final Logger LOG = LoggerFactory.getLogger(ObjectMetadataStore.class);
    private static final int DEFAULT_MAX_KEYS = 1000;

    private final StorageLayout layout;
    private final AtomicFileWriter writer;
    private final ObjectMapper yaml = YamlMappers.get();
    private final StripedLockManager objectLocks = new StripedLockManager();
    private final ObjectKeyIndex keyIndex;

    @Inject
    public ObjectMetadataStore(
            final StorageLayout layout,
            final AtomicFileWriter writer) {
        this(layout, writer, new ObjectKeyIndex());
    }

    ObjectMetadataStore(final StorageLayout layout, final AtomicFileWriter writer, final ObjectKeyIndex keyIndex) {
        this.layout = layout;
        this.writer = writer;
        this.keyIndex = keyIndex;
    }

    /** Shared with callers that hold the key lock across read-modify-write operations. */
    StripedLockManager objectLocks() {
        return objectLocks;
    }

    /** Writes (or overwrites) the object metadata YAML atomically. */
    public void write(final String bucket, final ObjectMetadata meta) throws IOException {
        final Path target = layout.objectMetaFile(bucket, meta.key());
        final var keyLock = objectLocks.lockFor(bucket + "/" + meta.key()).writeLock();
        keyLock.lock();
        try {
            writer.write(target, out -> {
                try {
                    yaml.writeValue(out, meta);
                } catch (final IOException ex) {
                    throw new UncheckedIOException(ex);
                }
            });
            keyIndex.update(bucket, meta.key(), meta.isDeleteMarker() ? DELETE_MARKER : LIVE);
        } finally {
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
        keyLock.lock();
        try {
            if (Files.deleteIfExists(target)) {
                keyIndex.update(bucket, key, DELETED);
            }
        } finally {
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
     * <p>Once a bucket is indexed, listings seek to the prefix or marker and
     * load YAML only for objects selected for the page. A scan retains at most
     * one page plus one lookahead entry independently of the index budget.
     */
    public ListPage list(
            final String bucket,
            final String prefix,
            final String delimiter,
            final int maxKeys,
            final String startAfterKey) throws IOException {

        final int limit = maxKeys > 0 ? Math.min(maxKeys, DEFAULT_MAX_KEYS) : DEFAULT_MAX_KEYS;
        final var selected = new ListingKeys(prefix == null ? "" : prefix, delimiter, startAfterKey, limit);
        selectListingKeys(bucket, selected);

        final boolean truncated = selected.hasLookahead();
        if (truncated) {
            selected.entries.pollLastEntry();
        }
        final var objects = new ArrayList<ObjectMetadata>();
        final var commonPrefixes = new ArrayList<String>();
        for (final var entry : selected.entries.entrySet()) {
            final String key = entry.getKey();
            if (entry.getValue()) {
                commonPrefixes.add(key);
            } else {
                final var meta = readListingMetadata(layout.objectMetaFile(bucket, key));
                if (meta != null && key.equals(meta.key()) && !meta.isDeleteMarker()) {
                    objects.add(meta);
                }
            }
        }
        return new ListPage(objects, commonPrefixes, truncated, truncated ? selected.entries.lastKey() : null);
    }

    private void selectListingKeys(final String bucket, final ListingKeys selected) throws IOException {
        final var keys = keyIndex.get(bucket, false);
        if (keys == null) {
            scanListingMetadata(bucket, false, meta -> {
                if (!meta.isDeleteMarker() && meta.key().startsWith(selected.prefix)) {
                    selected.add(meta.key());
                }
            });
            return;
        }

        for (final String key : seekKeys(keys, selected.prefix, selected.marker, false)) {
            if (!key.startsWith(selected.prefix)) {
                break;
            }
            selected.add(key);
            if (selected.hasLookahead()) {
                break;
            }
        }
    }

    private static NavigableSet<String> seekKeys(final NavigableSet<String> keys, final String prefix,
                                                 final String marker, final boolean includeMarker) {
        if (marker != null && !marker.isEmpty() && marker.compareTo(prefix) >= 0) {
            return keys.tailSet(marker, includeMarker);
        }
        return prefix.isEmpty() ? keys : keys.tailSet(prefix, true);
    }

    private void scanListingMetadata(final String bucket, final boolean versionListing,
                                     final Consumer<ObjectMetadata> visit) throws IOException {
        final Path objectsDir = layout.bucketObjectsMetaDir(bucket);
        final var build = keyIndex.start(bucket, versionListing);
        try {
            boolean complete = true;
            try (DirectoryStream<Path> paths = Files.newDirectoryStream(objectsDir, "*.yaml")) {
                for (final Path path : paths) {
                    final var meta = versionListing ? readVersionListingMetadata(path) : readListingMetadata(path);
                    if (meta == null) {
                        // A missing or unreadable file must not be omitted from a published index.
                        complete = false;
                    } else {
                        if (build != null) {
                            build.add(meta.key(), meta.isDeleteMarker() ? DELETE_MARKER : LIVE);
                        }
                        visit.accept(meta);
                    }
                }
            } catch (final NoSuchFileException ex) {
                // A missing directory has no entries to return. Retry on the next listing.
                return;
            } catch (final DirectoryIteratorException ex) {
                throw ex.getCause();
            }
            if (complete && build != null) {
                keyIndex.publish(build);
            }
        } finally {
            keyIndex.finish(build);
        }
    }

    private ObjectMetadata readListingMetadata(final Path path) throws IOException {
        try (var input = Files.newInputStream(path)) {
            final ObjectMetadata meta = yaml.readValue(input, ObjectMetadata.class);
            if (meta == null || meta.key() == null) {
                throw new IOException("Missing key in object metadata: " + path);
            }
            return meta;
        } catch (final NoSuchFileException ex) {
            return null;
        }
    }

    private ObjectMetadata readVersionListingMetadata(final Path path) {
        try {
            return readListingMetadata(path);
        } catch (final IOException ex) {
            LOG.warn("Skipping unreadable object metadata '{}': {}", path, ex.getMessage());
            return null;
        }
    }

    private static int delimiterPosition(final String key, final String prefix, final String delimiter) {
        return delimiter == null || delimiter.isEmpty() ? -1 : key.indexOf(delimiter, prefix.length());
    }

    /** Keeps the smallest page of distinct keys or common prefixes, plus one for truncation. */
    private record ListingKeys(String prefix, String delimiter, String marker, int limit,
                               TreeMap<String, Boolean> entries) {
        private ListingKeys(final String prefix, final String delimiter, final String marker, final int limit) {
            this(prefix, delimiter, marker, limit, new TreeMap<>());
        }

        private boolean hasLookahead() {
            return entries.size() > limit;
        }

        private void add(final String key) {
            final int end = delimiterPosition(key, prefix, delimiter);
            final String name = end < 0 ? key : key.substring(0, end + delimiter.length());
            if (marker != null && !marker.isEmpty() && name.compareTo(marker) <= 0) {
                return;
            }
            entries.put(name, end >= 0);
            if (entries.size() > limit + 1) {
                entries.pollLastEntry();
            }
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

    /** Lists object versions and delete markers, loading history only for keys in the requested range. */
    public ListVersionsPage listVersions(
            final String bucket,
            final String prefix,
            final String delimiter,
            final int maxKeys,
            final String keyMarker,
            final String versionIdMarker) throws IOException {

        final int limit = maxKeys > 0 ? Math.min(maxKeys, DEFAULT_MAX_KEYS) : DEFAULT_MAX_KEYS;
        final var page = new VersionPageBuilder(prefix, delimiter, keyMarker, versionIdMarker, limit);
        final var keys = keyIndex.get(bucket, true);
        if (keys == null) {
            // Select rows directly from the scan. Only healthy entries take up
            // space in the bounded page, and their metadata is read once.
            scanListingMetadata(bucket, true, meta -> {
                final var candidate = page.candidate(meta.key());
                if (candidate != null) {
                    page.add(meta, candidate);
                }
            });
        } else {
            for (final String key : seekKeys(keys, page.prefix, keyMarker, page.versionMarker != null)) {
                if (!key.startsWith(page.prefix)) {
                    break;
                }
                final var candidate = page.candidate(key);
                if (candidate != null) {
                    final var meta = readVersionListingMetadata(layout.objectMetaFile(bucket, key));
                    if (meta != null && key.equals(meta.key())) {
                        page.add(meta, candidate);
                        if (page.hasLookahead()) {
                            break;
                        }
                    }
                }
            }
        }
        return page.toPage();
    }

    private record VersionPosition(String key, int offset) implements Comparable<VersionPosition> {
        @Override
        public int compareTo(final VersionPosition other) {
            final int byKey = key.compareTo(other.key);
            return byKey == 0 ? Integer.compare(offset, other.offset) : byKey;
        }
    }

    private record VersionCandidate(VersionPosition position, boolean commonPrefix) {}

    private static final class VersionPageBuilder {
        private final String prefix;
        private final String delimiter;
        private final String marker;
        private final String versionMarker;
        private final int limit;
        // A null value represents a common prefix. Keep at most limit + 1 rows.
        private final TreeMap<VersionPosition, VersionEntry> entries = new TreeMap<>();

        private VersionPageBuilder(final String prefix, final String delimiter, final String marker,
                                   final String versionMarker, final int limit) {
            this.prefix = prefix == null ? "" : prefix;
            this.delimiter = delimiter;
            this.marker = marker == null ? "" : marker;
            this.versionMarker = versionMarker == null || versionMarker.isEmpty() ? null : versionMarker;
            this.limit = limit;
        }

        private VersionCandidate candidate(final String key) {
            if (!key.startsWith(prefix)) {
                return null;
            }
            final int end = delimiterPosition(key, prefix, delimiter);
            final String name = end < 0 ? key : key.substring(0, end + delimiter.length());
            final int comparedToMarker = marker.isEmpty() ? 1 : name.compareTo(marker);
            if (comparedToMarker < 0 || (comparedToMarker == 0 && (end >= 0 || versionMarker == null))) {
                return null;
            }
            final var position = new VersionPosition(name, 0);
            if (!canAdd(position) || entries.containsKey(position)) {
                return null;
            }
            return new VersionCandidate(position, end >= 0);
        }

        private void add(final ObjectMetadata meta, final VersionCandidate candidate) {
            if (candidate.commonPrefix()) {
                addEntry(candidate.position(), null);
                return;
            }

            final String key = meta.key();
            final boolean resumeKey = key.equals(marker) && !marker.isEmpty();
            if (!resumeKey) {
                final boolean deleteMarker = meta.isDeleteMarker();
                addEntry(candidate.position(), new VersionEntry(key, meta.versionId(),
                        deleteMarker ? "" : meta.etag(), deleteMarker ? 0 : meta.size(), deleteMarker, true,
                        meta.lastModified(), meta.storageClass() != null ? meta.storageClass() : "STANDARD"));
            }

            if (meta.versions() == null || meta.versions().isEmpty()) {
                return;
            }
            final var history = new ArrayList<>(meta.versions());
            history.sort(Comparator.comparing(ObjectMetadata.ObjectVersion::createdAt).reversed());
            boolean seekingMarker = resumeKey && !sameVersionId(versionMarker, meta.versionId());
            for (int i = 0; i < history.size(); i++) {
                final var position = new VersionPosition(key, i + 1);
                if (!canAdd(position)) {
                    break;
                }
                final var version = history.get(i);
                if (seekingMarker) {
                    seekingMarker = !sameVersionId(versionMarker, version.versionId());
                } else {
                    addEntry(position, new VersionEntry(key, version.versionId(), version.etag(), version.size(),
                            version.deleteMarker(), false, version.createdAt(), "STANDARD"));
                }
            }
        }

        private boolean canAdd(final VersionPosition position) {
            return !hasLookahead() || position.compareTo(entries.lastKey()) < 0;
        }

        private boolean hasLookahead() {
            return entries.size() > limit;
        }

        private void addEntry(final VersionPosition position, final VersionEntry version) {
            entries.put(position, version);
            if (entries.size() > limit + 1) {
                entries.pollLastEntry();
            }
        }

        private ListVersionsPage toPage() {
            final boolean truncated = hasLookahead();
            String keyMarker = null;
            String versionIdMarker = null;
            if (truncated) {
                entries.pollLastEntry();
                keyMarker = entries.lastKey().key();
                final VersionEntry lastVersion = entries.lastEntry().getValue();
                if (lastVersion != null) {
                    versionIdMarker = lastVersion.versionId() == null ? "null" : lastVersion.versionId();
                }
            }
            final var versions = new ArrayList<VersionEntry>();
            final var commonPrefixes = new ArrayList<String>();
            for (final var entry : entries.entrySet()) {
                if (entry.getValue() == null) {
                    commonPrefixes.add(entry.getKey().key());
                } else {
                    versions.add(entry.getValue());
                }
            }
            return new ListVersionsPage(versions, commonPrefixes, truncated,
                    keyMarker, versionIdMarker);
        }
    }
}
