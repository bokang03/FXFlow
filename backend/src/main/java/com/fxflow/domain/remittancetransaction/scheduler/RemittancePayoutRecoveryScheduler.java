package com.fxflow.domain.remittancetransaction.scheduler;

import com.fxflow.domain.remittancetransaction.service.RemittancePayoutRecoveryService;
import com.fxflow.global.util.KstClock;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(
        prefix = "remittance.payout-recovery",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = true
)
public class RemittancePayoutRecoveryScheduler {

    private final RemittancePayoutRecoveryService remittancePayoutRecoveryService;

    /**
     * 입금 확인 후 지급이 유실된 해외송금을 주기적으로 다시 처리한다.
     * 스케줄 스레드 풀은 spring.task.scheduling.pool.size로 늘려 다른 스케줄러와 서로 막지 않게 한다.
     */
    @Scheduled(
            fixedDelayString = "${remittance.payout-recovery.fixed-delay-ms:60000}",
            initialDelayString = "${remittance.payout-recovery.fixed-delay-ms:60000}"
    )
    public void recoverStuckPayouts() {
        int attempted = remittancePayoutRecoveryService.recoverStuckPayouts(KstClock.now());

        if (attempted > 0) {
            log.info("해외송금 지급 복구 재시도 완료. count={}", attempted);
        }
    }
}
