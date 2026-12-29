package com.widyu.heart.controller;

import com.widyu.heart.application.Stage0RecordService;
import com.widyu.heart.controller.docs.AdminStage0RecordDocs;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/admin/stage0-records")
public class AdminStage0RecordController implements AdminStage0RecordDocs {

    private static final MediaType ZIP = MediaType.parseMediaType("application/zip");
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final DateTimeFormatter FILE_TIME = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmm");

    private final Stage0RecordService stage0RecordService;

    @Override
    @GetMapping
    public ResponseEntity<byte[]> download() {
        byte[] zip = stage0RecordService.zip();
        String fileName = "stage0_records_%s.zip".formatted(FILE_TIME.format(ZonedDateTime.now(KST)));
        return ResponseEntity.ok()
                .contentType(ZIP)
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment().filename(fileName).build().toString())
                .body(zip);
    }
}
