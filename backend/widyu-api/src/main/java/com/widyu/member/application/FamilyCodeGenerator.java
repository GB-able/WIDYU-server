package com.widyu.member.application;

import com.widyu.global.error.BusinessException;
import com.widyu.global.error.ErrorCode;
import java.security.SecureRandom;
import java.util.function.Predicate;

/** 가족 코드(6자리 영문 대문자, 숫자)를 만든다. 가족 생성과 보호자 내보내기 뒤 코드 재발급이 같이 쓴다. */
public final class FamilyCodeGenerator {

    private static final String FAMILY_CODE_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
    private static final int FAMILY_CODE_LENGTH = 6;
    private static final int FAMILY_CODE_MAX_ATTEMPTS = 5;
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private FamilyCodeGenerator() {
    }

    public static String generateUnique(Predicate<String> alreadyUsed) {
        for (int attempt = 0; attempt < FAMILY_CODE_MAX_ATTEMPTS; attempt++) {
            String code = generateCode();
            if (!alreadyUsed.test(code)) {
                return code;
            }
        }
        throw new BusinessException(ErrorCode.FAMILY_CODE_GENERATION_FAILED);
    }

    private static String generateCode() {
        StringBuilder sb = new StringBuilder(FAMILY_CODE_LENGTH);
        for (int i = 0; i < FAMILY_CODE_LENGTH; i++) {
            sb.append(FAMILY_CODE_CHARS.charAt(SECURE_RANDOM.nextInt(FAMILY_CODE_CHARS.length())));
        }
        return sb.toString();
    }
}
