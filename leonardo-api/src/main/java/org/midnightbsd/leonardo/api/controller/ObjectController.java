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
package org.midnightbsd.leonardo.api.controller;

import io.micronaut.core.annotation.Nullable;
import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.MediaType;
import io.micronaut.http.MutableHttpResponse;
import io.micronaut.http.annotation.Body;
import io.micronaut.http.annotation.Consumes;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Delete;
import io.micronaut.http.annotation.Get;
import io.micronaut.http.annotation.Head;
import io.micronaut.http.annotation.Header;
import io.micronaut.http.annotation.PathVariable;
import io.micronaut.http.annotation.Post;
import io.micronaut.http.annotation.Produces;
import io.micronaut.http.annotation.Put;
import io.micronaut.http.annotation.QueryValue;
import io.micronaut.scheduling.TaskExecutors;
import io.micronaut.scheduling.annotation.ExecuteOn;
import org.midnightbsd.leonardo.api.body.LazyRequestBody;
import org.midnightbsd.leonardo.api.body.RequestBodies;
import org.midnightbsd.leonardo.api.body.SizedStream;
import org.midnightbsd.leonardo.core.IntegrityChecker;
import org.midnightbsd.leonardo.core.S3Exception;
import org.midnightbsd.leonardo.core.multipart.MultipartService;
import org.midnightbsd.leonardo.core.object.ObjectMetadata;
import org.midnightbsd.leonardo.core.object.ObjectService;
import org.midnightbsd.leonardo.xml.CompleteMultipartUploadRequest;
import org.midnightbsd.leonardo.xml.S3Xml;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.util.Optional;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * S3 object-level endpoints ({@code /<bucket>/<key+>}):
 * <ul>
 *   <li>{@code HEAD} — HeadObject</li>
 *   <li>{@code GET} — GetObject, ListParts ({@code ?uploadId=}), GetObjectAttributes ({@code ?attributes})</li>
 *   <li>{@code PUT} — PutObject, CopyObject ({@code x-amz-copy-source}),
 *       UploadPart ({@code ?partNumber=&uploadId=}),
 *       UploadPartCopy ({@code x-amz-copy-source + ?partNumber=&uploadId=})</li>
 *   <li>{@code POST} — CreateMultipartUpload ({@code ?uploads}),
 *       CompleteMultipartUpload ({@code ?uploadId=})</li>
 *   <li>{@code DELETE} — DeleteObject, AbortMultipartUpload ({@code ?uploadId=})</li>
 * </ul>
 */
@ExecuteOn(TaskExecutors.BLOCKING)
@Controller("/{bucket}/{+key}")
public final class ObjectController {

    static final String CALLER_OBJECT_ID_HEADER = "x-leonardo-object-id";
    private static final int MAX_CONTROL_BODY_BYTES = 10 * 1024 * 1024;

    private static final Logger LOG = LoggerFactory.getLogger(ObjectController.class);
    private static final DateTimeFormatter RFC1123 =
            DateTimeFormatter.RFC_1123_DATE_TIME.withZone(ZoneOffset.UTC);

    private final ObjectService objectService;
    private final MultipartService multipartService;

    public ObjectController(
            final ObjectService objectService,
            final MultipartService multipartService) {
        this.objectService    = objectService;
        this.multipartService = multipartService;
    }

    // -------------------------------------------------------------------------
    // HeadObject
    // -------------------------------------------------------------------------

    @Head
    public HttpResponse<?> headObject(
            @PathVariable final String bucket,
            @PathVariable("key") final String rawKey,
            @QueryValue(value = "versionId", defaultValue = "") final String versionId,
            @Header(value = "if-none-match", defaultValue = "") final String ifNoneMatch,
            @Header(value = "if-match", defaultValue = "") final String ifMatch,
            @Header(value = "if-modified-since", defaultValue = "") final String ifModifiedSince,
            @Header(value = "if-unmodified-since", defaultValue = "") final String ifUnmodifiedSince,
            final HttpRequest<?> request) {
        final String key = effectiveKey(rawKey, request);
        try {
            final ObjectMetadata meta = versionId.isEmpty()
                    ? objectService.headObject(bucket, key)
                    : objectService.headObjectVersion(bucket, key, versionId);
            final HttpResponse<?> conditional = checkConditionals(
                    meta, ifMatch, ifNoneMatch, ifModifiedSince, ifUnmodifiedSince);
            // HEAD responses must have an empty body per HTTP spec
            if (conditional != null) return HttpResponse.status(conditional.getStatus());
            final MutableHttpResponse<?> resp = objectHeaders(HttpResponse.ok(), meta);
            resp.contentType(meta.contentType());
            resp.header("Accept-Ranges", "bytes");
            if (meta.versionId() != null) {
                resp.header("x-amz-version-id", meta.versionId());
            }
            return resp;
        } catch (final S3Exception ex) {
            // HEAD responses must have an empty body per HTTP spec
            return HttpResponse.status(HttpStatus.valueOf(ex.getHttpStatus()));
        }
    }

    // -------------------------------------------------------------------------
    // GetObject / ListParts / GetObjectAttributes
    // -------------------------------------------------------------------------

