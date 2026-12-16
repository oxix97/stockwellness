package org.stockwellness.global.security.userinfo.kakao;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;

public record KakaoOAuth2Response(
        Long id,
        Map<String, Object> properties,
        KakaoAccount kakaoAccount
) {
    private static final int MAX_NICKNAME_LENGTH = 20;

    public static KakaoOAuth2Response from(Map<String, Object> attributes) {
        if (attributes == null) {
            throw missingIdException(null);
        }
        Long id = parseId(attributes.get("id"));
        Map<String, Object> extractedProperties = extractMap(attributes.get("properties"));
        Map<String, Object> properties = extractedProperties.isEmpty()
                ? Map.of()
                : Collections.unmodifiableMap(extractedProperties);
        KakaoAccount kakaoAccount = KakaoAccount.from(extractMap(attributes.get("kakao_account")));
        return new KakaoOAuth2Response(id, properties, kakaoAccount);
    }

    public String email() {
        return this.kakaoAccount == null ? null : this.kakaoAccount.email();
    }

    public String nickname() {
        String candidate = this.kakaoAccount == null ? null : this.kakaoAccount.nickname();
        if (candidate == null && this.properties != null) {
            candidate = extractText(this.properties.get("nickname"));
        }
        if (candidate == null) {
            candidate = "kakao_" + this.id;
        }
        return normalizeNickname(candidate);
    }

    private static Long parseId(Object rawId) {
        if (rawId == null) {
            throw missingIdException(null);
        }
        if (rawId instanceof Long value) {
            return value;
        }
        if (rawId instanceof Integer value) {
            return value.longValue();
        }
        String text = rawId.toString().trim();
        if (text.isEmpty()) {
            throw missingIdException(null);
        }
        try {
            return Long.valueOf(text);
        } catch (NumberFormatException e) {
            throw missingIdException(e);
        }
    }

    private static OAuth2AuthenticationException missingIdException(Throwable cause) {
        OAuth2Error error = new OAuth2Error("kakao_id_missing");
        String message = "카카오 사용자 식별자(id)가 없거나 올바르지 않습니다.";
        return cause == null
                ? new OAuth2AuthenticationException(error, message)
                : new OAuth2AuthenticationException(error, message, cause);
    }

    private static String normalizeNickname(String candidate) {
        String trimmed = candidate.trim();
        if (trimmed.length() <= MAX_NICKNAME_LENGTH) {
            return trimmed;
        }
        int endIndex = MAX_NICKNAME_LENGTH;
        if (Character.isHighSurrogate(trimmed.charAt(endIndex - 1))) {
            endIndex--;
        }
        return trimmed.substring(0, endIndex).trim();
    }

    private static String extractText(Object value) {
        if (value == null) {
            return null;
        }
        String text = value.toString().trim();
        return text.isEmpty() ? null : text;
    }

    private static Map<String, Object> extractMap(Object raw) {
        if (!(raw instanceof Map<?, ?> rawMap) || rawMap.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> copied = new HashMap<>(rawMap.size());
        for (Map.Entry<?, ?> entry : rawMap.entrySet()) {
            if (entry.getKey() != null) {
                copied.put(entry.getKey().toString(), entry.getValue());
            }
        }
        return copied;
    }
}