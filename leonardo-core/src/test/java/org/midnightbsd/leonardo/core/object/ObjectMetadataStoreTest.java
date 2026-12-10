/*
 * Copyright 2026 The Leonardo Authors.
 * Licensed under the Apache License, Version 2.0.
 * SPDX-License-Identifier: Apache-2.0
 */
package org.midnightbsd.leonardo.core.object;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.midnightbsd.leonardo.storage.AtomicFileWriter;
import org.midnightbsd.leonardo.storage.layout.StorageLayout;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

final class ObjectMetadataStoreTest {

    @TempDir
    Path tempDir;

    @Test
    void resumesVersionListingWithinTheSameKey() throws Exception {
        final ObjectMetadataStore store = new ObjectMetadataStore(
                new StorageLayout(tempDir), new AtomicFileWriter(true));
        final Instant now = Instant.parse("2026-08-19T00:00:00Z");
        store.write("bucket", new ObjectMetadata(
                "key", "current", 1, "text/plain", "current-etag", now, now, "STANDARD",
                List.of(
                        new ObjectMetadata.ObjectVersion("v2", "v2-data", 1,
                                "v2-etag", false, now.minusSeconds(1)),
                        new ObjectMetadata.ObjectVersion("v1", "v1-data", 1,
                                "v1-etag", false, now.minusSeconds(2))),
                null, null, "private", false, null, "v3", null, null, null));

        final ObjectMetadataStore.ListVersionsPage first =
                store.listVersions("bucket", null, null, 1, null, null);
        assertThat(first.versions()).extracting(ObjectMetadataStore.VersionEntry::versionId)
                .containsExactly("v3");
        assertThat(first.nextKeyMarker()).isEqualTo("key");
        assertThat(first.nextVersionIdMarker()).isEqualTo("v3");

        final ObjectMetadataStore.ListVersionsPage second = store.listVersions(
                "bucket", null, null, 10,
                first.nextKeyMarker(), first.nextVersionIdMarker());
        assertThat(second.versions()).extracting(ObjectMetadataStore.VersionEntry::versionId)
                .containsExactly("v2", "v1");
    }

    @Test
    void listHidesKeysWhoseCurrentVersionIsADeleteMarker() throws Exception {
        final ObjectMetadataStore store = new ObjectMetadataStore(
                new StorageLayout(tempDir), new AtomicFileWriter(false));
        final Instant now = Instant.parse("2026-10-31T00:00:00Z");
        store.write("bucket", new ObjectMetadata(
                "alive", "obj-1", 1, "text/plain", "\"e1\"", now, now, "STANDARD",
                List.of(), null, null, "private", false, null, "v1", null, null, null));
        // A delete marker has no payload: objectId is empty, history keeps the old version.
        store.write("bucket", new ObjectMetadata(
                "gone", "", 0, null, null, now, now, "STANDARD",
                List.of(new ObjectMetadata.ObjectVersion("v1", "obj-2", 1, "\"e2\"", false, now)),
                null, null, "private", false, null, "v2", null, null, null));

        final ObjectMetadataStore.ListPage page = store.list("bucket", null, null, 1000, null);
        assertThat(page.objects()).extracting(ObjectMetadata::key).containsExactly("alive");
        assertThat(page.truncated()).isFalse();

        // The hidden key still shows up as a delete marker in the version listing.
        final ObjectMetadataStore.ListVersionsPage versions =
                store.listVersions("bucket", null, null, 1000, null, null);
        assertThat(versions.versions())
                .filteredOn(ObjectMetadataStore.VersionEntry::deleteMarker)
                .extracting(ObjectMetadataStore.VersionEntry::key)
                .containsExactly("gone");
    }

    @Test
    void listsExistingKeysByPrefixAndMarker() throws Exception {
        final var layout = new StorageLayout(tempDir);
        final var writer = new AtomicFileWriter(false);
        final var original = new ObjectMetadataStore(layout, writer);
        for (final String key : List.of("a", "docs/report/part", "docs/report",
                "docs/report-old", "docs/result", "z")) {
            original.write("bucket", metadata(key, "payload", 1));
        }

        final var reopened = new ObjectMetadataStore(layout, writer);
        final var first = reopened.list("bucket", "docs/report", null, 1, "a");
        assertThat(first.objects()).extracting(ObjectMetadata::key).containsExactly("docs/report");
        assertThat(first.truncated()).isTrue();
        assertThat(first.nextKey()).isEqualTo("docs/report");

        final var second = reopened.list("bucket", "docs/report", null, 10, first.nextKey());
        assertThat(second.objects()).extracting(ObjectMetadata::key)
                .containsExactly("docs/report-old", "docs/report/part");
        assertThat(second.truncated()).isFalse();
        assertThat(reopened.list("bucket", "docs/report", null, 10, "z").objects()).isEmpty();

        final var grouped = reopened.list("bucket", "docs/", "/", 10, null);
        assertThat(grouped.objects()).extracting(ObjectMetadata::key)
                .containsExactly("docs/report", "docs/report-old", "docs/result");
        assertThat(grouped.commonPrefixes()).containsExactly("docs/report/");
    }

