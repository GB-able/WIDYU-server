package com.widyu.fcm.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.widyu.fcm.NotificationContracts;
import com.widyu.fcm.NotificationContracts.EnvelopeRule;
import com.widyu.fcm.NotificationContracts.KeyRule;
import com.widyu.fcm.NotificationContracts.NotificationContract;
import com.widyu.fcm.NotificationContracts.Recipient;
import com.widyu.fcm.NotificationType;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 알림 계약을 docs/contracts/fcm-contract.json으로 내보내고, 코드와 파일이 다르면 실패한다(LLD-0198 3.2, AC3).
 * 계약을 바꿨다면 CONTRACT_UPDATE=1 ./gradlew :backend:widyu-api:test --rerun --tests '*NotificationContractExportTest'로
 * 갱신한다. 계약 파일만 바뀌면 Gradle이 테스트를 건너뛸 수 있어 --rerun을 붙인다.
 */
class NotificationContractExportTest {

    private static final Path FILE = Path.of("../../docs/contracts/fcm-contract.json");

    @Test
    @DisplayName("알림 계약을 바꾸면 내보낸 계약 파일도 같이 갱신해야 한다")
    void 알림_계약을_바꾸면_계약_파일도_갱신해야_한다() throws IOException {
        // given
        String exported = export();

        // when
        if ("1".equals(System.getenv("CONTRACT_UPDATE"))) {
            Files.createDirectories(FILE.getParent());
            Files.writeString(FILE, exported, StandardCharsets.UTF_8);
        }
        String saved = "";
        if (Files.exists(FILE)) {
            saved = Files.readString(FILE, StandardCharsets.UTF_8);
        }

        // then
        assertThat(saved)
                .as("계약 파일이 코드와 다릅니다. CONTRACT_UPDATE=1로 테스트를 돌려 갱신하세요")
                .isEqualTo(exported);
    }

    static String export() throws IOException {
        Map<String, Object> envelope = new TreeMap<>();
        for (Map.Entry<String, EnvelopeRule> entry : NotificationContracts.ENVELOPE.entrySet()) {
            EnvelopeRule rule = entry.getValue();
            envelope.put(entry.getKey(), compact(Map.of("presence", rule.presence(), "stage", rule.stage()),
                    rule.condition(), null));
        }
        Map<String, Object> types = new TreeMap<>();
        for (NotificationType type : NotificationType.values()) {
            NotificationContract contract = NotificationContracts.of(type);
            Map<String, Object> keys = new TreeMap<>();
            for (Map.Entry<String, KeyRule> key : contract.keys().entrySet()) {
                KeyRule rule = key.getValue();
                keys.put(key.getKey(), compact(Map.of("presence", rule.presence(), "idKind", rule.idKind()),
                        rule.condition(), rule.only()));
            }
            Map<String, Object> deepLinks = new TreeMap<>();
            for (Recipient recipient : new TreeSet<>(contract.recipients())) {
                deepLinks.put(recipient.name(), new TreeSet<>(NotificationContracts.deepLinks(type, recipient)));
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("recipients", new TreeSet<>(contract.recipients()));
            item.put("delivery", type.deliveryMode());
            item.put("priority", type.priority());
            item.put("presentation", type.foregroundPresentation());
            item.put("channel", FcmHttpTransport.channelOf(type));
            item.put("appMustHandle", NotificationContracts.appMustHandle(type));
            item.put("deepLinks", deepLinks);
            item.put("keys", keys);
            types.put(type.name(), item);
        }
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("version", 1);
        root.put("envelope", envelope);
        root.put("types", types);
        root.put("knownViolations", new TreeMap<>(NotificationContracts.KNOWN_VIOLATIONS));
        return new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT)
                .writeValueAsString(root).replace("\r\n", "\n") + "\n";
    }

    private static Map<String, Object> compact(Map<String, Object> base, String condition, Recipient only) {
        Map<String, Object> value = new TreeMap<>(base);
        if (condition != null) {
            value.put("condition", condition);
        }
        if (only != null) {
            value.put("only", only);
        }
        return value;
    }
}
