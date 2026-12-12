/*
 * Copyright 2026 The Leonardo Authors.
 * Licensed under the Apache License, Version 2.0.
 * SPDX-License-Identifier: Apache-2.0
 */
package org.midnightbsd.leonardo.core.object;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.midnightbsd.leonardo.storage.AtomicFileWriter;
import org.midnightbsd.leonardo.storage.layout.StorageLayout;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.midnightbsd.leonardo.core.object.ObjectKeyIndex.KeyState.LIVE;

final class ObjectMetadataStoreTest {

    @TempDir
    Path tempDir;

    @ParameterizedTest
    @ValueSource(longs = {128, 2048})
    void resumesVersionListingWithinTheSameKey(final long indexBudget) throws Exception {
        final ObjectMetadataStore store = new ObjectMetadataStore(
                new StorageLayout(tempDir), new AtomicFileWriter(true), new ObjectKeyIndex(indexBudget));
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
        assertThat(index.get("bucket", false)).isNull();

        store.write("bucket", metadata("second", "payload", 1));
        assertThat(store.list("bucket", null, null, 10, null).objects())
                .extracting(ObjectMetadata::key).containsExactly("first", "second");
        assertThat(index.get("bucket", false)).containsExactly("first", "second");
    }

    @Test
    void skipsUnreadableVersionsWithoutCachingAPartialScan() throws Exception {
        final var layout = new StorageLayout(tempDir);
        final var index = new ObjectKeyIndex(2048);
        final var store = new ObjectMetadataStore(layout, new AtomicFileWriter(false), index);
        store.write("bucket", metadata("a", "payload", 1));
        store.write("bucket", metadata("c", "payload", 1));
        Files.writeString(layout.objectMetaFile("bucket", "b"), "key: [");

        final var first = store.listVersions("bucket", null, null, 1, null, null);
        assertThat(first.versions()).extracting(ObjectMetadataStore.VersionEntry::key).containsExactly("a");
        assertThat(first.truncated()).isTrue();
        assertThat(index.get("bucket", true)).isNull();

        final var second = store.listVersions("bucket", null, null, 1, first.nextKeyMarker(), first.nextVersionIdMarker());
        assertThat(second.versions()).extracting(ObjectMetadataStore.VersionEntry::key).containsExactly("c");
        assertThat(second.truncated()).isFalse();
        assertThat(index.get("bucket", false)).isNull();

        store.write("bucket", metadata("b", "payload", 1));
        store.listVersions("bucket", null, null, 1, null, null);
        assertThat(index.get("bucket", true)).containsExactly("a", "b", "c");
    }

    @Test
    void versionPaginationLooksPastMissingAndUnreadableIndexedKeys() throws Exception {
        final var layout = new StorageLayout(tempDir);
        final var store = new ObjectMetadataStore(layout, new AtomicFileWriter(false));
        for (final String key : List.of("a", "b", "c", "d", "e", "f")) {
            store.write("bucket", metadata(key, "payload", 1));
        }
        store.listVersions("bucket", null, null, 1, null, null);

        Files.delete(layout.objectMetaFile("bucket", "a"));
        Files.delete(layout.objectMetaFile("bucket", "b"));
        Files.writeString(layout.objectMetaFile("bucket", "c"), "key: [");

        final var first = store.listVersions("bucket", null, null, 2, null, null);
        assertThat(first.versions()).extracting(ObjectMetadataStore.VersionEntry::key).containsExactly("d", "e");
        assertThat(first.truncated()).isTrue();
        assertThat(first.nextKeyMarker()).isEqualTo("e");

        final var last = store.listVersions("bucket", null, null, 2, first.nextKeyMarker(), first.nextVersionIdMarker());
        assertThat(last.versions()).extracting(ObjectMetadataStore.VersionEntry::key).containsExactly("f");
        assertThat(last.truncated()).isFalse();
    }

    @Test
    void publishesChangesMadeDuringAnIndexBuild() throws Exception {
        final var index = new ObjectKeyIndex(2048);
        final var store = new ObjectMetadataStore(new StorageLayout(tempDir), new AtomicFileWriter(false), index);
        store.write("bucket", metadata("deleted", "payload", 1));
        store.write("bucket", metadata("hidden", "payload", 1));

        final var build = index.start("bucket", false);
        build.add("deleted", LIVE);
        store.delete("bucket", "deleted");
        store.write("bucket", metadata("hidden", "", 0));
        build.add("hidden", LIVE); // a read that observed the old metadata before the write
        store.write("bucket", metadata("created", "payload", 1));
        index.publish(build);
        index.finish(build);

        assertThat(index.get("bucket", false)).containsExactly("created");
        assertThat(index.get("bucket", true)).containsExactly("created", "hidden");
    }

