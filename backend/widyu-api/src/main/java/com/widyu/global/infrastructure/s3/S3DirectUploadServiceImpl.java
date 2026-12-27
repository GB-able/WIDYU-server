package com.widyu.global.infrastructure.s3;

import com.widyu.global.error.BusinessException;
import com.widyu.global.error.ErrorCode;
import com.widyu.global.properties.S3Properties;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.AbortMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CompletedMultipartUpload;
import software.amazon.awssdk.services.s3.model.CompletedPart;
import software.amazon.awssdk.services.s3.model.CopyObjectRequest;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.UploadPartRequest;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest;
import software.amazon.awssdk.services.s3.presigner.model.PutObjectPresignRequest;
import software.amazon.awssdk.services.s3.presigner.model.UploadPartPresignRequest;

@Slf4j
@Service
public class S3DirectUploadServiceImpl implements S3DirectUploadService {

    private final S3Client s3Client;
    private final S3Presigner s3Presigner;
    private final S3Properties s3Properties;

    public S3DirectUploadServiceImpl(S3Client s3Client, @Lazy S3Presigner s3Presigner, S3Properties s3Properties) {
        this.s3Client = s3Client;
        this.s3Presigner = s3Presigner;
        this.s3Properties = s3Properties;
    }

    @Override
    public String presignPut(String objectKey, String contentType, long contentLength, Duration expiry) {
        PutObjectRequest putObjectRequest = PutObjectRequest.builder()
                .bucket(bucketName())
                .key(objectKey)
                .contentType(contentType)
                .contentLength(contentLength)
                .build();

        PutObjectPresignRequest presignRequest = PutObjectPresignRequest.builder()
                .signatureDuration(expiry)
                .putObjectRequest(putObjectRequest)
                .build();

        return s3Presigner.presignPutObject(presignRequest).url().toString();
    }

    @Override
    public String presignGet(String objectKey, Duration expiry) {
        GetObjectRequest getObjectRequest = GetObjectRequest.builder()
                .bucket(bucketName())
                .key(objectKey)
                .build();

        GetObjectPresignRequest presignRequest = GetObjectPresignRequest.builder()
                .signatureDuration(expiry)
                .getObjectRequest(getObjectRequest)
                .build();

        return s3Presigner.presignGetObject(presignRequest).url().toString();
    }

    @Override
    public String createMultipartUpload(String objectKey, String contentType) {
        CreateMultipartUploadRequest request = CreateMultipartUploadRequest.builder()
                .bucket(bucketName())
                .key(objectKey)
                .contentType(contentType)
                .build();

        return s3Client.createMultipartUpload(request).uploadId();
    }

    @Override
    public String presignUploadPart(String objectKey, String uploadId, int partNumber, Duration expiry) {
        UploadPartRequest uploadPartRequest = UploadPartRequest.builder()
                .bucket(bucketName())
                .key(objectKey)
                .uploadId(uploadId)
                .partNumber(partNumber)
                .build();

        UploadPartPresignRequest presignRequest = UploadPartPresignRequest.builder()
                .signatureDuration(expiry)
                .uploadPartRequest(uploadPartRequest)
                .build();

        return s3Presigner.presignUploadPart(presignRequest).url().toString();
    }

    @Override
    public void completeMultipartUpload(String objectKey, String uploadId, List<PartETag> parts) {
        List<CompletedPart> completedParts = parts.stream()
                .sorted(Comparator.comparingInt(PartETag::partNumber))
                .map(part -> CompletedPart.builder()
                        .partNumber(part.partNumber())
                        .eTag(part.eTag())
                        .build())
                .toList();

        CompleteMultipartUploadRequest request = CompleteMultipartUploadRequest.builder()
                .bucket(bucketName())
                .key(objectKey)
                .uploadId(uploadId)
                .multipartUpload(CompletedMultipartUpload.builder().parts(completedParts).build())
                .build();

        s3Client.completeMultipartUpload(request);
        log.info("S3 multipart 업로드 완료: key={}, parts={}", objectKey, completedParts.size());
    }

    @Override
    public void abortMultipartUpload(String objectKey, String uploadId) {
        AbortMultipartUploadRequest request = AbortMultipartUploadRequest.builder()
                .bucket(bucketName())
                .key(objectKey)
                .uploadId(uploadId)
                .build();

        s3Client.abortMultipartUpload(request);
        log.info("S3 multipart 업로드 중단: key={}", objectKey);
    }

    @Override
    public Optional<ObjectMetadata> headObject(String objectKey) {
        try {
            HeadObjectRequest request = HeadObjectRequest.builder()
                    .bucket(bucketName())
                    .key(objectKey)
                    .build();

            HeadObjectResponse response = s3Client.headObject(request);
            return Optional.of(new ObjectMetadata(response.contentLength(), response.contentType()));
        } catch (NoSuchKeyException e) {
            return Optional.empty();
        } catch (S3Exception e) {
            // HEAD 응답에는 에러 본문이 없어 404가 NoSuchKeyException으로 매핑되지 않을 수 있다
            if (e.statusCode() == 404) {
                return Optional.empty();
            }
            throw e;
        }
    }

    @Override
    public String copyObjectIfMatch(String sourceKey, String destinationKey, String sourceETag) {
        CopyObjectRequest request = CopyObjectRequest.builder()
                .sourceBucket(bucketName())
                .sourceKey(sourceKey)
                .copySourceIfMatch(sourceETag)
                .destinationBucket(bucketName())
                .destinationKey(destinationKey)
                .build();

        s3Client.copyObject(request);
        return s3Properties.s3().baseUrl() + "/" + destinationKey;
    }

