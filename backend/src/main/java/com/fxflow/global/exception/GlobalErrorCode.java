package com.fxflow.global.exception;

import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;

@Getter
@RequiredArgsConstructor
public enum GlobalErrorCode implements ErrorCode {

    DUPLICATE_REQUEST(HttpStatus.CONFLICT, "G-004", "이미 처리된 요청입니다. 처리 결과를 확인해 주세요."),
    INVALID_INPUT_VALUE(HttpStatus.BAD_REQUEST, "G-001", "입력값이 올바르지 않습니다."),
    INTERNAL_SERVER_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "G-002", "서버 내부 오류가 발생했습니다.");

    private final HttpStatus status;
    private final String code;
    private final String message;
}