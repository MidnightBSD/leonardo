/*
 * Copyright 2026 The Leonardo Authors.
 * Licensed under the Apache License, Version 2.0.
 * SPDX-License-Identifier: Apache-2.0
 */
package org.midnightbsd.leonardo.core.multipart;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.midnightbsd.leonardo.core.S3Exception;
import org.midnightbsd.leonardo.core.bucket.BucketMetadataStore;
import org.midnightbsd.leonardo.core.bucket.BucketService;
import org.midnightbsd.leonardo.core.object.ObjectMetadataStore;
import org.midnightbsd.leonardo.core.object.ObjectPublisher;
import org.midnightbsd.leonardo.storage.AtomicFileWriter;
import org.midnightbsd.leonardo.storage.ObjectPayloadStore;
import org.midnightbsd.leonardo.storage.PartStore;
import org.midnightbsd.leonardo.storage.layout.StorageLayout;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

final class MultipartPartStorageTest {

    @TempDir
    Path tempDir;

    private StorageLayout layout;
    private MultipartService service;
    private MultipartUploadStore uploads;
    private BucketService bucketService;
    private PartStore parts;
    private ObjectPayloadStore payloads;

    @BeforeEach
    void setUp() throws IOException {
        layout = new StorageLayout(tempDir);
        final var writer = new AtomicFileWriter(false);
        final var buckets = new BucketMetadataStore(layout, writer);
        uploads = new MultipartUploadStore(layout, writer);
        bucketService = new BucketService(buckets, layout, uploads, "us-east-1");
        bucketService.createBucket("bucket", "owner", null, false);
        final var objects = new ObjectMetadataStore(layout, writer);
        parts = new PartStore(layout, writer);
        payloads = new ObjectPayloadStore(layout, writer);
        service = new MultipartService(uploads, parts, payloads, objects, buckets,
                new ObjectPublisher(objects, buckets, payloads), 1);
    }

    @Test
    void pagesAndCompletesLegacyPartsAlongsideReplacements() throws Exception {
        final String id = service.createMultipartUpload("bucket", "key", "owner", null, null, null);
        final var upload = uploads.read("bucket", id).orElseThrow();
        final String firstEtag = parts.write(id, 1, "first".getBytes(StandardCharsets.UTF_8));
        final String oldEtag = parts.write(id, 2, "old".getBytes(StandardCharsets.UTF_8));
        final var legacy = List.of(
                new MultipartUpload.PartInfo(1, firstEtag, 5, Instant.now()),
                new MultipartUpload.PartInfo(2, oldEtag, 3, Instant.now()));
        uploads.write(new MultipartUpload(id, "bucket", "key", upload.objectId(), "owner",
                upload.contentType(), upload.initiated(), null, null, legacy, null, null));
        final Path manifest = layout.multipartUploadMetaFile("bucket", id);
        final byte[] before = Files.readAllBytes(manifest);

        service.uploadPart("bucket", "key", id, 2, "temporary".getBytes(StandardCharsets.UTF_8));
        final String secondEtag = service.uploadPart("bucket", "key", id, 2,
                "replace".getBytes(StandardCharsets.UTF_8));
        final String lastEtag = service.uploadPart("bucket", "key", id, 9,
                "last".getBytes(StandardCharsets.UTF_8));
        assertThat(Files.readAllBytes(manifest)).isEqualTo(before);
        try (var paths = Files.list(layout.multipartUploadPartsDir(id))) {
            assertThat(paths.filter(path -> path.getFileName().toString().startsWith("payload-")).count())
                    .isEqualTo(2);
        }

        final var first = service.listParts("bucket", "key", id, 0, 1);
        assertThat(first.parts()).extracting(MultipartUpload.PartInfo::partNumber).containsExactly(1);
        assertThat(first.nextPartNumberMarker()).isEqualTo(1);
        final var second = service.listParts("bucket", "key", id, first.nextPartNumberMarker(), 1);
        assertThat(second.parts()).extracting(MultipartUpload.PartInfo::etag).containsExactly(secondEtag);
        assertThat(second.nextPartNumberMarker()).isEqualTo(2);
        final var last = service.listParts("bucket", "key", id, second.nextPartNumberMarker(), 1);
        assertThat(last.parts()).extracting(MultipartUpload.PartInfo::partNumber).containsExactly(9);
        assertThat(last.truncated()).isFalse();

        service.completeMultipartUpload("bucket", "key", id, List.of(
                new MultipartService.PartRef(1, firstEtag),
                new MultipartService.PartRef(2, secondEtag),
                new MultipartService.PartRef(9, lastEtag)));
        assertThat(new String(payloads.read("bucket", upload.objectId()), StandardCharsets.UTF_8))
                .isEqualTo("firstreplacelast");
        assertThat(layout.multipartUploadPartsDir(id)).doesNotExist();
    }

    @Test
    void abortDuringTransferLeavesNoPublishedOrStagedPart() throws Exception {
        final String id = service.createMultipartUpload("bucket", "key", "owner", null, null, null);
        final InputStream data = new InputStream() {
            private boolean sent;

            @Override
            public int read() throws IOException {
                if (sent) {
                    return -1;
                }
                sent = true;
                service.abortMultipartUpload("bucket", "key", id);
                return 'x';
            }
        };

        assertThatThrownBy(() -> service.uploadPart("bucket", "key", id, 1, data))
                .isInstanceOfSatisfying(S3Exception.class, ex -> assertThat(ex.getCode()).isEqualTo("NoSuchUpload"));
        assertThat(layout.multipartUploadPartsDir(id)).doesNotExist();
        try (var paths = Files.list(layout.multipartTmpDir())) {
            assertThat(paths).isEmpty();
        }
    }

    @Test
    void uploadListingTracksCreatesAndAbortsAndDropsARecreatedBucketsEntries() throws Exception {
        final String first = service.createMultipartUpload("bucket", "one", "owner", null, null, null);
        assertThat(service.listMultipartUploads("bucket", null, null, null, null, 10).uploads())
                .extracting(MultipartUploadStore.UploadSummary::uploadId).containsExactly(first);

        final String second = service.createMultipartUpload("bucket", "two", "owner", null, null, null);
        service.abortMultipartUpload("bucket", "one", first);
        assertThat(service.listMultipartUploads("bucket", null, null, null, null, 10).uploads())
                .extracting(MultipartUploadStore.UploadSummary::uploadId).containsExactly(second);

        bucketService.deleteBucket("bucket");
        bucketService.createBucket("bucket", "new-owner", null, false);
        assertThat(service.listMultipartUploads("bucket", null, null, null, null, 10).uploads()).isEmpty();
    }
}
