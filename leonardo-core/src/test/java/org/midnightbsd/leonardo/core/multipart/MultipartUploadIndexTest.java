/*
 * Copyright 2026 The Leonardo Authors.
 * Licensed under the Apache License, Version 2.0.
 * SPDX-License-Identifier: Apache-2.0
 */
package org.midnightbsd.leonardo.core.multipart;

import org.junit.jupiter.api.Test;

import java.nio.file.attribute.FileTime;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

final class MultipartUploadIndexTest {

    @Test
    void bucketInvalidationDropsCachedAndBuildingListingsWithTheSameDirectoryIdentity() {
        final var index = new MultipartUploadIndex();
        final var directory = new MultipartUploadIndex.DirectoryId("inode", FileTime.from(Instant.EPOCH));
        final var upload = new MultipartUploadStore.UploadSummary("key", "upload", "owner", Instant.EPOCH);
        final var cached = index.start("bucket", directory);
        cached.add(upload);
        index.finish(cached, true, directory);
        assertThat(index.get("bucket", directory)).containsEntry(upload.cursor(), upload);

        index.invalidate("bucket");
        assertThat(index.get("bucket", directory)).isNull();

        final var scanning = index.start("bucket", directory);
        scanning.add(upload);
        index.invalidate("bucket");
        index.finish(scanning, true, directory);
        assertThat(index.get("bucket", directory)).isNull();
    }
}
