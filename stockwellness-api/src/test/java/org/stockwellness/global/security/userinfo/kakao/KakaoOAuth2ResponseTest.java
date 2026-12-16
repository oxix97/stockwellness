package org.stockwellness.global.security.userinfo.kakao;

import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("Kakao OAuth2 응답 파싱 단위 테스트")
class KakaoOAuth2ResponseTest {

    @Test
    @DisplayName("정상적인 카카오 응답을 파싱하면 기존과 동일하게 id, email, nickname, 플래그를 반환한다")
    void parses_valid_kakao_response() {
        Map<String, Object> profile = Map.of("nickname", "주식고수");
        Map<String, Object> kakaoAccount = new HashMap<>();
        kakaoAccount.put("profile_nickname_needs_agreement", false);
        kakaoAccount.put("profile", profile);
        kakaoAccount.put("has_email", true);
        kakaoAccount.put("email_needs_agreement", false);
        kakaoAccount.put("is_email_valid", true);
        kakaoAccount.put("is_email_verified", true);
        kakaoAccount.put("email", "user@kakao.com");

        Map<String, Object> attributes = Map.of(
                "id", 123456789L,
                "properties", Map.of("nickname", "보조닉네임"),
                "kakao_account", kakaoAccount
        );

        KakaoOAuth2Response response = KakaoOAuth2Response.from(attributes);

        assertThat(response.id()).isEqualTo(123456789L);
        assertThat(response.email()).isEqualTo("user@kakao.com");
        assertThat(response.nickname()).isEqualTo("주식고수");
        assertThat(response.kakaoAccount().profileNicknameNeedsAgreement()).isFalse();
        assertThat(response.kakaoAccount().hasEmail()).isTrue();
        assertThat(response.kakaoAccount().emailNeedsAgreement()).isFalse();
        assertThat(response.kakaoAccount().isEmailValid()).isTrue();
        assertThat(response.kakaoAccount().isEmailVerified()).isTrue();
    }

    @Nested
    @DisplayName("kakao_account 누락 및 비정상 타입 처리")
    class MissingKakaoAccount {

        @Test
        @DisplayName("kakao_account 키가 없으면 NPE 없이 파싱하고 email은 null, nickname은 properties.nickname을 사용한다")
        void missing_kakao_account_key_uses_properties_nickname() {
            Map<String, Object> attributes = Map.of(
                    "id", 42L,
                    "properties", Map.of("nickname", "프로퍼티닉네임")
            );

            KakaoOAuth2Response response = KakaoOAuth2Response.from(attributes);

            assertThat(response.email()).isNull();
            assertThat(response.nickname()).isEqualTo("프로퍼티닉네임");
        }

        @Test
        @DisplayName("kakao_account 값이 null이거나 빈 맵이거나 Map이 아니어도 NPE 없이 파싱한다")
        void null_or_empty_or_invalid_kakao_account_falls_back_safely() {
            Map<String, Object> withNull = new HashMap<>();
            withNull.put("id", 77L);
            withNull.put("kakao_account", null);

            Map<String, Object> withEmpty = Map.of(
                    "id", 78L,
                    "kakao_account", Map.of()
            );

            Map<String, Object> withInvalidType = Map.of(
                    "id", 79L,
                    "kakao_account", "unexpected-string"
            );

            KakaoOAuth2Response nullResponse = KakaoOAuth2Response.from(withNull);
            KakaoOAuth2Response emptyResponse = KakaoOAuth2Response.from(withEmpty);
            KakaoOAuth2Response invalidResponse = KakaoOAuth2Response.from(withInvalidType);

            assertThat(nullResponse.email()).isNull();
            assertThat(nullResponse.nickname()).isEqualTo("kakao_77");
            assertThat(emptyResponse.email()).isNull();
            assertThat(emptyResponse.nickname()).isEqualTo("kakao_78");
            assertThat(invalidResponse.email()).isNull();
            assertThat(invalidResponse.nickname()).isEqualTo("kakao_79");
        }
    }

    @Nested
    @DisplayName("profile 및 nickname 폴백/절단 처리")
    class NicknameFallbackAndTruncation {

        @Test
        @DisplayName("profile이 null이거나 Map이 아니면 properties.nickname을 사용한다")
        void null_or_invalid_profile_uses_properties_nickname() {
            Map<String, Object> accountWithNullProfile = new HashMap<>();
            accountWithNullProfile.put("email", "user@kakao.com");
            accountWithNullProfile.put("profile", null);

            KakaoOAuth2Response nullProfileResponse = KakaoOAuth2Response.from(Map.of(
                    "id", 101L,
                    "properties", Map.of("nickname", "보조닉네임"),
                    "kakao_account", accountWithNullProfile
            ));

            KakaoOAuth2Response nonMapProfileResponse = KakaoOAuth2Response.from(Map.of(
                    "id", 102L,
                    "properties", Map.of("nickname", "보조닉네임2"),
                    "kakao_account", Map.of("email", "user@kakao.com", "profile", "not-a-map")
            ));

            assertThat(nullProfileResponse.nickname()).isEqualTo("보조닉네임");
            assertThat(nonMapProfileResponse.nickname()).isEqualTo("보조닉네임2");
        }

