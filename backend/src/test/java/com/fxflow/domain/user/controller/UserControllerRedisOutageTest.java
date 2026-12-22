package com.fxflow.domain.user.controller;

import com.fxflow.domain.user.entity.User;
import com.fxflow.domain.user.enums.UserRole;
import com.fxflow.domain.user.enums.UserStatus;
import com.fxflow.domain.user.service.UserService;
import com.fxflow.global.exception.BusinessException;
import com.fxflow.global.security.JwtAuthenticationFilter;
import com.fxflow.global.security.JwtTokenProvider;
import com.fxflow.global.security.TokenBlacklistService;
import com.fxflow.global.security.dto.JwtUserInfo;
import com.fxflow.global.security.errorcode.AuthErrorCode;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

@ExtendWith(MockitoExtension.class)
@DisplayName("UserController - Redis 장애 시 토큰 재발급·로그아웃")
class UserControllerRedisOutageTest {

    @Mock
    private UserService userService;
    @Mock
    private TokenBlacklistService tokenBlacklistService;
    @Mock
    private User user;

    private final JwtTokenProvider jwtTokenProvider = new JwtTokenProvider(
            "test-secret-key-that-is-long-enough-for-hmac-sha", 900_000, 604_800_000,
            false, "Strict", 900, 604_800);

    private final MockHttpServletRequest request = new MockHttpServletRequest();
    private final MockHttpServletResponse response = new MockHttpServletResponse();

    @BeforeEach
    void setUp() {
        lenient().when(user.getId()).thenReturn(1L);
        lenient().when(user.getRole()).thenReturn(UserRole.USER);
        lenient().when(userService.getUser(1L)).thenReturn(user);
        request.setCookies(new Cookie("refreshToken", jwtTokenProvider.generateRefreshToken(user)));
    }

    private UserController controller(TokenBlacklistService blacklistService) {
        return new UserController(userService, jwtTokenProvider, blacklistService);
    }

    @Test
    @DisplayName("재발급: Refresh Token은 그대로 두고 조회 전용 Access Token만 발급한다")
    void refresh_issuesReadOnlyAccessToken() {
        given(user.getStatus()).willReturn(UserStatus.ACTIVE);
        given(tokenBlacklistService.isForceLogoutRequired(any(), any()))
                .willThrow(new RedisConnectionFailureException("down"));

        controller(tokenBlacklistService).refresh(request, response);

        List<String> cookies = response.getHeaders(HttpHeaders.SET_COOKIE);
        assertThat(cookies).hasSize(1);
        assertThat(cookies.getFirst()).startsWith("accessToken=");
        String token = cookies.getFirst().substring("accessToken=".length(), cookies.getFirst().indexOf(';'));
        JwtUserInfo info = jwtTokenProvider.getJwtUserInfo(token);
        assertThat(info.readOnly()).isTrue();
        assertThat(info.userId()).isEqualTo(1L);
        assertThat(response.getHeader(JwtAuthenticationFilter.SERVICE_MODE_HEADER)).isEqualTo("read-only");
    }

    @Test
    @DisplayName("재발급: 탈퇴한 회원에게는 조회 전용 토큰도 발급하지 않는다")
    void refresh_withdrawnUser_isRejected() {
        given(user.getStatus()).willReturn(UserStatus.WITHDRAWN);
        given(tokenBlacklistService.isForceLogoutRequired(any(), any()))
                .willThrow(new RedisConnectionFailureException("down"));

        assertThatThrownBy(() -> controller(tokenBlacklistService).refresh(request, response))
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode").isEqualTo(AuthErrorCode.REFRESH_TOKEN_INVALID);
        assertThat(response.getHeaders(HttpHeaders.SET_COOKIE)).isEmpty();
    }

    @Test
    @DisplayName("재발급: 재사용된 토큰으로 확인된 뒤 Redis가 끊기면 조회 전용 토큰도 발급하지 않는다")
    void refresh_reusedToken_neverIssuesReadOnlyToken() {
        given(tokenBlacklistService.isForceLogoutRequired(any(), any())).willReturn(false);
        given(tokenBlacklistService.tryRotateRefreshToken(any())).willReturn(false);
        willThrow(new RedisConnectionFailureException("down")).given(tokenBlacklistService).forceLogoutUser(1L);

        assertThatThrownBy(() -> controller(tokenBlacklistService).refresh(request, response))
                .isInstanceOf(RedisConnectionFailureException.class);
        assertThat(response.getHeaders(HttpHeaders.SET_COOKIE)).isEmpty();
    }

    @Test
    @DisplayName("로그아웃: 블랙리스트 등록에 실패해도 두 쿠키를 모두 삭제한다")
    void logout_deletesCookies() {
        @SuppressWarnings("unchecked")
        RedisTemplate<String, Object> redisTemplate = mock(RedisTemplate.class);
        given(redisTemplate.opsForValue()).willThrow(new RedisConnectionFailureException("down"));

        controller(new TokenBlacklistService(redisTemplate, jwtTokenProvider)).logout(request, response);

        assertThat(response.getHeaders(HttpHeaders.SET_COOKIE))
                .hasSize(2)
                .allMatch(cookie -> cookie.contains("Max-Age=0"));
    }
}