    // headRoute = false: Micronaut otherwise registers a second HEAD route for
    // this method. Clients that send Accept: */* then hit getObject instead of
    // headObject, and clients that send no Accept header (botocore, aws-cli)
    // get a 400 from the duplicate-route handler.
    @Get(headRoute = false)
    @Produces(MediaType.ALL)
    public HttpResponse<?> getObject(
            @PathVariable final String bucket,
            @PathVariable("key") final String rawKey,
            @QueryValue(value = "uploadId", defaultValue = "") final String uploadId,
            @QueryValue(value = "versionId", defaultValue = "") final String versionId,
            @Header(value = "x-amz-object-attributes", defaultValue = "") final String objectAttributes,
            @QueryValue(value = "part-number-marker", defaultValue = "0") final int partNumberMarker,
            @QueryValue(value = "max-parts", defaultValue = "1000") final int maxParts,
            @Header(value = "range", defaultValue = "") final String rangeHeader,
            @Header(value = "if-none-match", defaultValue = "") final String ifNoneMatch,
            @Header(value = "if-match", defaultValue = "") final String ifMatch,
            @Header(value = "if-modified-since", defaultValue = "") final String ifModifiedSince,
            @Header(value = "if-unmodified-since", defaultValue = "") final String ifUnmodifiedSince,
            final HttpRequest<?> request) {

        final String key = effectiveKey(rawKey, request);
        if (!uploadId.isEmpty()) {
            return handleListParts(bucket, key, uploadId, partNumberMarker, maxParts);
        }
        if (!objectAttributes.isEmpty() || request.getParameters().contains("attributes")) {
            return handleGetObjectAttributes(bucket, key);
        }
        if (request.getParameters().contains("acl")) {
            return handleGetObjectAcl(bucket, key);
        }
        if (request.getParameters().contains("tagging")) {
            return handleGetObjectTagging(bucket, key);
        }
        if (request.getParameters().contains("legal-hold")) {
            return handleGetObjectLegalHold(bucket, key);
        }
        if (request.getParameters().contains("retention")) {
            return handleGetObjectRetention(bucket, key);
        }
        final HttpResponse<?> anonymousOverride = rejectAnonymousResponseOverrides(request, key);
        if (anonymousOverride != null) {
            return anonymousOverride;
        }
        if (request.getParameters().contains("torrent")) {
            return BucketController.s3Error(S3Xml.error("NotImplemented",
                    "GetObjectTorrent is not supported by this server.", null), 501);
        }
        try {
            final ObjectService.GetStreamResult result = versionId.isEmpty()
                    ? objectService.openObject(bucket, key)
                    : objectService.openObjectVersion(bucket, key, versionId);
            final ObjectMetadata meta = result.meta();

            // Conditional request checks (RFC 7232 precedence order)
            final HttpResponse<?> conditional = checkConditionals(
                    meta, ifMatch, ifNoneMatch, ifModifiedSince, ifUnmodifiedSince);
            if (conditional != null) {
                result.data().close();
                return conditional;
            }

            final MutableHttpResponse<SizedStream> response;

            // Range request support
            if (!rangeHeader.isEmpty()) {
                final long[] range = parseRange(rangeHeader, meta.size());
                if (range != null) {
                    final long start = range[0];
                    final long end   = range[1];
                    result.data().skipNBytes(start);
                    final long sliceLength = end - start + 1;
                    final InputStream slice = new LimitedInputStream(result.data(), sliceLength);
                    response = HttpResponse.status(HttpStatus.PARTIAL_CONTENT, "Partial Content")
                            .body(new SizedStream(slice, sliceLength));
                    objectHeaders(response, meta);
                    response.contentType(meta.contentType());
                    response.header("Content-Range",
                            "bytes " + start + "-" + end + "/" + meta.size());
                    response.header("Content-Length", String.valueOf(end - start + 1));
                    response.header("Accept-Ranges", "bytes");
                    if (meta.versionId() != null) {
                        response.header("x-amz-version-id", meta.versionId());
                    }
                    applyResponseOverrides(response, request);
                    return response;
                }
                // Invalid range → 416
                result.data().close();
                return BucketController.s3Error(S3Xml.error("InvalidRange",
                        "The requested range is not satisfiable", key), 416)
                        .header("Content-Range", "bytes */" + meta.size());
            }

            response = HttpResponse.ok(new SizedStream(result.data(), meta.size()));
            objectHeaders(response, meta);
            response.contentType(meta.contentType());
            response.header("Content-Length", String.valueOf(meta.size()));
            response.header("Accept-Ranges", "bytes");
            if (meta.versionId() != null) {
                response.header("x-amz-version-id", meta.versionId());
            }
            applyResponseOverrides(response, request);
            return response;
        } catch (final S3Exception ex) {
            return BucketController.s3Error(ex);
        } catch (final IOException ex) {
            LOG.error("GetObject '{}/{}' failed", bucket, key, ex);
            return BucketController.internalError();
        }
    }

    private HttpResponse<String> handleListParts(
            final String bucket,
            final String key,
            final String uploadId,
            final int partNumberMarker,
            final int maxParts) {
        try {
            final MultipartService.ListPartsPage page =
                    multipartService.listParts(bucket, key, uploadId, partNumberMarker, maxParts);
            final var upload = page.upload();
            final var partEntries = page.parts().stream()
                    .map(p -> new S3Xml.PartEntry(
                            p.partNumber(), p.lastModified(), p.etag(), p.size()))
                    .toList();
            final String xml = S3Xml.listParts(
                    bucket, key, uploadId,
                    partNumberMarker, maxParts,
                    page.truncated(), page.nextPartNumberMarker(),
                    upload.owner() != null ? upload.owner() : "",
                    "STANDARD", upload.initiated(), partEntries);
            return HttpResponse.ok(xml).contentType(MediaType.APPLICATION_XML);
        } catch (final S3Exception ex) {
            return BucketController.s3Error(ex);
        } catch (final IOException ex) {
            LOG.error("ListParts '{}/{}' failed", bucket, key, ex);
            return BucketController.internalError();
        }
    }

    private HttpResponse<String> handleGetObjectAttributes(
            final String bucket, final String key) {
        try {
            final ObjectMetadata meta = objectService.headObject(bucket, key);
            final String xml = S3Xml.getObjectAttributesResponse(
                    meta.etag(), meta.size(), meta.storageClass(),
                    meta.partsCount(), meta.checksums());
            return HttpResponse.<String>ok(xml)
                    .contentType(MediaType.APPLICATION_XML)
                    .header("Last-Modified", RFC1123.format(meta.lastModified()));
        } catch (final S3Exception ex) {
            return BucketController.s3Error(ex);
        }
    }

    // -------------------------------------------------------------------------
    // PutObject / CopyObject / UploadPart / UploadPartCopy
    // -------------------------------------------------------------------------

    @Put
    @Consumes(MediaType.ALL)
    @Produces(MediaType.APPLICATION_XML)
    public HttpResponse<String> putObject(
            @PathVariable final String bucket,
            @PathVariable("key") final String rawKey,
            @QueryValue(value = "partNumber", defaultValue = "0") final int partNumber,
            @QueryValue(value = "uploadId", defaultValue = "") final String uploadId,
            @Header(value = "x-amz-copy-source", defaultValue = "") final String copySource,
            @Header(value = CALLER_OBJECT_ID_HEADER, defaultValue = "") final String callerObjectId,
            @Header(value = "content-type", defaultValue = "") final String contentType,
            @Header(value = "content-md5", defaultValue = "") final String contentMd5,
            @Header(value = "x-amz-acl", defaultValue = "") final String cannedAcl,
            @Header(value = "x-amz-bypass-governance-retention", defaultValue = "false")
                final String bypassGovernanceRetention,
            @Header(value = "content-encoding", defaultValue = "") final String contentEncoding,
            @Header(value = "x-amz-content-sha256", defaultValue = "") final String payloadHash,
            final HttpRequest<?> request) {
        final String key = effectiveKey(rawKey, request);
        // The body is claimed only when a handler reads it (see LazyRequestBody):
        // CopyObject, UploadPartCopy and canned-ACL PutObjectAcl never do, and a
        // rejected PutObject/UploadPart must not be sent 100 Continue first.
        final LazyRequestBody body = LazyRequestBody.of(request);
        final HttpResponse<String> response;
        try {
            response = dispatchPut(bucket, key, partNumber, uploadId, copySource, callerObjectId, contentType,
                    contentMd5, cannedAcl, bypassGovernanceRetention, contentEncoding, payloadHash, body, request);
        } finally {
            // A claimed body the handler did not finish is drained by closing it.
            RequestBodies.closeQuietly(body);
        }
        if (!body.claimed() && RequestBodies.hasBody(request)) {
            if (RequestBodies.awaitingContinue(request)) {
                // Never asked the client for the body, so after this final
                // status it will not send one; close rather than wait for it.
                if (response instanceof MutableHttpResponse<?> mutable) {
                    mutable.header(HttpHeaders.CONNECTION, "close");
                }
            } else {
                RequestBodies.discard(request);
            }
        }
        return response;
    }

