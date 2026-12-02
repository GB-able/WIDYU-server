package com.widyu.global.infrastructure.s3;

import java.util.List;
import org.springframework.web.multipart.MultipartFile;

public interface S3Service {
    /**
     * Content-Type이 image/로 시작하면 지원 형식(JPEG, HEIC/HEIF, PNG, WebP)에서 촬영 위치(EXIF GPS, XMP GPS) 제거를 시도한다(LLD-0196).
     * 지원하지 않는 형식이거나 구조를 해석하지 못하면 업로드를 막지 않고 원본을 저장하므로 GPS가 남을 수 있다.
     */
    String uploadFile(MultipartFile file, String filePath);
    /** 클라이언트 Content-Type 대신 서버가 검증한 형식으로 저장한다(LLD-0150). */
    String uploadFile(MultipartFile file, String filePath, String contentType);
    /** 메모리 위의 바이트를 지정한 키에 그대로 올린다(LLD-0041). 같은 키의 재전송은 덮어쓴다. */
    void uploadBytes(String objectKey, byte[] bytes, String contentType);
    /** 저장한 원문 바이트를 그대로 읽는다(LLD-0050 내보내기 재조립). */
    byte[] downloadBytes(String objectKey);
    /** 큰 파일은 메모리에 올리지 않고 파일 그대로 올린다(zip). */
    void uploadLocalFile(String objectKey, java.io.File file, String contentType);
    String generateFilePath(String directory, String fileName);
    boolean deleteFile(String url);
    S3DeleteResult deleteFileByKey(String objectKey);
    /**
     * 키 1,000개 이하를 DeleteObjects 한 번으로 지우고 지우지 못한 키를 돌려준다(LLD-0136 5.5).
     * 없는 키도 S3는 지운 것으로 답한다. 호출 자체가 실패하면 예외를 던진다.
     */
    List<String> deleteFilesByKeys(List<String> objectKeys);
    String extractObjectKey(String url);
}
