package com.fxflow.domain.remittancetransaction.service;

import com.fxflow.domain.remittancetransaction.config.RemittancePayoutRecoveryProperties;
import com.fxflow.domain.remittancetransaction.enums.TransferStatus;
import com.fxflow.domain.remittancetransaction.repository.RemittanceTransactionRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

/**
 * 입금 확인(FUNDED) 후 지급으로 넘어가지 못한 해외송금을 복구한다.
 *
 * 정상 경로는 입금 확인 트랜잭션의 afterCommit 콜백에서 즉시 지급한다. 그 콜백은 JVM 메모리에만 있으므로
 * 커밋 직후 서버가 죽거나, 지급/환불 트랜잭션이 모두 롤백되면 거래가 FUNDED에 머문다.
 * 이 서비스는 유예 시간이 지난 FUNDED 건을 찾아 같은 지급 흐름(RemittancePayoutService)을 다시 태운다.
 *
 * 안전성:
 * - 재시도마다 조건부 UPDATE(claimPayoutRetry)로 먼저 선점하고, 1행이 갱신된 경우에만 지급을 시도한다.
 *   여러 인스턴스가 동시에 돌아도 같은 건을 같은 주기에 중복 처리하지 않는다.
 * - 지급 자체도 RemittancePayoutProcessor가 행 잠금 + FUNDED 확인으로 멱등하게 처리하고,
 *   환불도 FUNDED일 때만 실행되므로 정상 경로와 겹쳐도 이중 지급/환불이 생기지 않는다.
 * - 재시도 상한을 넘으면 MANUAL_REVIEW로 옮기고 무한 재시도하지 않는다.
 */
@Slf4j
@Service
public class RemittancePayoutRecoveryService {

    static final String MANUAL_REVIEW_REASON = "지급 복구 재시도 한도 초과. 운영자 확인이 필요합니다.";

    private final RemittanceTransactionRepository remittanceTransactionRepository;
    private final RemittancePayoutService remittancePayoutService;
    private final RemittancePayoutRecoveryProperties properties;

    private final AtomicLong stuckFundedCount = new AtomicLong();
    private final Counter attemptedCounter;
    private final Counter manualReviewCounter;
    private final Counter claimSkippedCounter;

    public RemittancePayoutRecoveryService(
            RemittanceTransactionRepository remittanceTransactionRepository,
            RemittancePayoutService remittancePayoutService,
            RemittancePayoutRecoveryProperties properties,
            MeterRegistry meterRegistry
    ) {
        this.remittanceTransactionRepository = remittanceTransactionRepository;
        this.remittancePayoutService = remittancePayoutService;
        this.properties = properties;

        Gauge.builder("fxflow.remittance.payout.stuck", stuckFundedCount, AtomicLong::get)
                .description("유예 시간이 지나도록 FUNDED에 머문 해외송금 건수 (마지막 복구 실행 기준)")
                .register(meterRegistry);
        this.attemptedCounter = Counter.builder("fxflow.remittance.payout.recovery")
                .tag("result", "attempted")
                .description("지급 복구 스케줄러 처리 결과")
                .register(meterRegistry);
        this.manualReviewCounter = Counter.builder("fxflow.remittance.payout.recovery")
                .tag("result", "manual_review")
                .register(meterRegistry);
        this.claimSkippedCounter = Counter.builder("fxflow.remittance.payout.recovery")
                .tag("result", "claim_skipped")
                .register(meterRegistry);
    }

    /**
     * 복구 대상 FUNDED 건을 한 배치 처리하고, 지급을 다시 시도한 건수를 반환한다.
     * 이 메서드는 트랜잭션을 열지 않는다. 선점/상태 전환/지급/환불이 각자 짧은 트랜잭션으로 커밋된다.
     */
    public int recoverStuckPayouts(LocalDateTime now) {
        LocalDateTime threshold = now.minusSeconds(properties.gracePeriodSeconds());

        long stuckCount = remittanceTransactionRepository.countStuckFunded(TransferStatus.FUNDED, threshold);
        stuckFundedCount.set(stuckCount);
        if (stuckCount == 0) {
            return 0;
        }

        log.warn("해외송금 지급 고착 건 감지. FUNDED 상태로 {}초 이상 머문 건수={}", properties.gracePeriodSeconds(), stuckCount);

        List<Long> candidateIds = remittanceTransactionRepository.findPayoutRecoveryCandidateIds(
                TransferStatus.FUNDED,
                threshold,
                threshold,
                PageRequest.of(0, properties.batchSize())
        );

        int attempted = 0;
        for (Long transferId : candidateIds) {
            try {
                if (recoverOne(transferId, now, threshold)) {
                    attempted++;
                }
            } catch (RuntimeException e) {
                // 한 건의 실패가 배치 전체를 멈추지 않도록 한다. 다음 주기에 다시 대상이 된다.
                log.error("해외송금 지급 복구 중 예외. transferId={}", transferId, e);
            }
        }

        return attempted;
    }

    private boolean recoverOne(Long transferId, LocalDateTime now, LocalDateTime threshold) {
        int movedToManualReview = remittanceTransactionRepository.markManualReviewIfExhausted(
                transferId,
                TransferStatus.FUNDED,
                TransferStatus.MANUAL_REVIEW,
                properties.maxAttempts(),
                MANUAL_REVIEW_REASON
        );
        if (movedToManualReview == 1) {
            manualReviewCounter.increment();
            log.error(
                    "[CRITICAL-FINANCIAL-ERROR] 해외송금 지급 복구 재시도 {}회 초과. MANUAL_REVIEW로 전환했습니다. "
                            + "송금자 입금액은 회사 KRW 풀에 있습니다. transferId={}",
                    properties.maxAttempts(),
                    transferId
            );
            return false;
        }

        int claimed = remittanceTransactionRepository.claimPayoutRetry(
                transferId,
                TransferStatus.FUNDED,
                properties.maxAttempts(),
                now,
                threshold
        );
        if (claimed != 1) {
            // 다른 인스턴스가 먼저 선점했거나, 그 사이 정상 경로가 처리해 FUNDED가 아니게 된 경우다.
            claimSkippedCounter.increment();
            log.debug("해외송금 지급 복구 선점 실패(이미 처리 중이거나 완료). transferId={}", transferId);
            return false;
        }

        log.warn("해외송금 지급 복구 재시도. transferId={}", transferId);
        attemptedCounter.increment();
        remittancePayoutService.processPayout(transferId);
        return true;
    }
}