    private HttpResponse<String> dispatchPut(
            final String bucket,
            final String key,
            final int partNumber,
            final String uploadId,
            final String copySource,
            final String callerObjectId,
            final String contentType,
            final String contentMd5,
            final String cannedAcl,
            final String bypassGovernanceRetention,
            final String contentEncoding,
            final String payloadHash,
            final InputStream body,
            final HttpRequest<?> request) {
        // Sub-resource dispatches before UploadPart check
        if (request.getParameters().contains("acl")) {
            return handlePutObjectAcl(bucket, key, readControlBody(body), cannedAcl);
        }
        if (request.getParameters().contains("tagging")) {
            return handlePutObjectTagging(bucket, key, readControlBody(body));
        }
        if (request.getParameters().contains("legal-hold")) {
            return handlePutObjectLegalHold(bucket, key, readControlBody(body));
        }
        if (request.getParameters().contains("retention")) {
            return handlePutObjectRetention(bucket, key, readControlBody(body),
                    "true".equalsIgnoreCase(bypassGovernanceRetention));
        }

        // UploadPart or UploadPartCopy
        if (!uploadId.isEmpty() && partNumber > 0) {
            if (!copySource.isEmpty()) {
                return handleUploadPartCopy(bucket, key, uploadId, partNumber, copySource, request);
            }
            return handleUploadPart(bucket, key, uploadId, partNumber, body,
                    contentEncoding, payloadHash,
                    request.getAttribute("s3.sigv4Streaming", org.midnightbsd.leonardo.auth.SigV4StreamingContext.class)
                            .orElse(null), request.getHeaders().get("x-amz-trailer"));
        }

        // CopyObject
        if (!copySource.isEmpty()) {
            return handleCopyObject(bucket, key, copySource, request);
        }

        // PutObject — decode aws-chunked framing if present (AWS CLI v2 default)
        final Map<String, String> requestChecksums = extractChecksums(request);
        final org.midnightbsd.leonardo.auth.SigV4StreamingContext streamingContext = request
                .getAttribute("s3.sigv4Streaming", org.midnightbsd.leonardo.auth.SigV4StreamingContext.class)
                .orElse(null);
        if (payloadHash.startsWith("STREAMING-AWS4-HMAC-SHA256-PAYLOAD") && streamingContext == null) {
            return BucketController.s3Error(S3Xml.error("SignatureDoesNotMatch",
                    "The streaming payload has no verified SigV4 signing context.", null), 403);
        }
        final InputStream payload;
        try {
            payload = AwsChunkedDecoder.isChunked(
                    contentEncoding.isEmpty() ? null : contentEncoding,
                    payloadHash.isEmpty() ? null : payloadHash)
                    ? AwsChunkedDecoder.decodeStream(body,
                            streamingContext,
                            request.getHeaders().get("x-amz-trailer"), requestChecksums)
                    : body;
        } catch (final IllegalArgumentException ex) {
            return BucketController.s3Error(S3Xml.error("InvalidRequest", ex.getMessage(), null), 400);
        }

        // Verify integrity checksums provided by the client
        try {
            final Map<String, String> userMetadata = extractUserMetadata(request);
            final Map<String, String> tags = parseTaggingHeader(request.getHeaders().get("x-amz-tagging"));

            final ObjectService.PutResult result = objectService.putObject(
                    bucket, key,
                    callerObjectId.isEmpty() ? null : callerObjectId,
                    contentType.isEmpty() ? null : contentType,
                    userMetadata, tags, contentHeadersOf(request),
                    requestChecksums.isEmpty() ? null : requestChecksums,
                    contentMd5.isEmpty() ? null : contentMd5, payload);
            final MutableHttpResponse<String> putResp = HttpResponse.<String>ok()
                    .header("ETag", "\"" + result.etag() + "\"");
            if (result.versionId() != null) {
                putResp.header("x-amz-version-id", result.versionId());
            }
            return putResp;
        } catch (final S3Exception ex) {
            return BucketController.s3Error(ex);
        } catch (final IOException ex) {
            LOG.error("PutObject '{}/{}' failed", bucket, key, ex);
            return BucketController.internalError();
        }
    }

    private HttpResponse<String> handleUploadPart(
            final String bucket,
            final String key,
            final String uploadId,
            final int partNumber,
            final InputStream data,
            final String contentEncoding,
            final String payloadHash,
            final org.midnightbsd.leonardo.auth.SigV4StreamingContext streamingContext,
            final String trailerHeaderNames) {
        try {
            if (payloadHash.startsWith("STREAMING-AWS4-HMAC-SHA256-PAYLOAD") && streamingContext == null) {
                return BucketController.s3Error(S3Xml.error("SignatureDoesNotMatch",
                        "The streaming payload has no verified SigV4 signing context.", null), 403);
            }
            final InputStream payload = AwsChunkedDecoder.isChunked(
                    contentEncoding.isEmpty() ? null : contentEncoding,
                    payloadHash.isEmpty() ? null : payloadHash)
                    ? AwsChunkedDecoder.decodeStream(data,
                            streamingContext, trailerHeaderNames, new HashMap<>()) : data;
            final String etag = multipartService.uploadPart(bucket, key, uploadId, partNumber, payload);
            return HttpResponse.<String>ok()
                    .header("ETag", "\"" + etag + "\"");
        } catch (final S3Exception ex) {
            return BucketController.s3Error(ex);
        } catch (final IllegalArgumentException ex) {
            return BucketController.s3Error(
                    S3Xml.error("InvalidArgument", ex.getMessage(), null), 400);
        } catch (final IOException ex) {
            LOG.error("UploadPart '{}/{}' part {} failed", bucket, key, partNumber, ex);
            return BucketController.internalError();
        }
    }

