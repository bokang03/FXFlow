package com.fxflow.domain.wallet.errorcode;

import com.fxflow.global.exception.ErrorCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;

@Getter
@RequiredArgsConstructor
public enum ExchangeErrorCode implements ErrorCode {

    FEE_RATE_NOT_FOUND(HttpStatus.NOT_FOUND, "FEE_RATE_NOT_FOUND", "요청한 통화쌍의 수수료율 정보를 찾을 수 없습니다."),
    QUOTE_NOT_FOUND(HttpStatus.NOT_FOUND, "QUOTE_NOT_FOUND", "환전 견적 정보를 찾을 수 없습니다."),
    MINIMUM_AMOUNT_NOT_MET(HttpStatus.BAD_REQUEST, "MINIMUM_AMOUNT_NOT_MET", "환전 최소 금액 이상이어야 합니다."),
    INVALID_IDEMPOTENCY_KEY(HttpStatus.BAD_REQUEST, "INVALID_IDEMPOTENCY_KEY", "Idempotency-Key 값이 올바르지 않습니다."),
    IDEMPOTENCY_KEY_CONFLICT(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_CONFLICT", "이미 사용된 Idempotency-Key입니다."),
    INVALID_IDEMPOTENCY_REQUEST(HttpStatus.CONFLICT, "INVALID_IDEMPOTENCY_REQUEST", "동일 Idempotency-Key로 다른 환전 요청을 처리할 수 없습니다."),
    QUOTE_ALREADY_USED(HttpStatus.CONFLICT, "QUOTE_ALREADY_USED", "이미 환전에 사용된 견적입니다. 거래내역을 확인해 주세요."),
    ;

    private final HttpStatus status;
    private final String code;
    private final String message;
}