    @Test
    void listsAnOversizedBucketWithoutCachingItsKeys() throws Exception {
        final var index = new ObjectKeyIndex(260);
        final var store = new ObjectMetadataStore(new StorageLayout(tempDir), new AtomicFileWriter(false), index);
        for (final String key : List.of("nested/a", "plain", "nested/b")) {
            store.write("bucket", metadata(key, "payload", 1));
        }

        final var first = store.list("bucket", null, "/", 1, null);
        assertThat(first.commonPrefixes()).containsExactly("nested/");
        assertThat(first.objects()).isEmpty();
        assertThat(first.nextKey()).isEqualTo("nested/");
        assertThat(first.truncated()).isTrue();
        assertThat(index.get("bucket", false)).isNull();

        final var second = store.list("bucket", null, "/", 1, first.nextKey());
        assertThat(second.commonPrefixes()).isEmpty();
        assertThat(second.objects()).extracting(ObjectMetadata::key).containsExactly("plain");
        assertThat(second.truncated()).isFalse();

        final var firstVersions = store.listVersions("bucket", null, "/", 1, null, null);
        assertThat(firstVersions.commonPrefixes()).containsExactly("nested/");
        assertThat(firstVersions.versions()).isEmpty();
        assertThat(firstVersions.nextKeyMarker()).isEqualTo("nested/");
        assertThat(firstVersions.truncated()).isTrue();
        assertThat(index.get("bucket", true)).isNull();

        final var nextVersions = store.listVersions("bucket", null, "/", 1,
                firstVersions.nextKeyMarker(), firstVersions.nextVersionIdMarker());
        assertThat(nextVersions.versions()).extracting(ObjectMetadataStore.VersionEntry::key).containsExactly("plain");
        assertThat(nextVersions.commonPrefixes()).isEmpty();
        assertThat(nextVersions.truncated()).isFalse();
    }

    @Test
    void capsTheCombinedWeightOfCachedBuckets() throws Exception {
        final var index = new ObjectKeyIndex(260);
        final var store = new ObjectMetadataStore(new StorageLayout(tempDir), new AtomicFileWriter(false), index);
        for (final String bucket : List.of("first", "second")) {
            store.write(bucket, metadata("object", "payload", 1));
            store.list(bucket, null, null, 10, null);
        }

        assertThat(index.get("first", false)).isNull();
        assertThat(index.get("second", false)).containsExactly("object");
    }

    @Test
    void sharesTheIndexBetweenVersionAndLiveListings() throws Exception {
        final var index = new ObjectKeyIndex(2048);
        final var store = new ObjectMetadataStore(new StorageLayout(tempDir), new AtomicFileWriter(false), index);
        store.write("bucket", metadata("current", "payload", 1));
        store.write("bucket", metadata("marker", "", 0));

        final var first = store.listVersions("bucket", null, null, 1, null, null);
        assertThat(first.versions()).extracting(ObjectMetadataStore.VersionEntry::key).containsExactly("current");
        assertThat(first.nextVersionIdMarker()).isEqualTo("null");
        assertThat(index.get("bucket", true)).containsExactly("current", "marker");
        assertThat(store.list("bucket", null, null, 10, null).objects())
                .extracting(ObjectMetadata::key).containsExactly("current");

        final var second = store.listVersions("bucket", null, null, 1, first.nextKeyMarker(), first.nextVersionIdMarker());
        assertThat(second.versions()).extracting(ObjectMetadataStore.VersionEntry::key).containsExactly("marker");
        assertThat(second.versions().getFirst().deleteMarker()).isTrue();

        store.delete("bucket", "marker");
        store.write("bucket", metadata("current", "", 0));
        assertThat(index.get("bucket", true)).containsExactly("current");
        assertThat(store.listVersions("bucket", "current", null, 1, null, null).versions().getFirst().deleteMarker())
                .isTrue();
        assertThat(store.list("bucket", null, null, 10, null).objects()).isEmpty();
    }

    @Test
    void keepsTheLiveIndexAndRebuildsTheVersionIndexAfterABucketShrinks() throws Exception {
        final var index = new ObjectKeyIndex(500);
        final var store = new ObjectMetadataStore(new StorageLayout(tempDir), new AtomicFileWriter(false), index);
        store.write("bucket", metadata("live", "payload", 1));
        store.write("bucket", metadata("first-marker", "", 0));
        store.write("bucket", metadata("second-marker", "", 0));

        assertThat(store.listVersions("bucket", null, null, 10, null, null).versions())
                .extracting(ObjectMetadataStore.VersionEntry::key).containsExactly("first-marker", "live", "second-marker");
        assertThat(index.get("bucket", true)).isNull();
        assertThat(index.get("bucket", false)).containsExactly("live");
        assertThat(store.list("bucket", null, null, 10, null).objects())
                .extracting(ObjectMetadata::key).containsExactly("live");

        assertThat(index.start("bucket", true)).isNull();
        store.delete("bucket", "first-marker");
        assertThat(store.listVersions("bucket", null, null, 10, null, null).versions())
                .extracting(ObjectMetadataStore.VersionEntry::key).containsExactly("live", "second-marker");
        assertThat(index.get("bucket", true)).containsExactly("live", "second-marker");
        assertThat(index.get("bucket", false)).containsExactly("live");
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