    private static byte[] readControlBody(final InputStream body) {
        try {
            final byte[] bytes = body.readNBytes(MAX_CONTROL_BODY_BYTES + 1);
            if (bytes.length > MAX_CONTROL_BODY_BYTES) {
                throw new IllegalArgumentException("Control request body exceeds "
                        + MAX_CONTROL_BODY_BYTES + " bytes");
            }
            return bytes;
        } catch (final IOException ex) {
            throw new IllegalArgumentException("Unable to read request body", ex);
        }
    }

    private HttpResponse<String> handleUploadPartCopy(
            final String bucket,
            final String key,
            final String uploadId,
            final int partNumber,
            final String rawSource,
            final HttpRequest<?> request) {
        try {
            final CopySource src = parseCopySource(rawSource);
            final long[] range = parseCopySourceRange(request.getHeaders().get("x-amz-copy-source-range"));
            final MultipartService.PartCopyResult result = multipartService.uploadPartCopy(
                    bucket, key, uploadId, partNumber, src.bucket(), src.key(), src.versionId(),
                    range == null ? null : range[0], range == null ? null : range[1]);
            final MutableHttpResponse<String> resp = HttpResponse.ok(
                    S3Xml.copyPartResult("\"" + result.etag() + "\"", java.time.Instant.now()))
                    .contentType(MediaType.APPLICATION_XML);
            if (result.sourceVersionId() != null) {
                resp.header("x-amz-copy-source-version-id", result.sourceVersionId());
            }
            return resp;
        } catch (final S3Exception ex) {
            return BucketController.s3Error(ex);
        } catch (final IOException ex) {
            LOG.error("UploadPartCopy '{}/{}' part {} failed", bucket, key, partNumber, ex);
            return BucketController.internalError();
        }
    }

    private HttpResponse<String> handleCopyObject(
            final String dstBucket, final String dstKey, final String rawSource,
            final HttpRequest<?> request) {
        try {
            final CopySource src = parseCopySource(rawSource);
            final boolean replaceMetadata = isReplaceDirective(
                    request.getHeaders().get("x-amz-metadata-directive"), "x-amz-metadata-directive");
            final boolean replaceTagging = isReplaceDirective(
                    request.getHeaders().get("x-amz-tagging-directive"), "x-amz-tagging-directive");
            final ObjectService.CopyOptions options = new ObjectService.CopyOptions(
                    replaceMetadata,
                    request.getHeaders().get("content-type"),
                    extractUserMetadata(request),
                    contentHeadersOf(request),
                    replaceTagging,
                    replaceTagging ? parseTaggingHeader(request.getHeaders().get("x-amz-tagging")) : null);

            final ObjectService.CopyResult result = objectService.copyObject(
                    src.bucket(), src.key(), src.versionId(), dstBucket, dstKey, options);
            final MutableHttpResponse<String> resp = HttpResponse.ok(S3Xml.copyObjectResult(
                    "\"" + result.etag() + "\"", result.lastModified()))
                    .contentType(MediaType.APPLICATION_XML);
            if (result.versionId() != null) {
                resp.header("x-amz-version-id", result.versionId());
            }
            if (result.sourceVersionId() != null) {
                resp.header("x-amz-copy-source-version-id", result.sourceVersionId());
            }
            return resp;
        } catch (final S3Exception ex) {
            return BucketController.s3Error(ex);
        } catch (final IOException ex) {
            LOG.error("CopyObject '{}'→'{}/{}' failed", rawSource, dstBucket, dstKey, ex);
            return BucketController.internalError();
        }
    }

    /** The parsed {@code x-amz-copy-source} header: {@code /bucket/key[?versionId=...]}. */
    record CopySource(String bucket, String key, String versionId) {}

    /**
     * Parses {@code x-amz-copy-source}. The optional {@code ?versionId=} suffix
     * is split off before the path is percent-decoded, as S3 documents it.
     *
     * @throws S3Exception InvalidArgument when the value is not {@code /bucket/key}
     */
    static CopySource parseCopySource(final String rawSource) {
        String path = rawSource;
        String versionId = null;
        final int q = rawSource.indexOf('?');
        if (q >= 0) {
            path = rawSource.substring(0, q);
            for (final String pair : rawSource.substring(q + 1).split("&")) {
                if (pair.startsWith("versionId=")) {
                    versionId = URLDecoder.decode(pair.substring("versionId=".length()), StandardCharsets.UTF_8);
                }
            }
        }
        String decoded = URLDecoder.decode(path, StandardCharsets.UTF_8);
        if (decoded.startsWith("/")) decoded = decoded.substring(1);
        final int slash = decoded.indexOf('/');
        if (slash <= 0 || slash == decoded.length() - 1) {
            throw new S3Exception(S3Exception.INVALID_ARGUMENT,
                    "x-amz-copy-source must be of the form /bucket/key", 400);
        }
        return new CopySource(decoded.substring(0, slash), decoded.substring(slash + 1),
                versionId == null || versionId.isEmpty() ? null : versionId);
    }

    /**
     * Parses {@code x-amz-copy-source-range: bytes=first-last} (both inclusive,
     * both required, as S3 specifies). Returns null when the header is absent.
     *
     * @throws S3Exception InvalidArgument for any other shape
     */
    static long[] parseCopySourceRange(final String header) {
        if (header == null || header.isBlank()) return null;
        final String value = header.trim();
        if (value.startsWith("bytes=")) {
            final String spec = value.substring("bytes=".length());
            final int dash = spec.indexOf('-');
            if (dash > 0 && dash < spec.length() - 1) {
                try {
                    final long first = Long.parseLong(spec.substring(0, dash).trim());
                    final long last = Long.parseLong(spec.substring(dash + 1).trim());
                    if (first >= 0 && last >= first) {
                        return new long[]{first, last};
                    }
                } catch (final NumberFormatException ignored) {
                    // fall through to the error below
                }
            }
        }
        throw new S3Exception(S3Exception.INVALID_ARGUMENT,
                "The x-amz-copy-source-range value must be of the form bytes=first-last", 400);
    }

    private static boolean isReplaceDirective(final String value, final String header) {
        if (value == null || value.isBlank() || "COPY".equalsIgnoreCase(value.trim())) return false;
        if ("REPLACE".equalsIgnoreCase(value.trim())) return true;
        throw new S3Exception(S3Exception.INVALID_ARGUMENT,
                "Unknown " + header + " value: " + value + " (expected COPY or REPLACE)", 400);
    }

