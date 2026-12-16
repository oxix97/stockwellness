package org.stockwellness.application.service.auth;

import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserRequest;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.test.util.ReflectionTestUtils;
import org.stockwellness.application.port.out.member.LoadMemberPort;
import org.stockwellness.application.port.out.member.SaveMemberPort;
import org.stockwellness.domain.member.LoginType;
import org.stockwellness.domain.member.Member;
import org.stockwellness.domain.shared.Email;
import org.stockwellness.global.security.MemberPrincipal;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
@DisplayName("CustomOAuth2UserService 단위 테스트")
class CustomOAuth2UserServiceTest {

    @Mock
    private LoadMemberPort loadMemberPort;

    @Mock
    private SaveMemberPort saveMemberPort;

    private StubbedCustomOAuth2UserService customOAuth2UserService;

    @BeforeEach
    void setUp() {
        customOAuth2UserService = new StubbedCustomOAuth2UserService(loadMemberPort, saveMemberPort);
    }

    @Test
    @DisplayName("정상 카카오 응답이면 신규 회원을 등록하고 MemberPrincipal을 반환한다")
    void loadUser_registers_new_kakao_member() {
        Map<String, Object> attributes = Map.of(
                "id", 1001L,
                "kakao_account", Map.of(
                        "email", "kakao@example.com",
                        "profile", Map.of("nickname", "웰니스유저")
                )
        );
        customOAuth2UserService.nextAttributes(attributes);

        given(loadMemberPort.loadMemberByEmailAndLoginType(new Email("kakao@example.com"), LoginType.KAKAO))
                .willReturn(Optional.empty());
        given(saveMemberPort.saveMember(any(Member.class))).willAnswer(invocation -> {
            Member member = invocation.getArgument(0);
            ReflectionTestUtils.setField(member, "id", 10L);
            return member;
        });

        OAuth2User result = customOAuth2UserService.loadUser(kakaoUserRequest());

        assertThat(result).isInstanceOf(MemberPrincipal.class);
        MemberPrincipal principal = (MemberPrincipal) result;
        assertThat(principal.id()).isEqualTo(10L);
        assertThat(principal.email()).isEqualTo("kakao@example.com");
        assertThat(principal.nickname()).isEqualTo("웰니스유저");
        assertThat(principal.loginType()).isEqualTo(LoginType.KAKAO);

        ArgumentCaptor<Member> memberCaptor = ArgumentCaptor.forClass(Member.class);
        verify(saveMemberPort).saveMember(memberCaptor.capture());
        assertThat(memberCaptor.getValue().getNickname()).isEqualTo("웰니스유저");
    }

    @Test
    @DisplayName("기존 회원이면 새로 저장하지 않고 조회된 회원으로 MemberPrincipal을 반환한다")
    void loadUser_returns_existing_kakao_member() {
        Map<String, Object> attributes = Map.of(
                "id", 1002L,
                "kakao_account", Map.of(
                        "email", "existing@example.com",
                        "profile", Map.of("nickname", "새닉네임")
                )
        );
        customOAuth2UserService.nextAttributes(attributes);

        Member existingMember = Member.register("existing@example.com", "기존닉네임", LoginType.KAKAO);
        ReflectionTestUtils.setField(existingMember, "id", 22L);
        given(loadMemberPort.loadMemberByEmailAndLoginType(new Email("existing@example.com"), LoginType.KAKAO))
                .willReturn(Optional.of(existingMember));

        MemberPrincipal principal = (MemberPrincipal) customOAuth2UserService.loadUser(kakaoUserRequest());

        assertThat(principal.id()).isEqualTo(22L);
        assertThat(principal.nickname()).isEqualTo("기존닉네임");
        verify(saveMemberPort, never()).saveMember(any(Member.class));
    }