    @Override
    public DownloadedObject getObject(String objectKey) {
        ResponseBytes<GetObjectResponse> response = s3Client.getObjectAsBytes(GetObjectRequest.builder()
                .bucket(bucketName())
                .key(objectKey)
                .build());
        GetObjectResponse object = response.response();
        StoredHeaders headers = new StoredHeaders(object.contentType(), object.cacheControl(),
                object.contentDisposition(), object.contentEncoding(), object.contentLanguage(), object.metadata());
        return new DownloadedObject(response.asByteArray(), object.eTag(), headers);
    }

    @Override
    public String putObject(String destinationKey, byte[] body, StoredHeaders headers) {
        putWithHeaders(destinationKey, body, headers, null);
        return s3Properties.s3().baseUrl() + "/" + destinationKey;
    }

    /**
     * If-Match(ETag)는 본문이 바뀐 경우만 막는다. 같은 본문에서 Cache-Control 등 헤더만 바뀌면 ETag가 같아
     * GET 당시 헤더로 덮어쓴다. 헤더 변경을 직렬화하는 장치는 두지 않았으므로 일괄 실행 중에는 해당 경로의
     * 헤더를 바꾸지 않는다(LLD-0196 5.3).
     */
    @Override
    public boolean overwriteIfUnchanged(String objectKey, DownloadedObject source, byte[] body) {
        try {
            putWithHeaders(objectKey, body, source.headers(), source.eTag());
            return true;
        } catch (NoSuchKeyException e) {
            return false;
        } catch (S3Exception e) {
            // 404: 그 사이 지워짐, 412: 그 사이 바뀜, 409: 같은 키에 동시 쓰기
            if (e.statusCode() == 404 || e.statusCode() == 412 || e.statusCode() == 409) {
                return false;
            }
            throw e;
        }
    }

    @Override
    public ObjectPage listObjects(String prefix, String startAfter, int maxKeys) {
        ListObjectsV2Request request = ListObjectsV2Request.builder()
                .bucket(bucketName())
                .prefix(prefix)
                .startAfter(startAfter)
                .maxKeys(maxKeys)
                .build();

        ListObjectsV2Response response = s3Client.listObjectsV2(request);
        List<StoredObject> objects = response.contents().stream()
                .map(object -> new StoredObject(object.key(), object.size()))
                .toList();
        String nextStartAfter = null;
        if (Boolean.TRUE.equals(response.isTruncated()) && !objects.isEmpty()) {
            nextStartAfter = objects.get(objects.size() - 1).key();
        }
        return new ObjectPage(objects, nextStartAfter);
    }

    /**
     * ifMatch가 있으면 S3 조건부 쓰기(If-Match)로 그 ETag일 때만 쓴다. SDK 2.21에는 필드가 없어 서명되는 요청 헤더로 넣는다.
     * ponytail: SDK를 PutObjectRequest.ifMatch가 있는 버전으로 올리면 그 필드로 바꾼다
     */
    private void putWithHeaders(String destinationKey, byte[] body, StoredHeaders headers, String ifMatch) {
        PutObjectRequest.Builder builder = PutObjectRequest.builder()
                .bucket(bucketName())
                .key(destinationKey)
                .contentType(headers.contentType())
                .cacheControl(headers.cacheControl())
                .contentDisposition(headers.contentDisposition())
                .contentEncoding(headers.contentEncoding())
                .contentLanguage(headers.contentLanguage())
                .metadata(headers.metadata());
        if (ifMatch != null) {
            builder.overrideConfiguration(config -> config.putHeader("If-Match", ifMatch));
        }

        s3Client.putObject(builder.build(), RequestBody.fromBytes(body));
    }

    @Override
    public void deleteObject(String objectKey) {
        DeleteObjectRequest request = DeleteObjectRequest.builder()
                .bucket(bucketName())
                .key(objectKey)
                .build();

        s3Client.deleteObject(request);
    }

    @Override
    public File downloadToTempFile(String objectKey) {
        Path tempPath = null;
        try {
            tempPath = Files.createTempFile("staged_" + UUID.randomUUID(), extensionSuffix(objectKey));
            Files.delete(tempPath);

            GetObjectRequest request = GetObjectRequest.builder()
                    .bucket(bucketName())
                    .key(objectKey)
                    .build();

            s3Client.getObject(request, tempPath);
            return tempPath.toFile();
        } catch (Exception e) {
            // 다운로드 중 실패하면 부분 파일이 남을 수 있으므로 호출자에게 전달되기 전에 정리한다
            deletePartialFileQuietly(tempPath);
            log.error("S3 객체 다운로드 실패: key={}, error={}", objectKey, e.getMessage());
            throw new BusinessException(ErrorCode.FILE_UPLOAD_FAILED);
        }
    }

    private void deletePartialFileQuietly(Path tempPath) {
        if (tempPath == null) {
            return;
        }
        try {
            Files.deleteIfExists(tempPath);
        } catch (IOException e) {
            log.warn("부분 다운로드 파일 삭제 실패: path={}, error={}", tempPath, e.getMessage());
        }
    }

    private String bucketName() {
        return s3Properties.s3().bucketName();
    }

    private String extensionSuffix(String objectKey) {
        int extensionIndex = objectKey.lastIndexOf('.');
        if (extensionIndex < 0) {
            return "";
        }
        return objectKey.substring(extensionIndex);
    }
}