    // -------------------------------------------------------------------------
    // CreateMultipartUpload / CompleteMultipartUpload
    // -------------------------------------------------------------------------

    @Post
    @Consumes(MediaType.ALL)
    @Produces(MediaType.APPLICATION_XML)
    public HttpResponse<String> postObject(
            @PathVariable final String bucket,
            @PathVariable("key") final String rawKey,
            @QueryValue(value = "uploadId", defaultValue = "") final String uploadId,
            @Header(value = "content-type", defaultValue = "") final String contentType,
            @Header(value = CALLER_OBJECT_ID_HEADER, defaultValue = "") final String callerObjectId,
            @Body final Optional<byte[]> body,
            final HttpRequest<?> request) {

        final String key = effectiveKey(rawKey, request);
        final byte[] xmlBody = body.orElse(null);
        if (request.getParameters().contains("uploads")) {
            return handleCreateMultipartUpload(bucket, key, contentType, callerObjectId, request);
        }
        if (!uploadId.isEmpty()) {
            return handleCompleteMultipartUpload(bucket, key, uploadId, xmlBody);
        }
        if (request.getParameters().contains("restore")) {
            return handleRestoreObject(bucket, key);
        }
        if (request.getParameters().contains("rename")) {
            return handleRenameObject(bucket, key, request);
        }
        if (request.getParameters().contains("select")) {
            return BucketController.s3Error(S3Xml.error("NotImplemented",
                    "SelectObjectContent is not supported by this server.", null), 501);
        }
        return BucketController.s3Error(S3Xml.error("MethodNotAllowed",
                "The specified method is not allowed against this resource.", null), 405);
    }

    private HttpResponse<String> handleCreateMultipartUpload(
            final String bucket,
            final String key,
            final String contentType,
            final String callerObjectId,
            final HttpRequest<?> request) {
        try {
            final String identity = request.getAttribute("s3.identity", String.class)
                    .orElse("anonymous");
            final String uploadId = multipartService.createMultipartUpload(
                    bucket, key, identity,
                    contentType.isEmpty() ? null : contentType,
                    extractUserMetadata(request),
                    parseTaggingHeader(request.getHeaders().get("x-amz-tagging")),
                    contentHeadersOf(request),
                    callerObjectId.isEmpty() ? null : callerObjectId);
            return HttpResponse.ok(S3Xml.initiateMultipartUploadResult(bucket, key, uploadId))
                    .contentType(MediaType.APPLICATION_XML);
        } catch (final S3Exception ex) {
            return BucketController.s3Error(ex);
        } catch (final IOException ex) {
            LOG.error("CreateMultipartUpload '{}/{}' failed", bucket, key, ex);
            return BucketController.internalError();
        }
    }

    private HttpResponse<String> handleCompleteMultipartUpload(
            final String bucket,
            final String key,
            final String uploadId,
            final byte[] body) {
        try {
            final CompleteMultipartUploadRequest req = CompleteMultipartUploadRequest.parse(body);
            final List<MultipartService.PartRef> partRefs = req.parts().stream()
                    .map(p -> new MultipartService.PartRef(p.partNumber(), p.etag()))
                    .toList();
            final MultipartService.CompleteResult result =
                    multipartService.completeMultipartUpload(bucket, key, uploadId, partRefs);
            final String location = "/" + bucket + "/" + key;
            final String xml = S3Xml.completeMultipartUploadResult(
                    location, bucket, key, result.etag());
            final MutableHttpResponse<String> resp = HttpResponse.ok(xml)
                    .contentType(MediaType.APPLICATION_XML);
            if (result.versionId() != null) {
                resp.header("x-amz-version-id", result.versionId());
            }
            return resp;
        } catch (final S3Exception ex) {
            return BucketController.s3Error(ex);
        } catch (final IllegalArgumentException ex) {
            return BucketController.s3Error(
                    S3Xml.error("MalformedXML", ex.getMessage(), null), 400);
        } catch (final IOException ex) {
            LOG.error("CompleteMultipartUpload '{}/{}' uploadId='{}' failed",
                    bucket, key, uploadId, ex);
            return BucketController.internalError();
        }
    }

    // -------------------------------------------------------------------------
    // DeleteObject / AbortMultipartUpload
    // -------------------------------------------------------------------------

    @Delete
    @Produces(MediaType.APPLICATION_XML)
    public HttpResponse<String> deleteObject(
            @PathVariable final String bucket,
            @PathVariable("key") final String rawKey,
            @QueryValue(value = "uploadId", defaultValue = "") final String uploadId,
            @QueryValue(value = "versionId", defaultValue = "") final String versionId,
            @Header(value = "x-amz-bypass-governance-retention", defaultValue = "false")
                final String bypassGovernanceHeader,
            final HttpRequest<?> request) {
        final String key = effectiveKey(rawKey, request);
        if (!uploadId.isEmpty()) {
            return handleAbortMultipartUpload(bucket, key, uploadId);
        }
        if (request.getParameters().contains("tagging")) {
            return handleDeleteObjectTagging(bucket, key);
        }
        final boolean bypass = "true".equalsIgnoreCase(bypassGovernanceHeader);
        try {
            if (!versionId.isEmpty()) {
                final boolean wasMarker = objectService.deleteObjectVersion(bucket, key, versionId, bypass);
                final MutableHttpResponse<String> resp =
                        HttpResponse.<String>status(HttpStatus.NO_CONTENT)
                                .header("x-amz-version-id", headerSafe(versionId));
                if (wasMarker) {
                    resp.header("x-amz-delete-marker", "true");
                }
                return resp;
            }
            final ObjectService.DeleteObjectResult result =
                    objectService.deleteObject(bucket, key, bypass);
            final MutableHttpResponse<String> resp =
                    HttpResponse.<String>status(HttpStatus.NO_CONTENT);
            if (result.isDeleteMarker()) {
                resp.header("x-amz-delete-marker", "true");
                resp.header("x-amz-version-id", result.deleteMarkerVersionId());
            }
            return resp;
        } catch (final S3Exception ex) {
            return BucketController.s3Error(ex);
        } catch (final IOException ex) {
            LOG.error("DeleteObject '{}/{}' failed", bucket, key, ex);
            return BucketController.internalError();
        }
    }

    private HttpResponse<String> handleAbortMultipartUpload(
            final String bucket, final String key, final String uploadId) {
        try {
            multipartService.abortMultipartUpload(bucket, key, uploadId);
            return HttpResponse.<String>status(HttpStatus.NO_CONTENT);
        } catch (final S3Exception ex) {
            return BucketController.s3Error(ex);
        } catch (final IOException ex) {
            LOG.error("AbortMultipartUpload '{}/{}' uploadId='{}' failed", bucket, key, uploadId, ex);
            return BucketController.internalError();
        }
    }

