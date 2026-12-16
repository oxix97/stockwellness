package org.stockwellness.global.security.userinfo.kakao;

import java.util.HashMap;
import java.util.Map;

public record KakaoAccount(
        Boolean profileNicknameNeedsAgreement,
        Profile profile,
        Boolean hasEmail,
        Boolean emailNeedsAgreement,
        Boolean isEmailValid,
        Boolean isEmailVerified,
        String email
) {
    public record Profile(String nickname) {
        public static Profile from(Map<String, Object> attributes) {
            if (attributes == null) {
                return new Profile(null);
            }
            return new Profile(extractText(attributes.get("nickname")));
        }
    }

    public static KakaoAccount from(Map<String, Object> attributes) {
        if (attributes == null) {
            return new KakaoAccount(null, new Profile(null), null, null, null, null, null);
        }
        return new KakaoAccount(
                extractBoolean(attributes.get("profile_nickname_needs_agreement")),
                Profile.from(extractMap(attributes.get("profile"))),
                extractBoolean(attributes.get("has_email")),
                extractBoolean(attributes.get("email_needs_agreement")),
                extractBoolean(attributes.get("is_email_valid")),
                extractBoolean(attributes.get("is_email_verified")),
                extractText(attributes.get("email"))
        );
    }

    public String nickname() {
        return this.profile == null ? null : this.profile.nickname();
    }

    private static String extractText(Object value) {
        if (value == null) {
            return null;
        }
        String text = value.toString().trim();
        return text.isEmpty() ? null : text;
    }

    private static Boolean extractBoolean(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Boolean booleanValue) {
            return booleanValue;
        }
        String text = value.toString().trim();
        return text.isEmpty() ? null : Boolean.valueOf(text);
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