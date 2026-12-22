package com.fxflow.global.security;

import com.fxflow.global.exception.BusinessException;
import com.fxflow.global.security.dto.JwtUserInfo;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;

@Slf4j
@RequiredArgsConstructor
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    /** 화면이 조회 전용 상태를 알 수 있도록 인증된 요청의 응답에 싣는 헤더 */
    public static final String SERVICE_MODE_HEADER = "X-FxFlow-Mode";
    public static final String MODE_NORMAL = "normal";
    public static final String MODE_READ_ONLY = "read-only";

    private static final String READ_ONLY_REJECTED_ATTRIBUTE =
            JwtAuthenticationFilter.class.getName() + ".READ_ONLY_REJECTED";

    private final JwtTokenProvider jwtTokenProvider;
    private final TokenBlacklistService tokenBlacklistService;

    /** Redis 장애로 인증을 확정하지 못해 거절된 변경 요청인지 여부 */
    public static boolean isRejectedByReadOnlyMode(HttpServletRequest request) {
        return Boolean.TRUE.equals(request.getAttribute(READ_ONLY_REJECTED_ATTRIBUTE));
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {

        String token = CookieTokenExtractor.extract(request);
        if (token != null) {
            try {
                JwtUserInfo jwtUserInfo = jwtTokenProvider.getJwtUserInfo(token);

                boolean forceLogoutRequired = false;
                boolean redisAvailable = true;
                try {
                    forceLogoutRequired = tokenBlacklistService.isForceLogoutRequired(
                            jwtUserInfo.userId(), jwtUserInfo.issuedAt());
                } catch (DataAccessException e) {
                    redisAvailable = false;
                    log.warn("[JWT] Redis 장애 — 조회 요청만 허용. uri={}, cause={}",
                            request.getRequestURI(), e.getMessage());
                }
                response.setHeader(SERVICE_MODE_HEADER, redisAvailable ? MODE_NORMAL : MODE_READ_ONLY);

                if (!isReadRequest(request) && (!redisAvailable || jwtUserInfo.readOnly())) {
                    // 공개 API(로그인 등)는 그대로 처리되도록, 여기서 응답을 끝내지 않고 미인증 상태로 넘긴다.
                    // Redis가 복구된 뒤의 조회 전용 토큰은 401을 받아 정상 토큰으로 재발급된다.
                    if (!redisAvailable) {
                        request.setAttribute(READ_ONLY_REJECTED_ATTRIBUTE, Boolean.TRUE);
                    }
                    SecurityContextHolder.clearContext();
                    filterChain.doFilter(request, response);
                    return;
                }

                if (forceLogoutRequired) {
                    log.warn("[JWT] 강제 로그아웃 대상 토큰 — userId={}", jwtUserInfo.userId());
                    SecurityContextHolder.clearContext();
                    filterChain.doFilter(request, response);
                    return;
                }

                log.debug("[JWT] 인증 성공 — userId={}, role={}",
                        jwtUserInfo.userId(), jwtUserInfo.role());

                UsernamePasswordAuthenticationToken authentication =
                        new UsernamePasswordAuthenticationToken(
                                jwtUserInfo.userId(),
                                null,
                                List.of(new SimpleGrantedAuthority("ROLE_" + jwtUserInfo.role()))
                        );
                SecurityContextHolder.getContext().setAuthentication(authentication);

            } catch (BusinessException e) {
                log.warn("[JWT] 인증 실패 — uri={}", request.getRequestURI());
                SecurityContextHolder.clearContext();
            }
        }

        filterChain.doFilter(request, response);
    }

    private boolean isReadRequest(HttpServletRequest request) {
        String method = request.getMethod();
        return HttpMethod.GET.matches(method) || HttpMethod.HEAD.matches(method);
    }
}
