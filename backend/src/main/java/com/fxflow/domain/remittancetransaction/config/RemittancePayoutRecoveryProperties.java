package com.fxflow.domain.remittancetransaction.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 해외송금 지급 복구 스케줄러 설정.
 *
 * @param enabled            스케줄러 on/off
 * @param fixedDelayMs       실행 주기(ms)
 * @param gracePeriodSeconds 입금 확인 후, 그리고 직전 재시도 후 이 시간이 지나야 복구 대상으로 본다.
 *                           afterCommit 즉시 지급이 정상적으로 끝날 시간을 충분히 준다.
 * @param maxAttempts        재시도 상한. 넘으면 MANUAL_REVIEW로 전환한다.
 * @param batchSize          한 번 실행에서 처리할 최대 건수
 */
@ConfigurationProperties(prefix = "remittance.payout-recovery")
public record RemittancePayoutRecoveryProperties(
        Boolean enabled,
        Long fixedDelayMs,
        Long gracePeriodSeconds,
        Integer maxAttempts,
        Integer batchSize
) {

    public RemittancePayoutRecoveryProperties {
        enabled = enabled == null || enabled;
        fixedDelayMs = fixedDelayMs == null ? 60_000L : fixedDelayMs;
        gracePeriodSeconds = gracePeriodSeconds == null ? 120L : gracePeriodSeconds;
        maxAttempts = maxAttempts == null ? 5 : maxAttempts;
        batchSize = batchSize == null ? 50 : batchSize;
    }
}
