package com.fxflow.domain.user.controller;

import com.fxflow.domain.user.dto.request.ChangePasswordRequest;
import com.fxflow.domain.user.dto.request.LoginRequest;
import com.fxflow.domain.user.dto.request.SignupRequest;
import com.fxflow.domain.user.dto.request.WithdrawRequest;
import com.fxflow.domain.user.dto.response.LoginResponse;
import com.fxflow.domain.user.dto.response.SignupResponse;
import com.fxflow.domain.user.dto.response.WithdrawUserResponse;
import com.fxflow.domain.user.entity.User;
import com.fxflow.domain.user.enums.UserStatus;
import com.fxflow.domain.user.service.UserService;
import com.fxflow.global.exception.BusinessException;
import com.fxflow.global.security.CookieTokenExtractor;
import com.fxflow.global.security.JwtAuthenticationFilter;
import com.fxflow.global.security.JwtTokenProvider;
import com.fxflow.global.security.TokenBlacklistService;
import com.fxflow.global.security.dto.JwtUserInfo;
import com.fxflow.global.security.errorcode.AuthErrorCode;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;


@Tag(name = "회원 인증", description = "회원가입, 로그인, 로그아웃, 회원 탈퇴, 비밀번호 변경 API")
@RestController
@RequestMapping("/api/v1/auth")
@RequiredArgsConstructor
@Slf4j
public class UserController {
    private final UserService userService;
    private final JwtTokenProvider jwtTokenProvider;
    private final TokenBlacklistService tokenBlacklistService;


    @Operation(
            summary = "회원가입",
            description = "이름, 이메일, 비밀번호로 신규 회원을 생성합니다."
    )
    @ApiResponses({
            @ApiResponse(responseCode = "201", description = "회원가입 성공"),
            @ApiResponse(responseCode = "400", description = "비밀번호 정책 위반"),
            @ApiResponse(responseCode = "409", description = "이미 사용 중인 이메일")
    })
    @PostMapping("/signup")
    public ResponseEntity<SignupResponse> signup(
            @Valid @RequestBody SignupRequest request
    ) {
        SignupResponse response = userService.signup(request);
        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }


