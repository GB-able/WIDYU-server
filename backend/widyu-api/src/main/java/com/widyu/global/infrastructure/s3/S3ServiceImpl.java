package com.widyu.global.infrastructure.s3;

import com.widyu.global.properties.S3Properties;
import com.widyu.global.error.BusinessException;
import com.widyu.global.error.ErrorCode;
import com.widyu.global.util.PhotoLocationStripper;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.io.IOException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectsRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectsResponse;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.ObjectIdentifier;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Error;

@Slf4j
@Service
@RequiredArgsConstructor
public class S3ServiceImpl implements S3Service {

    /** 바이트 올리기와 읽기 호출의 수와 시간(LLD-0228 5.5). SDK 안의 재시도는 한 번으로 센다. */
    public static final String REQUEST_METRIC = "s3.request";
    private static final String RESULT_OK = "ok";
    private static final String RESULT_ERROR = "error";

    private final S3Client s3Client;
    private final S3Properties s3Properties;
    private final MeterRegistry meterRegistry;

    @Override
    public String uploadFile(MultipartFile file, String filePath) {
        return uploadFile(file, filePath, file.getContentType());
    }

    @Override
    public String uploadFile(MultipartFile file, String filePath, String contentType) {
        try {
            PutObjectRequest putObjectRequest = PutObjectRequest.builder()
                    .bucket(s3Properties.s3().bucketName())
                    .key(filePath)
                    .contentType(contentType)
                    .build();

            s3Client.putObject(putObjectRequest, requestBody(file, filePath, contentType));

            String fileUrl = s3Properties.s3().baseUrl() + "/" + filePath;
            log.info("S3 파일 업로드 성공: {}", filePath);
            return fileUrl;

        } catch (IOException e) {
            log.error("S3 파일 업로드 실패: filePath={}, error={}", filePath, e.getMessage());
            throw new BusinessException(ErrorCode.FILE_UPLOAD_FAILED);
        }
    }

    /**
     * 사진은 촬영 위치를 지운 바이트로 올린다(LLD-0196). 사진 업로드 경로(프로필, 복약 인증, 앨범 multipart)가 모두 여기를 지난다.
     * 사진은 호출 전에 10MB 상한을 검사하므로 메모리로 읽는다.
     */
    private RequestBody requestBody(MultipartFile file, String filePath, String contentType) throws IOException {
        if (contentType != null && contentType.startsWith("image/")) {
            return RequestBody.fromBytes(PhotoLocationStripper.strip(file.getBytes(), filePath).bytes());
        }
        return RequestBody.fromInputStream(file.getInputStream(), file.getSize());
    }

    @Override
    public void uploadBytes(String objectKey, byte[] bytes, String contentType) {
        Timer.Sample sample = Timer.start(meterRegistry);
        String result = RESULT_ERROR;
        try {
            PutObjectRequest putObjectRequest = PutObjectRequest.builder()
                    .bucket(s3Properties.s3().bucketName())
                    .key(objectKey)
                    .contentType(contentType)
                    .overrideConfiguration(c -> c.apiCallTimeout(Duration.ofSeconds(5)))
                    .build();

            s3Client.putObject(putObjectRequest, RequestBody.fromBytes(bytes));
            result = RESULT_OK;
            log.info("S3 바이트 업로드 성공: objectKey={}, byteSize={}", objectKey, bytes.length);
        } catch (SdkException e) {
            log.error("S3 바이트 업로드 실패: objectKey={}, byteSize={}, errorType={}",
                    objectKey, bytes.length, e.getClass().getSimpleName());
            throw new BusinessException(ErrorCode.FILE_UPLOAD_FAILED);
        } finally {
            stop(sample, "put", result);
        }
    }

    @Override
    public byte[] downloadBytes(String objectKey) {
        Timer.Sample sample = Timer.start(meterRegistry);
        String result = RESULT_ERROR;
        try {
            GetObjectRequest getObjectRequest = GetObjectRequest.builder()
                    .bucket(s3Properties.s3().bucketName())
                    .key(objectKey)
                    .build();
            byte[] bytes = s3Client.getObjectAsBytes(getObjectRequest).asByteArray();
            result = RESULT_OK;
            return bytes;
        } catch (SdkException e) {
            log.error("S3 객체 읽기 실패: objectKey={}, errorType={}", objectKey, e.getClass().getSimpleName());
            throw new BusinessException(ErrorCode.FILE_UPLOAD_FAILED);
        } finally {
            stop(sample, "get", result);
        }
    }

