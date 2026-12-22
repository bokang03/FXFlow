package com.fxflow.global.security;

import com.fxflow.global.exception.BusinessException;
import com.fxflow.global.security.dto.JwtUserInfo;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;

import org.springframework.beans.factory.annotation.Value;

import java.time.Duration;
import java.util.Date;

@Slf4j
@Service
@RequiredArgsConstructor
public class TokenBlacklistService {

    private static final String REFRESH_BLACKLIST_PREFIX = "auth:refresh-blacklist:";
    private static final String FORCE_LOGOUT_PREFIX = "auth:force-logout:";

    private final RedisTemplate<String, Object> redisTemplate;
    private final JwtTokenProvider jwtTokenProvider;

    @Value("${jwt.refresh-token-expiration}")
    private long refreshTokenExpiration;

    /**
     * 로그아웃·탈퇴·비밀번호 변경 시 Refresh Token을 블랙리스트에 등록한다.
     * TTL은 토큰의 남은 만료 시간으로 설정 — 자연 만료 시 Redis에서 자동 삭제.
     * Redis 장애 시에는 등록을 건너뛴다. 이미 커밋된 탈퇴·비밀번호 변경이 실패로 보이거나
     * 로그아웃 쿠키 삭제까지 막히지 않아야 하기 때문이다.
     */
    public void invalidateRefreshToken(String refreshToken) {
        log.info("[블랙리스트 등록 시도] refreshToken={}", refreshToken == null ? "NULL" : "존재");
        if (refreshToken == null) return;
        try {
            JwtUserInfo info = jwtTokenProvider.getJwtUserInfo(refreshToken);
            Duration ttl = jwtTokenProvider.getRemainingTtl(refreshToken);

            if (info.jti() == null || ttl.isZero() || ttl.isNegative()) return;

            redisTemplate.opsForValue().set(
                    REFRESH_BLACKLIST_PREFIX + info.jti(),
                    Boolean.TRUE,
                    ttl
            );
            log.info("[Refresh 블랙리스트 등록] jti={}, ttl={}s",
                    info.jti(), ttl.getSeconds());
        } catch (BusinessException e) {
            log.debug("[Refresh 블랙리스트 등록 스킵] 이미 만료된 토큰");
        } catch (DataAccessException e) {
            log.error("[Refresh 블랙리스트 등록 실패] Redis 장애 — 토큰이 만료 전까지 유효할 수 있음", e);
        }
    }

    /**
     * RT 회전(rotate) 권한을 원자적으로 점유한다 (SETNX 기반 락).
     * "블랙리스트 여부 확인"과 "블랙리스트 등록"을 한 번의 Redis 명령으로 묶어서,
     * 동일한 RT로 들어온 동시 요청 중 정확히 하나만 true를 받도록 보장한다.
     * 이미 누군가 먼저 점유했다면(false) 재사용 시도로 간주한다.
     */
    public boolean tryRotateRefreshToken(String refreshToken) {
        if (refreshToken == null) return false;
        try {
            JwtUserInfo info = jwtTokenProvider.getJwtUserInfo(refreshToken);
            Duration ttl = jwtTokenProvider.getRemainingTtl(refreshToken);

            if (info.jti() == null || ttl.isZero() || ttl.isNegative()) return false;

            Boolean acquired = redisTemplate.opsForValue().setIfAbsent(
                    REFRESH_BLACKLIST_PREFIX + info.jti(),
                    Boolean.TRUE,
                    ttl
            );

            if (Boolean.TRUE.equals(acquired)) {
                log.info("[Refresh 회전 권한 획득] jti={}, ttl={}s", info.jti(), ttl.getSeconds());
                return true;
            }
            log.warn("[Refresh 회전 권한 획득 실패] 이미 회전된 RT — jti={}", info.jti());
            return false;
        } catch (BusinessException e) {
            log.debug("[Refresh 회전 시도 스킵] 이미 만료된 토큰");
            return false;
        }
    }

    /**
     * 이미 회전(rotate)되어 폐기된 Refresh Token이 재사용된 경우 호출한다.
     * RT 탈취가 의심되므로 해당 유저가 보유한 모든 AT/RT를 강제로 무효화한다.
     * TTL은 RT 최대 수명과 동일하게 설정 — 그 이후엔 어차피 모든 토큰이 자연 만료됨.
     */
    public void forceLogoutUser(Long userId) {
        redisTemplate.opsForValue().set(
                FORCE_LOGOUT_PREFIX + userId,
                System.currentTimeMillis(),
                Duration.ofMillis(refreshTokenExpiration)
        );
        log.warn("[강제 로그아웃 마커 등록] Refresh Token 재사용 탐지 — userId={}", userId);
    }

    /**
     * 토큰 발급 시각이 강제 로그아웃 마커 시각보다 이전이면 무효 처리 대상이다.
     * JWT의 iat 클레임은 초 단위 정밀도라 발급 시각이 초 단위로 절사되어 들어온다.
     * 마커는 System.currentTimeMillis()로 밀리초 단위로 저장되므로, 그대로 비교하면
     * 마커 등록과 같은 초 안에서 재발급된 정상 토큰까지 강제 로그아웃 대상으로 오인될 수 있다.
     * 양쪽을 모두 초 단위로 맞춰서 비교해 이 오탐을 막는다.
     */
    public boolean isForceLogoutRequired(Long userId, Date tokenIssuedAt) {
        Object marker = redisTemplate.opsForValue().get(FORCE_LOGOUT_PREFIX + userId);
        if (marker == null || tokenIssuedAt == null) return false;

        long forceLogoutAtSeconds = Long.parseLong(String.valueOf(marker)) / 1000;
        long issuedAtSeconds = tokenIssuedAt.getTime() / 1000;
        return issuedAtSeconds < forceLogoutAtSeconds;
    }
}