    // -------------------------------------------------------------------------
    // Phase 4+5 — object configuration GET handlers
    // -------------------------------------------------------------------------

    private HttpResponse<String> handleGetObjectAcl(final String bucket, final String key) {
        try {
            final ObjectMetadata meta = objectService.headObject(bucket, key);
            final String canned = meta.aclCanned() != null ? meta.aclCanned() : "private";
            return HttpResponse.ok(S3Xml.getObjectAcl(null, canned, null))
                    .contentType(MediaType.APPLICATION_XML);
        } catch (final S3Exception ex) {
            return BucketController.s3Error(ex);
        }
    }

    private HttpResponse<String> handleGetObjectTagging(final String bucket, final String key) {
        try {
            final ObjectMetadata meta = objectService.headObject(bucket, key);
            return HttpResponse.ok(S3Xml.getObjectTagging(meta.tags()))
                    .contentType(MediaType.APPLICATION_XML);
        } catch (final S3Exception ex) {
            return BucketController.s3Error(ex);
        }
    }

    private HttpResponse<String> handleGetObjectLegalHold(final String bucket, final String key) {
        try {
            final ObjectMetadata meta = objectService.headObject(bucket, key);
            return HttpResponse.ok(S3Xml.getObjectLegalHold(meta.legalHold()))
                    .contentType(MediaType.APPLICATION_XML);
        } catch (final S3Exception ex) {
            return BucketController.s3Error(ex);
        }
    }

    private HttpResponse<String> handleGetObjectRetention(final String bucket, final String key) {
        try {
            final ObjectMetadata meta = objectService.headObject(bucket, key);
            if (meta.retention() == null) {
                return BucketController.s3Error(
                        S3Xml.error("NoSuchObjectLockConfiguration",
                                "The specified object does not have a ObjectLock configuration.", null),
                        404);
            }
            return HttpResponse.ok(S3Xml.getObjectRetention(
                    meta.retention().mode(), meta.retention().retainUntilDate()))
                    .contentType(MediaType.APPLICATION_XML);
        } catch (final S3Exception ex) {
            return BucketController.s3Error(ex);
        }
    }

    // -------------------------------------------------------------------------
    // Phase 4+5 — object configuration PUT handlers
    // -------------------------------------------------------------------------

    private HttpResponse<String> handlePutObjectAcl(
            final String bucket, final String key,
            final byte[] body, final String cannedAcl) {
        try {
            final String acl = ObjectConfigParser.parseObjectAcl(body, cannedAcl);
            objectService.updateObject(bucket, key, meta -> meta.withAclCanned(acl));
            return HttpResponse.<String>ok();
        } catch (final S3Exception ex) {
            return BucketController.s3Error(ex);
        } catch (final IllegalArgumentException ex) {
            return BucketController.s3Error(
                    S3Xml.error("MalformedXML", ex.getMessage(), null), 400);
        } catch (final IOException ex) {
            LOG.error("PutObjectAcl '{}/{}' failed", bucket, key, ex);
            return BucketController.internalError();
        }
    }

    private HttpResponse<String> handlePutObjectTagging(
            final String bucket, final String key, final byte[] body) {
        try {
            final Map<String, String> tags = ObjectConfigParser.parseObjectTagging(body);
            objectService.updateObject(bucket, key,
                    meta -> meta.withTags(tags.isEmpty() ? null : tags));
            return HttpResponse.<String>ok();
        } catch (final S3Exception ex) {
            return BucketController.s3Error(ex);
        } catch (final IllegalArgumentException ex) {
            return BucketController.s3Error(
                    S3Xml.error("MalformedXML", ex.getMessage(), null), 400);
        } catch (final IOException ex) {
            LOG.error("PutObjectTagging '{}/{}' failed", bucket, key, ex);
            return BucketController.internalError();
        }
    }

    private HttpResponse<String> handlePutObjectLegalHold(
            final String bucket, final String key, final byte[] body) {
        try {
            final boolean hold = ObjectConfigParser.parseObjectLegalHold(body);
            objectService.updateObject(bucket, key, meta -> meta.withLegalHold(hold));
            return HttpResponse.<String>ok();
        } catch (final S3Exception ex) {
            return BucketController.s3Error(ex);
        } catch (final IllegalArgumentException ex) {
            return BucketController.s3Error(
                    S3Xml.error("MalformedXML", ex.getMessage(), null), 400);
        } catch (final IOException ex) {
            LOG.error("PutObjectLegalHold '{}/{}' failed", bucket, key, ex);
            return BucketController.internalError();
        }
    }

    private HttpResponse<String> handlePutObjectRetention(
            final String bucket, final String key,
            final byte[] body, final boolean bypassGovernance) {
        try {
            final ObjectMetadata.RetentionConfig retention =
                    ObjectConfigParser.parseObjectRetention(body);
            objectService.updateObject(bucket, key, meta -> {
                if (!bypassGovernance
                        && meta.retention() != null
                        && "COMPLIANCE".equals(meta.retention().mode())) {
                    throw new S3Exception("AccessDenied",
                            "Access Denied: COMPLIANCE retention cannot be shortened.", 403);
                }
                return meta.withRetention(retention);
            });
            return HttpResponse.<String>ok();
        } catch (final S3Exception ex) {
            return BucketController.s3Error(ex);
        } catch (final IllegalArgumentException ex) {
            return BucketController.s3Error(
                    S3Xml.error("MalformedXML", ex.getMessage(), null), 400);
        } catch (final IOException ex) {
            LOG.error("PutObjectRetention '{}/{}' failed", bucket, key, ex);
            return BucketController.internalError();
        }
    }

    // -------------------------------------------------------------------------
    // Phase 4+5 — object tagging DELETE
    // -------------------------------------------------------------------------

    private HttpResponse<String> handleDeleteObjectTagging(final String bucket, final String key) {
        try {
            objectService.updateObject(bucket, key, meta -> meta.withTags(null));
            return HttpResponse.<String>status(HttpStatus.NO_CONTENT);
        } catch (final S3Exception ex) {
            return BucketController.s3Error(ex);
        } catch (final IOException ex) {
            LOG.error("DeleteObjectTagging '{}/{}' failed", bucket, key, ex);
            return BucketController.internalError();
        }
    }

    // -------------------------------------------------------------------------
    // Phase 5 — RestoreObject + RenameObject
    // -------------------------------------------------------------------------