    @Test
    @DisplayName("kakao_account가 누락되거나 null이면 kakao_email_required OAuth2AuthenticationException을 발생시킨다")
    void loadUser_missing_kakao_account_throws_oauth2_authentication_exception() {
        Map<String, Object> nullAccountAttrs = new HashMap<>();
        nullAccountAttrs.put("id", 2001L);
        nullAccountAttrs.put("kakao_account", null);

        customOAuth2UserService.nextAttributes(nullAccountAttrs);
        assertThatThrownBy(() -> customOAuth2UserService.loadUser(kakaoUserRequest()))
                .isInstanceOf(OAuth2AuthenticationException.class)
                .extracting(ex -> ((OAuth2AuthenticationException) ex).getError().getErrorCode())
                .isEqualTo("kakao_email_required");

        customOAuth2UserService.nextAttributes(Map.of("id", 2002L, "kakao_account", Map.of()));
        assertThatThrownBy(() -> customOAuth2UserService.loadUser(kakaoUserRequest()))
                .isInstanceOf(OAuth2AuthenticationException.class)
                .extracting(ex -> ((OAuth2AuthenticationException) ex).getError().getErrorCode())
                .isEqualTo("kakao_email_required");

        verifyNoInteractions(loadMemberPort, saveMemberPort);
    }

    @Test
    @DisplayName("email이 null, 공백, 잘못된 형식이면 kakao_email_required OAuth2AuthenticationException을 발생시킨다")
    void loadUser_invalid_or_missing_email_throws_oauth2_authentication_exception() {
        Map<String, Object> nullEmailAccount = new HashMap<>();
        nullEmailAccount.put("email", null);
        nullEmailAccount.put("profile", Map.of("nickname", "닉네임"));

        customOAuth2UserService.nextAttributes(Map.of("id", 3001L, "kakao_account", nullEmailAccount));
        assertThatThrownBy(() -> customOAuth2UserService.loadUser(kakaoUserRequest()))
                .isInstanceOf(OAuth2AuthenticationException.class)
                .extracting(ex -> ((OAuth2AuthenticationException) ex).getError().getErrorCode())
                .isEqualTo("kakao_email_required");

        customOAuth2UserService.nextAttributes(Map.of(
                "id", 3002L,
                "kakao_account", Map.of("email", "   ", "profile", Map.of("nickname", "닉네임"))
        ));
        assertThatThrownBy(() -> customOAuth2UserService.loadUser(kakaoUserRequest()))
                .isInstanceOf(OAuth2AuthenticationException.class)
                .extracting(ex -> ((OAuth2AuthenticationException) ex).getError().getErrorCode())
                .isEqualTo("kakao_email_required");

        customOAuth2UserService.nextAttributes(Map.of(
                "id", 3003L,
                "kakao_account", Map.of("email", "not-an-email", "profile", Map.of("nickname", "닉네임"))
        ));
        assertThatThrownBy(() -> customOAuth2UserService.loadUser(kakaoUserRequest()))
                .isInstanceOf(OAuth2AuthenticationException.class)
                .extracting(ex -> ((OAuth2AuthenticationException) ex).getError().getErrorCode())
                .isEqualTo("kakao_email_required");

        verifyNoInteractions(loadMemberPort, saveMemberPort);
    }

    @Test
    @DisplayName("profile이 null이면 properties.nickname을 보조 조회해 신규 회원으로 등록한다")
    void loadUser_null_profile_uses_properties_nickname() {
        Map<String, Object> account = new HashMap<>();
        account.put("email", "fallback@example.com");
        account.put("profile", null);

        customOAuth2UserService.nextAttributes(Map.of(
                "id", 4001L,
                "properties", Map.of("nickname", "프로퍼티유저"),
                "kakao_account", account
        ));

        given(loadMemberPort.loadMemberByEmailAndLoginType(eq(new Email("fallback@example.com")), eq(LoginType.KAKAO)))
                .willReturn(Optional.empty());
        given(saveMemberPort.saveMember(any(Member.class))).willAnswer(invocation -> {
            Member member = invocation.getArgument(0);
            ReflectionTestUtils.setField(member, "id", 41L);
            return member;
        });

        MemberPrincipal principal = (MemberPrincipal) customOAuth2UserService.loadUser(kakaoUserRequest());

        assertThat(principal.nickname()).isEqualTo("프로퍼티유저");
    }

    @Test
    @DisplayName("profile.nickname과 properties.nickname이 모두 비어 있으면 kakao_{id} 폴백 닉네임으로 가입한다")
    void loadUser_missing_all_nicknames_uses_deterministic_fallback() {
        Map<String, Object> account = new HashMap<>();
        account.put("email", "nonick@example.com");
        account.put("profile", Map.of("nickname", "  "));

        customOAuth2UserService.nextAttributes(Map.of(
                "id", 1234567890123456789L,
                "properties", Map.of("nickname", "   "),
                "kakao_account", account
        ));

        given(loadMemberPort.loadMemberByEmailAndLoginType(eq(new Email("nonick@example.com")), eq(LoginType.KAKAO)))
                .willReturn(Optional.empty());
        given(saveMemberPort.saveMember(any(Member.class))).willAnswer(invocation -> {
            Member member = invocation.getArgument(0);
            ReflectionTestUtils.setField(member, "id", 42L);
            return member;
        });

        MemberPrincipal principal = (MemberPrincipal) customOAuth2UserService.loadUser(kakaoUserRequest());

        assertThat(principal.nickname())
                .hasSize(20)
                .isEqualTo("kakao_12345678901234")
                .isNotEqualTo("null");
    }

