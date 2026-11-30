package com.widyu.global.infrastructure.s3;

import java.io.File;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * Presigned URL 기반 S3 직접 업로드(발급·완료·검증·정리)를 지원하는 서비스
 */
public interface S3DirectUploadService {

    record PartETag(int partNumber, String eTag) {
    }

    record ObjectMetadata(long contentLength, String contentType) {
    }

    /** 저장 객체의 표시 헤더. 본문을 바꿔 쓸 때 그대로 옮긴다. */
    record StoredHeaders(String contentType, String cacheControl, String contentDisposition,
                         String contentEncoding, String contentLanguage, java.util.Map<String, String> metadata) {
    }

    /** 본문, 그 본문의 ETag, 같은 GET 응답의 헤더. */
    record DownloadedObject(byte[] bytes, String eTag, StoredHeaders headers) {
    }

    record StoredObject(String key, long size) {
    }

    /** nextStartAfter는 더 읽을 객체가 없으면 null이다. */
    record ObjectPage(List<StoredObject> objects, String nextStartAfter) {
    }

    String presignPut(String objectKey, String contentType, long contentLength, Duration expiry);

    /** 내보내기 zip 다운로드용 presigned GET(LLD-0050 5.8). */
    String presignGet(String objectKey, Duration expiry);

    String createMultipartUpload(String objectKey, String contentType);

    String presignUploadPart(String objectKey, String uploadId, int partNumber, Duration expiry);

    void completeMultipartUpload(String objectKey, String uploadId, List<PartETag> parts);

    void abortMultipartUpload(String objectKey, String uploadId);

    Optional<ObjectMetadata> headObject(String objectKey);

    /** 원본 ETag가 sourceETag와 같을 때만 복사한다. 다르면 S3가 412로 거절해 예외가 난다(LLD-0196). */
    String copyObjectIfMatch(String sourceKey, String destinationKey, String sourceETag);

    /** 본문과 그 본문의 ETag를 함께 읽는다. 읽은 본문을 검사한 뒤 같은 객체만 복사하는 데 쓴다. */
    DownloadedObject getObject(String objectKey);

    /** 읽어 둔 원본의 헤더(Content-Type, Cache-Control 등)를 그대로 실어 본문만 바꿔 쓴다(LLD-0196). */
    String putObject(String destinationKey, byte[] body, StoredHeaders headers);

    /** 같은 키를 바꾼 본문으로 덮어쓴다. 지금 ETag가 source의 ETag와 다르거나 객체가 없으면 S3가 거절하고 false다. */
    boolean overwriteIfUnchanged(String objectKey, DownloadedObject source, byte[] body);

    /** 키 사전순으로 startAfter 다음부터 최대 maxKeys개를 돌려준다. */
    ObjectPage listObjects(String prefix, String startAfter, int maxKeys);

    void deleteObject(String objectKey);

    File downloadToTempFile(String objectKey);
}