    @Operation(
            summary = "로그인",
            description = "이메일과 비밀번호로 로그인합니다. 성공 시 accessToken,RefreshToken이 HttpOnly 쿠키로 발급됩니다."
    )
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "로그인 성공"),
            @ApiResponse(responseCode = "401", description = "이메일 또는 비밀번호 불일치")
    })
    @PostMapping("/login")
    public ResponseEntity<LoginResponse> login(
            @RequestBody @Valid LoginRequest loginRequest,
            HttpServletResponse response
    ) {
        User user = userService.login(loginRequest);
        // Access Token + Refresh Token 모두 발급
        response.addHeader(HttpHeaders.SET_COOKIE,
                jwtTokenProvider.generateAccessTokenCookie(user).toString());
        response.addHeader(HttpHeaders.SET_COOKIE,
                jwtTokenProvider.generateRefreshTokenCookie(user).toString());

        return ResponseEntity.ok(LoginResponse.of(user));
    }

    @Operation(
            summary = "로그아웃",
            description = "현재 토큰을 삭제하고, refresh토큰을 블랙리스트 처리한다."
    )
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "로그아웃 성공 (토큰이 없거나 만료된 경우에도 쿠키를 삭제)")
    })
    @PostMapping("/logout")
    public ResponseEntity<Void> logout(
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        log.info("[로그아웃 요청 진입]");  // ← 추가
        String refreshToken = CookieTokenExtractor.extractRefresh(request);
        log.info("[로그아웃] refreshToken={}", refreshToken == null ? "NULL" : "존재");  // ← 추가
        tokenBlacklistService.invalidateRefreshToken(refreshToken);
        log.info("[로그아웃 완료]");

        response.addHeader(HttpHeaders.SET_COOKIE,
                jwtTokenProvider.deleteAccessTokenCookie().toString());
        response.addHeader(HttpHeaders.SET_COOKIE,
                jwtTokenProvider.deleteRefreshTokenCookie().toString());

        return ResponseEntity.ok().build();
    }


    @Operation(
            summary = "회원 탈퇴",
            description = "비밀번호 재확인 후 회원 탈퇴를 처리합니다. 잔액이 남아있거나 진행 중인 해외송금 거래가 있으면 탈퇴가 차단됩니다. 탈퇴 처리 후 현재 토큰도 함께 무효화됩니다."
    )
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "탈퇴 성공"),
            @ApiResponse(responseCode = "401", description = "인증 실패 또는 비밀번호 불일치"),
            @ApiResponse(responseCode = "409", description = "잔액 또는 진행 중 거래 존재로 탈퇴 차단")
    })
    @DeleteMapping("/me")
    public ResponseEntity<WithdrawUserResponse> withdraw(
            @AuthenticationPrincipal Long id,
            @Valid @RequestBody WithdrawRequest withdrawRequest,
            HttpServletRequest httpRequest,
            HttpServletResponse response
    ) {
        WithdrawUserResponse withdrawUserResponse = userService.withDrawn(id, withdrawRequest.password());
        String refreshToken = CookieTokenExtractor.extractRefresh(httpRequest);
        tokenBlacklistService.invalidateRefreshToken(refreshToken);

        response.addHeader(HttpHeaders.SET_COOKIE,
                jwtTokenProvider.deleteAccessTokenCookie().toString());
        response.addHeader(HttpHeaders.SET_COOKIE,
                jwtTokenProvider.deleteRefreshTokenCookie().toString());

        return ResponseEntity.ok(withdrawUserResponse);
    }


    @Operation(
            summary = "비밀번호 변경",
            description = "현재 비밀번호를 확인한 후 새 비밀번호로 변경합니다. 보안을 위해 변경 성공 시 현재 세션(토큰)도 함께 무효화되며, 재로그인이 필요합니다."
    )
    @ApiResponses({
            @ApiResponse(responseCode = "204", description = "비밀번호 변경 성공"),
            @ApiResponse(responseCode = "400", description = "새 비밀번호 정책 위반 또는 기존 비밀번호와 동일"),
            @ApiResponse(responseCode = "401", description = "현재 비밀번호 불일치")
    })
    @PatchMapping("/me/password")
    public ResponseEntity<Void> changePassword(
            @AuthenticationPrincipal Long userId,
            @Valid @RequestBody ChangePasswordRequest request,
            HttpServletRequest httpRequest,
            HttpServletResponse response
    ) {
        userService.changePassword(userId, request.currentPassword(), request.newPassword());

        // Refresh Token만 블랙리스트 등록
        String refreshToken = CookieTokenExtractor.extractRefresh(httpRequest);
        tokenBlacklistService.invalidateRefreshToken(refreshToken);

        response.addHeader(HttpHeaders.SET_COOKIE,
                jwtTokenProvider.deleteAccessTokenCookie().toString());
        response.addHeader(HttpHeaders.SET_COOKIE,
                jwtTokenProvider.deleteRefreshTokenCookie().toString());

        return ResponseEntity.noContent().build();
    }

    @PostMapping("/refresh")
    public ResponseEntity<Void> refresh(
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        String refreshToken = CookieTokenExtractor.extractRefresh(request);

        if (refreshToken == null) {
            throw new BusinessException(AuthErrorCode.REFRESH_TOKEN_INVALID);
        }

        // 토큰 파싱 (만료/위조 검증)
        JwtUserInfo jwtUserInfo = jwtTokenProvider.getJwtUserInfo(refreshToken);

        boolean rotated;
        try {
            rotated = checkAndRotate(refreshToken, jwtUserInfo);
        } catch (DataAccessException e) {
            // Redis 장애로 폐기 여부를 확인할 수 없다. RT는 회전하지 않고 조회 전용 AT만 발급해
            // 잔액·내역은 계속 볼 수 있게 하고, 변경 요청은 복구 후 정상 재발급을 거치게 한다.
            log.warn("[토큰 재발급] Redis 장애 — 조회 전용 토큰 발급. userId={}", jwtUserInfo.userId(), e);
            return issueReadOnlyToken(jwtUserInfo.userId(), response);
        }

        // 점유 실패 = 이미 회전된 RT의 재사용 시도 → 탈취 의심으로 전체 세션 강제 로그아웃.
        if (!rotated) {
            log.warn("[토큰 재발급 실패] 이미 회전된 Refresh Token 재사용 감지 — userId={}", jwtUserInfo.userId());
            tokenBlacklistService.forceLogoutUser(jwtUserInfo.userId());
            throw new BusinessException(AuthErrorCode.REFRESH_TOKEN_INVALID);
        }

        // 회전 권한을 획득한 이 요청만 새 Access/Refresh Token을 발급한다.
        User user = userService.getUser(jwtUserInfo.userId());
        response.addHeader(HttpHeaders.SET_COOKIE,
                jwtTokenProvider.generateAccessTokenCookie(user).toString());
        response.addHeader(HttpHeaders.SET_COOKIE,
                jwtTokenProvider.generateRefreshTokenCookie(user).toString());
        log.info("[토큰 재발급 완료] userId={}", jwtUserInfo.userId());

        return ResponseEntity.ok().build();
    }

    private boolean checkAndRotate(String refreshToken, JwtUserInfo jwtUserInfo) {
        // 강제 로그아웃 마커 확인 — 블랙리스트(jti 단위)는 "이미 회전된 RT의 재사용"만 막을 뿐,
        // 마커 찍힌 시각 이전에 발급되어 아직 한 번도 안 쓴 RT는 그대로 통과해버린다.
        // 마커보다 이전에 발급된 RT라면 여기서도 차단해야 강제 로그아웃이 우회되지 않는다.
        if (tokenBlacklistService.isForceLogoutRequired(jwtUserInfo.userId(), jwtUserInfo.issuedAt())) {
            log.warn("[토큰 재발급 실패] 강제 로그아웃 대상 Refresh Token — userId={}", jwtUserInfo.userId());
            throw new BusinessException(AuthErrorCode.REFRESH_TOKEN_INVALID);
        }

        // RT 회전 권한을 원자적으로 점유한다 (SETNX). 동시에 같은 RT로 요청이 들어와도
        // 정확히 하나만 true를 받으므로 "확인 후 등록" 사이의 race window가 없다.
        return tokenBlacklistService.tryRotateRefreshToken(refreshToken);
    }

    private ResponseEntity<Void> issueReadOnlyToken(Long userId, HttpServletResponse response) {
        User user = userService.getUser(userId);
        if (user.getStatus() == UserStatus.WITHDRAWN) {
            throw new BusinessException(AuthErrorCode.REFRESH_TOKEN_INVALID);
        }
        response.addHeader(HttpHeaders.SET_COOKIE,
                jwtTokenProvider.generateReadOnlyAccessTokenCookie(user).toString());
        response.setHeader(JwtAuthenticationFilter.SERVICE_MODE_HEADER, JwtAuthenticationFilter.MODE_READ_ONLY);
        return ResponseEntity.ok().build();
    }
}