    private void stop(Timer.Sample sample, String operation, String result) {
        sample.stop(meterRegistry.timer(REQUEST_METRIC, "op", operation, "result", result));
    }

    @Override
    public void uploadLocalFile(String objectKey, java.io.File file, String contentType) {
        try {
            PutObjectRequest putObjectRequest = PutObjectRequest.builder()
                    .bucket(s3Properties.s3().bucketName())
                    .key(objectKey)
                    .contentType(contentType)
                    .build();
            s3Client.putObject(putObjectRequest, RequestBody.fromFile(file));
            log.info("S3 파일 업로드 성공: objectKey={}, byteSize={}", objectKey, file.length());
        } catch (SdkException e) {
            log.error("S3 파일 업로드 실패: objectKey={}, errorType={}", objectKey, e.getClass().getSimpleName());
            throw new BusinessException(ErrorCode.FILE_UPLOAD_FAILED);
        }
    }

    @Override
    public boolean deleteFile(String fileUrl) {
        try {
            return deleteFileByKey(extractObjectKey(fileUrl)).deleted();
        } catch (Exception e) {
            log.error("S3 파일 삭제 실패: errorType={}", e.getClass().getSimpleName()); return false;
        }
    }
    @Override
    public S3DeleteResult deleteFileByKey(String fileName) {
        try {
            DeleteObjectRequest deleteObjectRequest = DeleteObjectRequest.builder()
                    .bucket(s3Properties.s3().bucketName())
                    .key(fileName)
                    .build();

            s3Client.deleteObject(deleteObjectRequest);
            log.info("S3 파일 삭제 성공");
            return S3DeleteResult.success();
        } catch (Exception e) {
            log.error("S3 파일 삭제 실패: errorType={}", e.getClass().getSimpleName());
            return S3DeleteResult.failure(e.getClass().getSimpleName());
        }
    }

    @Override
    public List<String> deleteFilesByKeys(List<String> objectKeys) {
        if (objectKeys.isEmpty()) {
            return List.of();
        }
        List<ObjectIdentifier> objects = objectKeys.stream()
                .map(key -> ObjectIdentifier.builder().key(key).build())
                .toList();
        // 보관 기간 정리는 이 호출 동안 실증 참가 기록을 잠근다. 참가 등록의 잠금 대기(기본 50초)보다 짧게 끊는다.
        DeleteObjectsResponse response = s3Client.deleteObjects(DeleteObjectsRequest.builder()
                .bucket(s3Properties.s3().bucketName())
                .delete(delete -> delete.quiet(true).objects(objects))
                .overrideConfiguration(c -> c.apiCallTimeout(Duration.ofSeconds(30)))
                .build());
        List<String> failedKeys = response.errors().stream().map(S3Error::key).toList();
        if (!failedKeys.isEmpty()) {
            // 키에는 회원 ID가 들어 있어 남기지 않는다.
            log.warn("S3 묶음 삭제 일부 실패: requested={}, failed={}, errorCode={}",
                    objectKeys.size(), failedKeys.size(), response.errors().get(0).code());
        }
        return failedKeys;
    }

    @Override
    public String extractObjectKey(String fileUrl) {
        return extractFileNameFromUrl(fileUrl);
    }

    @Override
    public String generateFilePath(String directory, String fileName) {
        String timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"));
        String uuid = UUID.randomUUID().toString().substring(0, 8);
        String extension = getFileExtension(fileName);
        
        return String.format("%s/%s_%s.%s", directory, timestamp, uuid, extension);
    }

    private String getFileExtension(String originalFilename) {
        if (originalFilename == null || !originalFilename.contains(".")) {
            return "unknown";
        }
        return originalFilename.substring(originalFilename.lastIndexOf(".") + 1);
    }

    private String extractFileNameFromUrl(String fileUrl) {
        String baseUrl = s3Properties.s3().baseUrl();
        if (fileUrl == null || !fileUrl.startsWith(baseUrl)) {
            throw new BusinessException(ErrorCode.INVALID_FILE_URL);
        }
        return fileUrl.substring(baseUrl.length() + 1);
    }
}