    private HttpResponse<String> handleRestoreObject(final String bucket, final String key) {
        try {
            objectService.headObject(bucket, key); // 404 if not found
            // Leonardo uses local storage only; all objects are immediately accessible.
            return HttpResponse.<String>status(HttpStatus.OK);
        } catch (final S3Exception ex) {
            return BucketController.s3Error(ex);
        }
    }

    private HttpResponse<String> handleRenameObject(
            final String bucket, final String key, final HttpRequest<?> request) {
        final String srcKey = request.getHeaders()
                .get("x-amz-rename-source-key");
        if (srcKey == null || srcKey.isEmpty()) {
            return BucketController.s3Error(S3Xml.error("InvalidArgument",
                    "x-amz-rename-source-key header is required for rename.", null), 400);
        }
        try {
            objectService.renameObject(bucket, srcKey, key);
            return HttpResponse.<String>ok();
        } catch (final S3Exception ex) {
            return BucketController.s3Error(ex);
        } catch (final IOException ex) {
            LOG.error("RenameObject '{}/{}' → '{}' failed", bucket, srcKey, key, ex);
            return BucketController.internalError();
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    /**
     * Implements RFC 7232 conditional request semantics (If-Match / If-None-Match /
     * If-Modified-Since / If-Unmodified-Since). Returns a short-circuit response
     * (304 or 412) or {@code null} if the request should proceed normally.
     */
    static HttpResponse<?> checkConditionals(
            final ObjectMetadata meta,
            final String ifMatch,
            final String ifNoneMatch,
            final String ifModifiedSince,
            final String ifUnmodifiedSince) {

        final String etag = meta.etag();
        final Instant lastMod = meta.lastModified();

        // If-Match: fail with 412 if ETag doesn't match
        if (!ifMatch.isEmpty()) {
            if (!etagMatches(etag, ifMatch)) {
                return preconditionFailed();
            }
        }

        // S3 gives a successful If-Match precedence over a failing
        // If-Unmodified-Since condition (unlike applying both RFC tests blindly).
        if (ifMatch.isEmpty() && !ifUnmodifiedSince.isEmpty()) {
            final Instant since = parseHttpDate(ifUnmodifiedSince);
            if (since != null && lastMod != null && lastMod.isAfter(since)) {
                return preconditionFailed();
            }
        }

        // If-None-Match: return 304 if ETag matches (cache hit)
        if (!ifNoneMatch.isEmpty()) {
            if (etagMatches(etag, ifNoneMatch)) {
                return HttpResponse.notModified();
            }
        }

        // If-Modified-Since: return 304 if not modified since date
        if (!ifModifiedSince.isEmpty()) {
            final Instant since = parseHttpDate(ifModifiedSince);
            if (since != null && lastMod != null && !lastMod.isAfter(since)) {
                return HttpResponse.notModified();
            }
        }

        return null;
    }

    private static HttpResponse<String> preconditionFailed() {
        return BucketController.s3Error(S3Xml.error("PreconditionFailed",
                "At least one of the pre-conditions you specified did not hold", null), 412);
    }

    /**
     * Restores a trailing slash the router drops. Micronaut matches
     * {@code /bucket/folder/} against {@code /{bucket}/{+key}} with
     * {@code key=folder}, which would silently store the directory
     * placeholder objects consoles and desktop clients create under the wrong
     * key. The raw request path still carries the slash.
     */
    static String effectiveKey(final String key, final HttpRequest<?> request) {
        if (request == null || key == null || key.endsWith("/")) return key;
        final String path = request.getPath();
        return path != null && path.endsWith("/") ? key + "/" : key;
    }

    private static final String[][] RESPONSE_OVERRIDES = {
            {"response-content-type", "Content-Type"},
            {"response-content-language", "Content-Language"},
            {"response-expires", "Expires"},
            {"response-cache-control", "Cache-Control"},
            {"response-content-disposition", "Content-Disposition"},
            {"response-content-encoding", "Content-Encoding"},
    };

    /**
     * S3 refuses {@code response-*} overrides on anonymous requests, so a public
     * link cannot be given arbitrary Content-Type or Content-Disposition by
     * whoever shares it. Signed requests (headers or presigned) may use them
     * because the parameters are covered by the signature.
     *
     * @return the 400 response to send, or null when the request is fine
     */
    static HttpResponse<?> rejectAnonymousResponseOverrides(final HttpRequest<?> request, final String key) {
        final Object identity = request.getAttribute("s3.identity").orElse(null);
        if (identity != null && !"anonymous".equals(identity)) {
            return null;
        }
        for (final String[] mapping : RESPONSE_OVERRIDES) {
            if (request.getParameters().contains(mapping[0])) {
                return BucketController.s3Error(S3Xml.error("InvalidRequest",
                        "Request specific response headers cannot be used for anonymous GET requests.", key), 400);
            }
        }
        return null;
    }

    /**
     * Applies the {@code response-*} query parameters of GetObject, which let a
     * (typically presigned) download override the stored entity headers.
     */
    private static void applyResponseOverrides(
            final MutableHttpResponse<?> response, final HttpRequest<?> request) {
        for (final String[] mapping : RESPONSE_OVERRIDES) {
            final String value = request.getParameters().getFirst(mapping[0]).orElse(null);
            if (value == null || value.isEmpty()) continue;
            if ("Content-Type".equals(mapping[1])) {
                response.contentType(headerSafe(value));
            } else {
                // header() appends; the override must replace the stored value
                response.getHeaders().remove(mapping[1]);
                response.header(mapping[1], headerSafe(value));
            }
        }
    }

    /**
     * Makes a request-supplied string safe to echo as a response header: a
     * carriage return or line feed would otherwise let a client split the
     * response. Netty rejects such values anyway, but with a 500 rather than
     * a clean header.
     */
    static String headerSafe(final String value) {
        if (value == null) return null;
        final StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            final char c = value.charAt(i);
            if (c != '\r' && c != '\n') {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /** Returns true if {@code responseEtag} equals any of the ETags in the header value. */
    private static boolean etagMatches(final String responseEtag, final String headerValue) {
        if ("*".equals(headerValue.trim())) return responseEtag != null;
        if (responseEtag == null) return false;
        final String normResponse = unquote(responseEtag);
        for (final String candidate : headerValue.split(",")) {
            if (normResponse.equalsIgnoreCase(unquote(candidate))) return true;
        }
        return false;
    }

    private static String unquote(final String s) {
        if (s == null) return "";
        final String trimmed = s.trim();
        if (trimmed.startsWith("\"") && trimmed.endsWith("\"") && trimmed.length() >= 2) {
            return trimmed.substring(1, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static Instant parseHttpDate(final String value) {
        if (value == null || value.isEmpty()) return null;
        try {
            return Instant.from(RFC1123.parse(value));
        } catch (final DateTimeParseException ex) {
            return null;
        }
    }

    /** Limits a response stream to the requested inclusive byte range. */
    private static final class LimitedInputStream extends java.io.FilterInputStream {
        private long remaining;

        private LimitedInputStream(final InputStream delegate, final long remaining) {
            super(delegate);
            this.remaining = remaining;
        }

        @Override
        public int read() throws IOException {
            if (remaining == 0) return -1;
            final int value = in.read();
            if (value != -1) remaining--;
            return value;
        }

        @Override
        public int read(final byte[] buffer, final int offset, final int length) throws IOException {
            if (remaining == 0) return -1;
            final int read = in.read(buffer, offset, (int) Math.min(length, remaining));
            if (read > 0) remaining -= read;
            return read;
        }
    }

    /**
     * Parses a {@code Range: bytes=start-end} header value.
     *
     * @param rangeHeader the raw Range header value
     * @param totalLength total number of bytes in the object
     * @return {@code [start, end]} (inclusive, zero-based), or {@code null} if the range
     *         is not satisfiable or the syntax is unrecognised
     */
    static long[] parseRange(final String rangeHeader, final long totalLength) {
        if (rangeHeader == null || !rangeHeader.startsWith("bytes=") || totalLength <= 0) return null;
        final String spec = rangeHeader.substring("bytes=".length()).trim();
        final int dash = spec.indexOf('-');
        if (dash < 0) return null;
        try {
            final String startStr = spec.substring(0, dash).trim();
            final String endStr   = spec.substring(dash + 1).trim();
            long start, end;
            if (startStr.isEmpty()) {
                // Suffix range: bytes=-N (last N bytes)
                final long suffix = Long.parseLong(endStr);
                start = Math.max(0, totalLength - suffix);
                end   = totalLength - 1;
            } else {
                start = Long.parseLong(startStr);
                end   = endStr.isEmpty() ? totalLength - 1 : Long.parseLong(endStr);
            }
            if (start < 0 || start >= totalLength || end < start) return null;
            end = Math.min(end, totalLength - 1);
            return new long[]{start, end};
        } catch (final NumberFormatException ex) {
            return null;
        }
    }

    private static <T> MutableHttpResponse<T> objectHeaders(
            final MutableHttpResponse<T> response, final ObjectMetadata meta) {
        response.header("ETag", meta.etag());
        response.header("Last-Modified", RFC1123.format(meta.lastModified()));
        if (meta.size() >= 0) {
            response.header("Content-Length", String.valueOf(meta.size()));
        }
        if (meta.userMetadata() != null) {
            // Objects written before entity headers were stored separately may
            // carry a literal "Content-Encoding" entry here; it is emitted as-is.
            meta.userMetadata().forEach(response::header);
        }
        final ObjectMetadata.ContentHeaders headers = meta.contentHeaders();
        if (headers != null) {
            if (headers.cacheControl() != null) response.header("Cache-Control", headers.cacheControl());
            if (headers.contentDisposition() != null) response.header("Content-Disposition", headers.contentDisposition());
            if (headers.contentEncoding() != null) response.header("Content-Encoding", headers.contentEncoding());
            if (headers.contentLanguage() != null) response.header("Content-Language", headers.contentLanguage());
            if (headers.expires() != null) response.header("Expires", headers.expires());
        }
        return response;
    }

    /** Collects {@code x-amz-meta-*} headers, lower-cased; null when there are none. */
    private static Map<String, String> extractUserMetadata(final HttpRequest<?> request) {
        final var userMetadata = new HashMap<String, String>();
        request.getHeaders().forEachValue((name, value) -> {
            if (name.toLowerCase().startsWith("x-amz-meta-")) {
                userMetadata.put(name.toLowerCase(), value);
            }
        });
        return userMetadata.isEmpty() ? null : userMetadata;
    }

    /**
     * Reads the standard entity headers S3 stores with an object. Content-Encoding
     * is taken minus the aws-chunked transport token, which describes the
     * request framing rather than the object.
     */
    private static ObjectMetadata.ContentHeaders contentHeadersOf(final HttpRequest<?> request) {
        final var h = request.getHeaders();
        return ObjectMetadata.ContentHeaders.of(
                h.get("cache-control"),
                h.get("content-disposition"),
                storageContentEncoding(h.get("content-encoding")),
                h.get("content-language"),
                h.get("expires"));
    }

    /**
     * Parses an {@code x-amz-tagging} header ({@code k1=v1&k2=v2}, URL-encoded)
     * into a tag map. Returns null for an absent or empty header.
     *
     * @throws S3Exception InvalidTag when a pair has no key or a key repeats
     */
    static Map<String, String> parseTaggingHeader(final String header) {
        if (header == null || header.isBlank()) return null;
        final var tags = new java.util.LinkedHashMap<String, String>();
        for (final String pair : header.split("&")) {
            if (pair.isEmpty()) continue;
            final int eq = pair.indexOf('=');
            final String tagKey = URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8);
            final String tagValue = eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            if (tagKey.isEmpty()) {
                throw new S3Exception("InvalidTag", "The TagKey you have provided is invalid", 400);
            }
            if (tags.put(tagKey, tagValue) != null) {
                throw new S3Exception("InvalidTag", "Cannot provide multiple Tags with the same key", 400);
            }
        }
        if (tags.size() > 10) {
            throw new S3Exception("BadRequest", "Object tags cannot be greater than 10", 400);
        }
        return tags.isEmpty() ? null : tags;
    }

    private static Map<String, String> extractChecksums(final HttpRequest<?> request) {
        final var result = new HashMap<String, String>();
        request.getHeaders().forEachValue((name, value) -> {
            final String lower = name.toLowerCase();
            if (lower.startsWith("x-amz-checksum-")) {
                final String alg = lower.substring("x-amz-checksum-".length());
                result.put(alg, value);
            }
        });
        return result;
    }

    /** Removes the transport-only aws-chunked token while retaining object encodings. */
    static String storageContentEncoding(final String contentEncoding) {
        if (contentEncoding == null || contentEncoding.isBlank()) return null;
        final String result = java.util.Arrays.stream(contentEncoding.split(","))
                .map(String::trim)
                .filter(value -> !value.equalsIgnoreCase("aws-chunked"))
                .filter(value -> !value.isEmpty())
                .collect(java.util.stream.Collectors.joining(", "));
        return result.isEmpty() ? null : result;
    }
}