    @Test
    @DisplayName("닉네임이 20자를 초과하면 trim 후 20자 이내로 절단되어 Member.register를 통과한다")
    void loadUser_truncates_nickname_over_20_chars() {
        customOAuth2UserService.nextAttributes(Map.of(
                "id", 5001L,
                "kakao_account", Map.of(
                        "email", "longnick@example.com",
                        "profile", Map.of("nickname", "  12345678901234567890123  ")
                )
        ));

        given(loadMemberPort.loadMemberByEmailAndLoginType(eq(new Email("longnick@example.com")), eq(LoginType.KAKAO)))
                .willReturn(Optional.empty());
        given(saveMemberPort.saveMember(any(Member.class))).willAnswer(invocation -> {
            Member member = invocation.getArgument(0);
            ReflectionTestUtils.setField(member, "id", 51L);
            return member;
        });

        MemberPrincipal principal = (MemberPrincipal) customOAuth2UserService.loadUser(kakaoUserRequest());

        assertThat(principal.nickname())
                .hasSize(20)
                .isEqualTo("12345678901234567890");
    }

    @Test
    @DisplayName("id가 누락되거나 비숫자이면 kakao_id_missing OAuth2AuthenticationException을 발생시킨다")
    void loadUser_missing_or_invalid_id_throws_oauth2_authentication_exception() {
        customOAuth2UserService.nextAttributes(Map.of(
                "id", "invalid-id",
                "kakao_account", Map.of("email", "user@example.com")
        ));

        assertThatThrownBy(() -> customOAuth2UserService.loadUser(kakaoUserRequest()))
                .isInstanceOf(OAuth2AuthenticationException.class)
                .extracting(ex -> ((OAuth2AuthenticationException) ex).getError().getErrorCode())
                .isEqualTo("kakao_id_missing");

        verifyNoInteractions(loadMemberPort, saveMemberPort);
    }

    private OAuth2UserRequest kakaoUserRequest() {
        ClientRegistration registration = ClientRegistration.withRegistrationId("kakao")
                .clientId("client-id")
                .clientSecret("client-secret")
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .redirectUri("http://localhost:8080/login/oauth2/code/kakao")
                .authorizationUri("https://kauth.kakao.com/oauth/authorize")
                .tokenUri("https://kauth.kakao.com/oauth/token")
                .userInfoUri("https://kapi.kakao.com/v2/user/me")
                .userNameAttributeName("id")
                .build();
        OAuth2AccessToken accessToken = new OAuth2AccessToken(
                OAuth2AccessToken.TokenType.BEARER,
                "dummy-access-token",
                Instant.now(),
                Instant.now().plusSeconds(3600)
        );
        return new OAuth2UserRequest(registration, accessToken);
    }

    private static final class StubbedCustomOAuth2UserService extends CustomOAuth2UserService {

        private Map<String, Object> attributes = Map.of();

        private StubbedCustomOAuth2UserService(LoadMemberPort loadMemberPort, SaveMemberPort saveMemberPort) {
            super(loadMemberPort, saveMemberPort);
        }

        private void nextAttributes(Map<String, Object> attributes) {
            this.attributes = attributes;
        }

        @Override
        protected OAuth2User loadOAuth2User(OAuth2UserRequest userRequest) {
            Map<String, Object> currentAttributes = this.attributes;
            return new OAuth2User() {
                @Override
                public Map<String, Object> getAttributes() {
                    return currentAttributes;
                }

                @Override
                public Collection<? extends GrantedAuthority> getAuthorities() {
                    return List.of(new SimpleGrantedAuthority("ROLE_USER"));
                }

                @Override
                public String getName() {
                    Object id = currentAttributes.get("id");
                    return id == null ? "" : String.valueOf(id);
                }
            };
        }
    }
}
