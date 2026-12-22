package com.fxflow.global.exception;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;

import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;

class GlobalExceptionHandlerTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @Test
    @DisplayName("멱등 키·견적 유니크 제약 위반은 500이 아니라 409로 응답한다")
    void duplicateRequest_returnsConflict() {
        for (String column : new String[]{"idempotency_key", "quote_id"}) {
            assertThat(statusOf("Key (" + column + ")=(abc) already exists.")).isEqualTo(409);
        }
    }

    @Test
    @DisplayName("그 밖의 무결성 위반은 기존대로 500으로 응답한다")
    void otherViolation_returnsServerError() {
        assertThat(statusOf("Key (email)=(abc) already exists.")).isEqualTo(500);
    }

    private int statusOf(String detail) {
        return handler.handleDataIntegrity(new DataIntegrityViolationException(
                "could not execute statement",
                new SQLException("ERROR: duplicate key value violates unique constraint \"uk\"\n  Detail: " + detail)
        )).getStatusCode().value();
    }
}