    @Test
    void keepsWarmListingsCurrentAfterWritesAndDeletes() throws Exception {
        final var store = new ObjectMetadataStore(new StorageLayout(tempDir), new AtomicFileWriter(false));
        assertThat(store.list("bucket", "docs/", null, 10, null).objects()).isEmpty();

        store.write("bucket", metadata("docs/report", "payload", 1));
        store.write("bucket", metadata("docs/report", "new-payload", 2));
        assertThat(store.list("bucket", "docs/", null, 10, null).objects())
                .extracting(ObjectMetadata::size).containsExactly(2L);
        assertThat(store.list("other-bucket", "docs/", null, 10, null).objects()).isEmpty();

        store.write("bucket", metadata("docs/report", "", 0));
        assertThat(store.list("bucket", null, "/", 10, null).commonPrefixes()).isEmpty();

        store.write("bucket", metadata("docs/report", "restored-payload", 1));
        assertThat(store.list("bucket", null, "/", 10, null).commonPrefixes()).containsExactly("docs/");

        store.delete("bucket", "docs/report");
        assertThat(store.list("bucket", "docs/", null, 10, null).objects()).isEmpty();
        assertThat(store.list("bucket", null, "/", 10, null).commonPrefixes()).isEmpty();
    }

    @Test
    void retriesTheIndexAfterAnUnreadableMetadataFile() throws Exception {
        final var layout = new StorageLayout(tempDir);
        final var index = new ObjectKeyIndex(1024);
        final var store = new ObjectMetadataStore(layout, new AtomicFileWriter(false), index);
        store.write("bucket", metadata("first", "payload", 1));
        Files.writeString(layout.objectMetaFile("bucket", "second"), "key: [");

        assertThatThrownBy(() -> store.list("bucket", null, null, 10, null)).isInstanceOf(IOException.class);
        assertThat(index.get("bucket")).isNull();

        store.write("bucket", metadata("second", "payload", 1));
        assertThat(store.list("bucket", null, null, 10, null).objects())
                .extracting(ObjectMetadata::key).containsExactly("first", "second");
        assertThat(index.get("bucket")).containsExactly("first", "second");
    }

    @Test
    void publishesChangesMadeDuringAnIndexBuild() throws Exception {
        final var index = new ObjectKeyIndex(2048);
        final var store = new ObjectMetadataStore(new StorageLayout(tempDir), new AtomicFileWriter(false), index);
        store.write("bucket", metadata("deleted", "payload", 1));
        store.write("bucket", metadata("hidden", "payload", 1));

        final var build = index.start("bucket");
        build.add("deleted");
        store.delete("bucket", "deleted");
        store.write("bucket", metadata("hidden", "", 0));
        build.add("hidden"); // a read that observed the old metadata before the write
        store.write("bucket", metadata("created", "payload", 1));
        index.publish(build);
        index.finish(build);

        assertThat(index.get("bucket")).containsExactly("created");
    }

    @Test
    void listsAnOversizedBucketWithoutCachingItsKeys() throws Exception {
        final var index = new ObjectKeyIndex(180);
        final var store = new ObjectMetadataStore(new StorageLayout(tempDir), new AtomicFileWriter(false), index);
        for (final String key : List.of("nested/a", "plain", "nested/b")) {
            store.write("bucket", metadata(key, "payload", 1));
        }

        final var first = store.list("bucket", null, "/", 1, null);
        assertThat(first.commonPrefixes()).containsExactly("nested/");
        assertThat(first.objects()).isEmpty();
        assertThat(first.nextKey()).isEqualTo("nested/");
        assertThat(first.truncated()).isTrue();
        assertThat(index.get("bucket")).isNull();

        final var second = store.list("bucket", null, "/", 1, first.nextKey());
        assertThat(second.commonPrefixes()).isEmpty();
        assertThat(second.objects()).extracting(ObjectMetadata::key).containsExactly("plain");
        assertThat(second.truncated()).isFalse();
    }

    @Test
    void capsTheCombinedWeightOfCachedBuckets() throws Exception {
        final var index = new ObjectKeyIndex(260);
        final var store = new ObjectMetadataStore(new StorageLayout(tempDir), new AtomicFileWriter(false), index);
        for (final String bucket : List.of("first", "second")) {
            store.write(bucket, metadata("object", "payload", 1));
            store.list(bucket, null, null, 10, null);
        }

        assertThat(index.get("first")).isNull();
        assertThat(index.get("second")).containsExactly("object");
    }

    private static ObjectMetadata metadata(final String key, final String objectId, final long size) {
        final Instant now = Instant.parse("2026-10-31T00:00:00Z");
        return new ObjectMetadata(key, objectId, size, "text/plain", "etag", now, now, "STANDARD",
                List.of(), null, null, "private", false, null, null, null, null, null);
    }

    @Test
    void readVersionTreatsTheLiteralNullAsTheUnversionedId() throws Exception {
        final ObjectMetadataStore store = new ObjectMetadataStore(
                new StorageLayout(tempDir), new AtomicFileWriter(false));
        final Instant now = Instant.parse("2026-10-31T00:00:00Z");
        store.write("bucket", new ObjectMetadata(
                "key", "obj-1", 1, "text/plain", "\"e1\"", now, now, "STANDARD",
                List.of(), null, null, "private", false, null, null, null, null, null));

        assertThat(store.readVersion("bucket", "key", "null")).isPresent();
        assertThat(store.readVersion("bucket", "key", "01HXDOESNOTEXIST")).isEmpty();
        assertThat(ObjectMetadataStore.sameVersionId("null", null)).isTrue();
        assertThat(ObjectMetadataStore.sameVersionId(null, "null")).isTrue();
        assertThat(ObjectMetadataStore.sameVersionId("v1", null)).isFalse();
    }
}
