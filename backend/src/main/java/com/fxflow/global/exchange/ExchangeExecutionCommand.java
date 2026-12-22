package com.fxflow.global.exchange;

import java.math.BigDecimal;

/**
 * 즉시 환전 체결 요청 — 다른 도메인(예: 예약 환전 체결)이 wallet 에 환전 실행을 요청할 때 전달.
 * 적용 환율은 호출 시점의 시세로 결정되며, 이 커맨드에는 담지 않음.
 */
public record ExchangeExecutionCommand(
        Long userId,
        String fromCurrency,
        String toCurrency,
        BigDecimal amount,
        String idempotencyKey   // 같은 체결을 다시 요청해도 한 번만 실행되게 하는 키
) {

    /** 서버가 만드는 멱등 키의 접두어. 사용자가 보내는 키에는 허용하지 않는다. */
    public static final String RESERVED_KEY_PREFIX = "reservation:";

    /** 예약 한 건은 한 번만 체결되므로 예약 ID 로 키를 고정한다. */
    public static String reservationKey(Long reservationId) {
        return RESERVED_KEY_PREFIX + reservationId;
    }
}