        @Test
        @DisplayName("profile.nickname이 null 또는 공백이면 properties.nickname을 사용한다")
        void null_or_blank_profile_nickname_uses_properties_nickname() {
            Map<String, Object> profileWithNull = new HashMap<>();
            profileWithNull.put("nickname", null);

            KakaoOAuth2Response nullNickname = KakaoOAuth2Response.from(Map.of(
                    "id", 201L,
                    "properties", Map.of("nickname", "카카오프로퍼티"),
                    "kakao_account", Map.of("email", "user@kakao.com", "profile", profileWithNull)
            ));

            KakaoOAuth2Response blankNickname = KakaoOAuth2Response.from(Map.of(
                    "id", 202L,
                    "properties", Map.of("nickname", "공백대체닉네임"),
                    "kakao_account", Map.of("email", "user@kakao.com", "profile", Map.of("nickname", "   "))
            ));

            assertThat(nullNickname.nickname()).isEqualTo("카카오프로퍼티");
            assertThat(blankNickname.nickname()).isEqualTo("공백대체닉네임");
        }

        @Test
        @DisplayName("profile.nickname과 properties.nickname이 모두 없으면 kakao_{id} 폴백을 사용하고 20자 이내로 절단한다")
        void missing_all_nicknames_uses_deterministic_fallback_within_20_chars() {
            Map<String, Object> propsWithNull = new HashMap<>();
            propsWithNull.put("nickname", null);
            Map<String, Object> account = new HashMap<>();
            account.put("email", "user@kakao.com");
            account.put("profile", null);

            KakaoOAuth2Response shortIdResponse = KakaoOAuth2Response.from(Map.of(
                    "id", 9988L,
                    "properties", propsWithNull,
                    "kakao_account", account
            ));

            KakaoOAuth2Response longIdResponse = KakaoOAuth2Response.from(Map.of(
                    "id", 1234567890123456789L,
                    "kakao_account", Map.of("email", "user@kakao.com")
            ));

            assertThat(shortIdResponse.nickname())
                    .isEqualTo("kakao_9988")
                    .isNotEqualTo("null");
            assertThat(longIdResponse.nickname())
                    .hasSize(20)
                    .isEqualTo("kakao_12345678901234");
        }

        @Test
        @DisplayName("닉네임이 20자를 초과하면 앞뒤 공백 제거 후 20자 이내로 절단한다")
        void truncates_nickname_exceeding_20_characters_after_trim() {
            KakaoOAuth2Response fromProfile = KakaoOAuth2Response.from(Map.of(
                    "id", 301L,
                    "kakao_account", Map.of(
                            "email", "user@kakao.com",
                            "profile", Map.of("nickname", "   1234567890123456789012345   ")
                    )
            ));

            KakaoOAuth2Response fromProperties = KakaoOAuth2Response.from(Map.of(
                    "id", 302L,
                    "properties", Map.of("nickname", " 가나다라마바사아자차카타파하가나다라마바사아 "),
                    "kakao_account", Map.of("email", "user@kakao.com")
            ));

            assertThat(fromProfile.nickname())
                    .hasSize(20)
                    .isEqualTo("12345678901234567890");
            assertThat(fromProperties.nickname())
                    .hasSize(20)
                    .isEqualTo("가나다라마바사아자차카타파하가나다라마바");
        }
    }

    @Nested
    @DisplayName("email null/공백 및 id 누락/비숫자 처리")
    class EmailAndIdValidation {

        @Test
        @DisplayName("email이 null이거나 공백이면 'null' 문자열이 아니라 null을 반환한다")
        void null_or_blank_email_returns_null() {
            Map<String, Object> accountWithNullEmail = new HashMap<>();
            accountWithNullEmail.put("email", null);

            KakaoOAuth2Response nullEmail = KakaoOAuth2Response.from(Map.of(
                    "id", 401L,
                    "kakao_account", accountWithNullEmail
            ));
            KakaoOAuth2Response blankEmail = KakaoOAuth2Response.from(Map.of(
                    "id", 402L,
                    "kakao_account", Map.of("email", "   ")
            ));

            assertThat(nullEmail.email()).isNull();
            assertThat(blankEmail.email()).isNull();
        }

        @Test
        @DisplayName("id가 없거나 null이거나 숫자로 변환할 수 없으면 kakao_id_missing OAuth2AuthenticationException을 발생시킨다")
        void missing_or_non_numeric_id_throws_oauth2_authentication_exception() {
            Map<String, Object> nullId = new HashMap<>();
            nullId.put("id", null);

            assertThatThrownBy(() -> KakaoOAuth2Response.from(null))
                    .isInstanceOf(OAuth2AuthenticationException.class)
                    .extracting(ex -> ((OAuth2AuthenticationException) ex).getError().getErrorCode())
                    .isEqualTo("kakao_id_missing");

            assertThatThrownBy(() -> KakaoOAuth2Response.from(Map.of()))
                    .isInstanceOf(OAuth2AuthenticationException.class)
                    .extracting(ex -> ((OAuth2AuthenticationException) ex).getError().getErrorCode())
                    .isEqualTo("kakao_id_missing");

            assertThatThrownBy(() -> KakaoOAuth2Response.from(nullId))
                    .isInstanceOf(OAuth2AuthenticationException.class)
                    .extracting(ex -> ((OAuth2AuthenticationException) ex).getError().getErrorCode())
                    .isEqualTo("kakao_id_missing");

            assertThatThrownBy(() -> KakaoOAuth2Response.from(Map.of("id", "not-a-number")))
                    .isInstanceOf(OAuth2AuthenticationException.class)
                    .extracting(ex -> ((OAuth2AuthenticationException) ex).getError().getErrorCode())
                    .isEqualTo("kakao_id_missing");

            assertThatThrownBy(() -> KakaoOAuth2Response.from(Map.of("id", "   ")))
                    .isInstanceOf(OAuth2AuthenticationException.class)
                    .extracting(ex -> ((OAuth2AuthenticationException) ex).getError().getErrorCode())
                    .isEqualTo("kakao_id_missing");
        }
    }
}
