package org.stockwellness.application.service.auth;

import java.util.Map;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.oauth2.client.userinfo.DefaultOAuth2UserService;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserRequest;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserService;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.stockwellness.application.port.out.member.LoadMemberPort;
import org.stockwellness.application.port.out.member.SaveMemberPort;
import org.stockwellness.domain.member.LoginType;
import org.stockwellness.domain.member.Member;
import org.stockwellness.domain.member.exception.InvalidEmailException;
import org.stockwellness.domain.shared.Email;
import org.stockwellness.global.security.MemberPrincipal;
import org.stockwellness.global.security.userinfo.OAuth2UserInfo;
import org.stockwellness.global.security.userinfo.OAuth2UserInfoFactory;

@Slf4j
@Service
@RequiredArgsConstructor
public class CustomOAuth2UserService implements OAuth2UserService<OAuth2UserRequest, OAuth2User> {

    private final LoadMemberPort loadMemberPort;
    private final SaveMemberPort saveMemberPort;
    private final DefaultOAuth2UserService delegate = new DefaultOAuth2UserService();

    @Override
    @Transactional
    public OAuth2User loadUser(OAuth2UserRequest userRequest) throws OAuth2AuthenticationException {
        // 1. 기본 서비스로 사용자 정보 로드
        OAuth2User oAuth2User = loadOAuth2User(userRequest);

        // 2. 서비스 구분 (Registration ID 추출 및 검증)
        String registrationId = userRequest.getClientRegistration().getRegistrationId().toUpperCase();

        LoginType loginType = switch (registrationId) {
            case "KAKAO" -> LoginType.KAKAO;
            case "GOOGLE" -> LoginType.GOOGLE;
            default -> throw new OAuth2AuthenticationException(
                    new OAuth2Error("invalid_provider"), "지원하지 않는 소셜 로그인입니다: " + registrationId
            );
        };

        // 3. 속성 가져오기
        Map<String, Object> attributes = oAuth2User.getAttributes();

        // 4. Factory를 통한 UserInfo 객체 생성
        OAuth2UserInfo oAuth2UserInfo = OAuth2UserInfoFactory.getOAuth2UserInfo(loginType, attributes);
        log.debug("OAuth2 사용자 정보 로드 완료: LoginType={}", loginType);

        // 5. 회원 가입 및 조회 로직
        Email email = resolveEmail(loginType, oAuth2UserInfo.email());
        String nickname = oAuth2UserInfo.nickname();
        log.debug("회원 조회 또는 등록 시도 (LoginType: {})", loginType);

        Member member = loadMemberPort.loadMemberByEmailAndLoginType(email, loginType)
                .orElseGet(() -> {
                    log.info("신규 회원 등록 (LoginType: {})", loginType);
                    Member newMember = Member.register(email.getAddress(), nickname, loginType);
                    return saveMemberPort.saveMember(newMember);
                });

        log.info("회원 로드 완료: ID={}", member.getId());
        // 6. MemberPrincipal 반환
        return MemberPrincipal.of(member, attributes);
    }

    protected OAuth2User loadOAuth2User(OAuth2UserRequest userRequest) {
        return delegate.loadUser(userRequest);
    }

    private Email resolveEmail(LoginType loginType, String rawEmail) {
        String normalizedEmail = rawEmail == null ? null : rawEmail.trim();
        if (normalizedEmail == null || normalizedEmail.isEmpty()) {
            throw emailRequiredException(loginType, null);
        }
        try {
            return new Email(normalizedEmail);
        } catch (InvalidEmailException e) {
            throw emailRequiredException(loginType, e);
        }
    }

    private OAuth2AuthenticationException emailRequiredException(LoginType loginType, Throwable cause) {
        String errorCode = loginType == LoginType.KAKAO ? "kakao_email_required" : "oauth2_email_required";
        OAuth2Error error = new OAuth2Error(errorCode);
        String message = "소셜 계정에서 유효한 이메일 정보를 제공받지 못했습니다.";
        return cause == null
                ? new OAuth2AuthenticationException(error, message)
                : new OAuth2AuthenticationException(error, message, cause);
    }
}
