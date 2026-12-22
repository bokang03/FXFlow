package com.fxflow.global.exception;


import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Path;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.List;

@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final String RECIPIENT_ACCOUNT_MESSAGE = "계좌번호를 다시 확인해주세요.";

    @ExceptionHandler(BusinessException.class)
    public ResponseEntity<ErrorResponse> handleBusiness(BusinessException e) {
        log.error("BusinessException: {}", e.getMessage());
        ErrorCode code = e.getErrorCode();
        return ResponseEntity
                .status(code.getStatus())
                .body(ErrorResponse.of(code.getCode(), e.getMessage(), null));

    }

    // @Valid 유효성 검사 실패 시 처리. @RequestBody 검증
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ErrorResponse> handleValidation(MethodArgumentNotValidException e) {
        log.error("MethodArgumentNotValidException 발생");
        List<ValidationError> errors = e.getBindingResult().getFieldErrors().stream()
                .map(err -> new ValidationError(err.getField(), err.getDefaultMessage()))
                .toList();

        return ResponseEntity
                .badRequest()
                .body(ErrorResponse.of("INVALID_INPUT", "입력값이 올바르지 않습니다.", errors));
    }

    // @Validated 유효성 검사 실패 처리. @RequestParam, @PathVariable 검증
    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<ErrorResponse> handleValidation(ConstraintViolationException e) {
        log.error("ConstraintViolationException 발생");
        List<ValidationError> errors = e.getConstraintViolations().stream()
                .map(v -> new ValidationError(extractField(v.getPropertyPath()), v.getMessage()))
                .toList();

        ErrorCode errorCode = GlobalErrorCode.INVALID_INPUT_VALUE; // 공통 에러 코드 사용
        return ResponseEntity
                .status(errorCode.getStatus())
                .body(ErrorResponse.of(errorCode.getCode(), errorCode.getMessage(), errors));
    }

    // ConstraintViolationException에서 필드명만 추출하는 헬퍼 메서드
    private String extractField(Path path) {
        String field = null;
        for (Path.Node node : path) {
            field = node.getName();
        }
        return field;
    }

    // 필수 요청 헤더 누락(예: Idempotency-Key) — 클라이언트 입력 오류이므로 400으로 응답한다.
    @ExceptionHandler(MissingRequestHeaderException.class)
    public ResponseEntity<ErrorResponse> handleMissingHeader(MissingRequestHeaderException e) {
        log.warn("Missing request header: {}", e.getHeaderName());
        return ResponseEntity
                .badRequest()
                .body(ErrorResponse.of("MISSING_HEADER", e.getHeaderName() + " 헤더가 필요합니다.", null));
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<ErrorResponse> handleDataIntegrity(DataIntegrityViolationException e) {
        String message = e.getMostSpecificCause().getMessage();

        if (message != null && (
                message.contains("uk_recipient_user_bank_account")
                        || message.contains("uk_mock_bank_account_bank_number_currency")
        )) {
            log.warn("Recipient account constraint violation: {}", message);
            return ResponseEntity
                    .badRequest()
                    .body(ErrorResponse.of(
                            "INVALID_RECIPIENT_ACCOUNT_NUMBER",
                            RECIPIENT_ACCOUNT_MESSAGE,
                            null
                    ));
        }

        log.error("DataIntegrityViolationException: ", e);
        ErrorCode errorCode = GlobalErrorCode.INTERNAL_SERVER_ERROR;
        return ResponseEntity
                .status(errorCode.getStatus())
                .body(ErrorResponse.from(errorCode));
    }

    // 요청 처리 도중 Redis가 끊긴 경우(견적 저장·조회 등) — 트랜잭션은 롤백되므로 조회 전용 안내로 응답한다.
    @ExceptionHandler(DataAccessException.class)
    public ResponseEntity<ErrorResponse> handleDataAccess(DataAccessException e) {
        if (!RedisFailures.isRedisFailure(e)) {
            return handleException(e);
        }
        log.error("Redis 장애로 요청을 처리하지 못함: ", e);
        ErrorCode errorCode = GlobalErrorCode.READ_ONLY_MODE;
        return ResponseEntity
                .status(errorCode.getStatus())
                .body(ErrorResponse.from(errorCode));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorResponse> handleException(Exception e) {
        log.error("Unhandled Exception: ", e);
        ErrorCode errorCode = GlobalErrorCode.INTERNAL_SERVER_ERROR;
        return ResponseEntity
                .status(errorCode.getStatus())
                .body(ErrorResponse.from(errorCode));
    }
}
