package com.widyu.admin.application;

import com.widyu.admin.AdminAction;
import com.widyu.admin.dto.response.AdminPhotoLocationStripResponse;
import com.widyu.album.application.AlbumMediaPolicy;
import com.widyu.global.error.BusinessException;
import com.widyu.global.error.ErrorCode;
import com.widyu.global.infrastructure.s3.S3DirectUploadService;
import com.widyu.global.infrastructure.s3.S3DirectUploadService.ObjectPage;
import com.widyu.global.infrastructure.s3.S3DirectUploadService.StoredObject;
import com.widyu.global.util.PhotoLocationStripper;
import java.util.ArrayList;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 이미 저장된 사진에서 촬영 위치를 지우는 관리자 일괄 처리(LLD-0196 3절).
 * 기본은 세기만 하고(dry-run), apply=true일 때만 같은 키에 메타데이터를 보존해 덮어쓴다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AdminPhotoLocationService {

    /** 사진만 있는 경로. 영상(albums/videos/)은 크기가 커서 읽지 않는다. */
    static final List<String> ALLOWED_PREFIXES = List.of("albums/photos/", "medication-proof/", "profile/");
    private static final String AUDIT_TARGET_TYPE = "S3_PREFIX";
    /** 감사 로그 상세(500자)에 담을 prefix, startAfter 길이. S3 키는 1024바이트까지라 상세에서만 자른다. */
    private static final int AUDIT_KEY_LENGTH = 150;

    private final S3DirectUploadService s3DirectUploadService;
    private final AdminAuditLogService adminAuditLogService;

    public AdminPhotoLocationStripResponse stripLocations(String prefix, String startAfter, int limit, boolean apply) {
        validatePrefix(prefix);
        ObjectPage page = s3DirectUploadService.listObjects(prefix, startAfter, limit);

        Tally tally = new Tally();
        for (StoredObject object : page.objects()) {
            process(object, apply, tally);
        }

        boolean auditLogged = false;
        if (apply) {
            auditLogged = auditQuietly(prefix, startAfter, page.objects().size(), tally);
        }
        return AdminPhotoLocationStripResponse.of(
                apply, page.objects().size(), tally.skippedTooLarge, tally.withLocation, tally.overwritten,
                tally.failed, tally.malformed, page.nextStartAfter(), auditLogged);
    }

    /**
     * 사진은 이미 덮어썼으므로 감사 저장이 실패해도 응답은 돌려준다. 대신 이 페이지에서 덮어쓴 키를 WARN에 남겨
     * 운영자가 확인할 수 있게 하고, 응답의 auditLogged=false로 알린다. 키에는 좌표나 파일 내용이 없다.
     */
    private boolean auditQuietly(String prefix, String startAfter, int scanned, Tally tally) {
        try {
            adminAuditLogService.log(AdminAction.PHOTO_LOCATION_STRIP, AUDIT_TARGET_TYPE, null,
                    describe(prefix, startAfter, scanned, tally));
            return true;
        } catch (RuntimeException e) {
            log.warn("사진 촬영 위치 일괄 제거 감사 로그 저장 실패: prefix={}, overwritten={}, keys={}, errorType={}",
                    prefix, tally.overwritten, tally.overwrittenKeys, e.getClass().getSimpleName());
            return false;
        }
    }

    private void process(StoredObject object, boolean apply, Tally tally) {
        if (object.size() > AlbumMediaPolicy.MAX_PHOTO_BYTES) {
            tally.skippedTooLarge++;
            return;
        }
        try {
            S3DirectUploadService.DownloadedObject current = s3DirectUploadService.getObject(object.key());
            PhotoLocationStripper.Result result = PhotoLocationStripper.strip(current.bytes(), object.key());
            if (result.outcome() == PhotoLocationStripper.Outcome.MALFORMED) {
                tally.malformed++;
            }
            if (!result.stripped()) {
                return;
            }
            tally.withLocation++;
            if (!apply) {
                return;
            }
            // 검사한 본문의 ETag로 조건부 쓰기를 해, 그 사이 지워지거나 바뀐 사진을 되살리거나 덮지 않는다
            if (s3DirectUploadService.overwriteIfUnchanged(object.key(), current, result.bytes())) {
                tally.overwritten++;
                tally.overwrittenKeys.add(object.key());
                return;
            }
            log.warn("처리 중 바뀌거나 지워진 사진이라 덮어쓰지 않음: key={}", object.key());
            tally.failed++;
        } catch (RuntimeException e) {
            log.warn("사진 촬영 위치 일괄 제거 실패: key={}, errorType={}", object.key(), e.getClass().getSimpleName());
            tally.failed++;
        }
    }

    private void validatePrefix(String prefix) {
        if (prefix == null || ALLOWED_PREFIXES.stream().noneMatch(prefix::startsWith)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST,
                    "prefix는 " + String.join(", ", ALLOWED_PREFIXES) + " 중 하나로 시작해야 합니다.");
        }
    }

    private String describe(String prefix, String startAfter, int scanned, Tally tally) {
        return String.format("prefix=%s, startAfter=%s, scanned=%d, withLocation=%d, overwritten=%d, failed=%d",
                abbreviate(prefix), abbreviate(startAfter), scanned, tally.withLocation, tally.overwritten,
                tally.failed);
    }

    private String abbreviate(String key) {
        if (key == null || key.length() <= AUDIT_KEY_LENGTH) {
            return key;
        }
        return key.substring(0, AUDIT_KEY_LENGTH) + "...";
    }

    private static final class Tally {
        private int skippedTooLarge;
        private int withLocation;
        private int overwritten;
        private int failed;
        private int malformed;
        private final List<String> overwrittenKeys = new ArrayList<>();
    }
}
