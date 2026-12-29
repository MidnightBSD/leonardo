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
package org.midnightbsd.leonardo.core.multipart;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import jakarta.inject.Singleton;
import org.midnightbsd.leonardo.storage.AtomicFileWriter;
import org.midnightbsd.leonardo.storage.layout.StorageLayout;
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
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.BitSet;
import java.util.Locale;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Reads and writes in-progress multipart upload state as YAML files under
 * {@code <base_dir>/buckets/<bucket>/_meta/uploads/<upload-id>.yaml}.
 */
@Singleton
public final class MultipartUploadStore {

    private static final Logger LOG = LoggerFactory.getLogger(MultipartUploadStore.class);
    private static final Pattern PART_METADATA_NAME = Pattern.compile("part-([0-9]{5})\\.yaml");

    private final StorageLayout layout;
    private final AtomicFileWriter writer;
    private final ObjectMapper yaml = YamlMappers.get();
    private final ObjectReader summaryReader = yaml.readerFor(UploadSummary.class)
            .without(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    private final MultipartUploadIndex index = new MultipartUploadIndex();

    public MultipartUploadStore(
            final StorageLayout layout,
            final AtomicFileWriter writer) {
        this.layout = layout;
        this.writer = writer;
    }

    /** Writes (or overwrites) the upload state YAML atomically. */
    public void write(final MultipartUpload upload) throws IOException {
        final var before = directoryId(upload.bucket());
        writeYaml(layout.multipartUploadMetaFile(upload.bucket(), upload.uploadId()), upload);
        index.update(upload.bucket(), before, directoryId(upload.bucket()), summary(upload), true);
    }

    /** The part record is the commit point for a new or replacement payload. */
    record StoredPart(MultipartUpload.PartInfo info, UUID payloadId) {}

    void writePart(final String uploadId, final StoredPart part) throws IOException {
        writeYaml(partMetadataPath(uploadId, part.info().partNumber()), part);
    }

    Optional<StoredPart> readPart(final String uploadId, final int partNumber) throws IOException {
        final Path path = partMetadataPath(uploadId, partNumber);
        try (var input = Files.newInputStream(path)) {
            final StoredPart part = yaml.readValue(input, StoredPart.class);
            if (part == null || part.info() == null || part.info().partNumber() != partNumber || part.payloadId() == null) {
                throw new IOException("Invalid metadata for multipart part " + partNumber);
            }
            return Optional.of(part);
        } catch (final NoSuchFileException ex) {
            return Optional.empty();
        }
    }

    /** Reads filenames only. Callers deserialize the records needed for their page. */
    BitSet partNumbers(final String uploadId) throws IOException {
        final var numbers = new BitSet();
        try (DirectoryStream<Path> paths = Files.newDirectoryStream(layout.multipartUploadPartsDir(uploadId), "part-*.yaml")) {
            for (final Path path : paths) {
                final var match = PART_METADATA_NAME.matcher(path.getFileName().toString());
                if (match.matches()) {
                    numbers.set(Integer.parseInt(match.group(1)));
                }
            }
        } catch (final NoSuchFileException ex) {
            // A new upload has no part directory until its first part commits.
        }
        return numbers;
    }

    private Path partMetadataPath(final String uploadId, final int partNumber) {
        return layout.multipartUploadPartsDir(uploadId).resolve(String.format(Locale.ROOT, "part-%05d.yaml", partNumber));
    }

    private void writeYaml(final Path target, final Object value) throws IOException {
        writer.write(target, out -> {
            try {
                yaml.writeValue(out, value);
            } catch (final IOException ex) {
                throw new UncheckedIOException(ex);
            }
        });
    }

    /** Reads upload state. Returns empty if the YAML does not exist. */
    public Optional<MultipartUpload> read(final String bucket, final String uploadId) {
        final Path path = layout.multipartUploadMetaFile(bucket, uploadId);
        try (var input = Files.newInputStream(path)) {
            return Optional.of(yaml.readValue(input, MultipartUpload.class));
        } catch (final NoSuchFileException ex) {
            return Optional.empty();
        } catch (final IOException ex) {
            LOG.warn("Failed to read upload metadata '{}/{}': {}", bucket, uploadId, ex.getMessage());
            return Optional.empty();
        }
    }

    /** Returns {@code true} if the upload state file exists. */
    public boolean exists(final String bucket, final String uploadId) {
        return Files.exists(layout.multipartUploadMetaFile(bucket, uploadId));
    }

    /** Deletes the upload state YAML. Silently succeeds if it does not exist. */
    void delete(final MultipartUpload upload) throws IOException {
        final String bucket = upload.bucket();
        final var before = directoryId(bucket);
        Files.deleteIfExists(layout.multipartUploadMetaFile(bucket, upload.uploadId()));
        index.update(bucket, before, directoryId(bucket), summary(upload), false);
    }

    /** Only the fields required by the bucket's upload listing. */
    public record UploadSummary(String key, String uploadId, String owner, Instant initiated) {
        MultipartUploadIndex.Cursor cursor() {
            return new MultipartUploadIndex.Cursor(key, uploadId);
        }
    }

    private static UploadSummary summary(final MultipartUpload upload) {
        return new UploadSummary(upload.key(), upload.uploadId(), upload.owner(), upload.initiated());
    }

    NavigableMap<MultipartUploadIndex.Cursor, UploadSummary> indexedUploads(final String bucket) {
        return index.get(bucket, directoryId(bucket));
    }

    /** Clears listings when a bucket changes, even if its directory identity is reused. */
    public void invalidateListing(final String bucket) {
        index.invalidate(bucket);
    }

    /** Visits lightweight records and warms the cache when a scan completes without concurrent mutations. */
    void scanUploads(final String bucket, final Consumer<UploadSummary> visit) throws IOException {
        final Path uploadsDir = layout.bucketUploadsMetaDir(bucket);
        final var build = index.start(bucket, directoryId(bucket));
        boolean complete = false;
        try {
            boolean skipped = false;
            try (DirectoryStream<Path> paths = Files.newDirectoryStream(uploadsDir, "*.yaml")) {
                for (final Path path : paths) {
                    final var upload = readSummary(path);
                    if (upload == null) {
                        skipped = true;
                        continue;
                    }
                    if (build != null) {
                        build.add(upload);
                    }
                    visit.accept(upload);
                }
            } catch (final NoSuchFileException ex) {
                return;
            } catch (final DirectoryIteratorException ex) {
                throw ex.getCause();
            }
            complete = !skipped;
        } finally {
            if (build != null) {
                index.finish(build, complete, directoryId(bucket));
            }
        }
    }

    private UploadSummary readSummary(final Path path) {
        try (var input = Files.newInputStream(path)) {
            final UploadSummary upload = summaryReader.readValue(input);
            if (upload == null || upload.key() == null || upload.initiated() == null
                    || !MultipartService.isWellFormedUploadId(upload.uploadId())
                    || !path.getFileName().toString().equals(upload.uploadId() + ".yaml")) {
                throw new IOException("Invalid upload listing metadata");
            }
            return upload;
        } catch (final NoSuchFileException ex) {
            return null;
        } catch (final IOException ex) {
            LOG.warn("Skipping unreadable upload metadata '{}': {}", path, ex.getMessage());
            return null;
        }
    }

    private MultipartUploadIndex.DirectoryId directoryId(final String bucket) {
        try {
            final var attrs = Files.readAttributes(layout.bucketUploadsMetaDir(bucket), BasicFileAttributes.class);
            final Object fileKey = attrs.fileKey();
            return fileKey == null ? null : new MultipartUploadIndex.DirectoryId(fileKey, attrs.creationTime());
        } catch (final IOException ex) {
            return null;
        }
    }
}
