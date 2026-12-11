package com.fxflow.domain.remittancetransaction.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fxflow.domain.remittancetransaction.config.RemittancePayoutRecoveryProperties;
import com.fxflow.domain.remittancetransaction.enums.TransferStatus;
import com.fxflow.domain.remittancetransaction.repository.RemittanceTransactionRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Pageable;

@ExtendWith(MockitoExtension.class)
class RemittancePayoutRecoveryServiceTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 11, 17, 0, 0);
    private static final LocalDateTime THRESHOLD = NOW.minusSeconds(120);
    private static final int MAX_ATTEMPTS = 5;

    @Mock
    private RemittanceTransactionRepository remittanceTransactionRepository;

    @Mock
    private RemittancePayoutService remittancePayoutService;

    private SimpleMeterRegistry meterRegistry;
    private RemittancePayoutRecoveryService recoveryService;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        recoveryService = new RemittancePayoutRecoveryService(
                remittanceTransactionRepository,
                remittancePayoutService,
                new RemittancePayoutRecoveryProperties(true, 60_000L, 120L, MAX_ATTEMPTS, 50),
                meterRegistry
        );
    }

    @Test
    @DisplayName("고착 건이 없으면 후보 조회 없이 종료하고 지표를 0으로 둔다")
    void recover_noStuck_returnsZero() {
        when(remittanceTransactionRepository.countStuckFunded(TransferStatus.FUNDED, THRESHOLD)).thenReturn(0L);

        int attempted = recoveryService.recoverStuckPayouts(NOW);

        assertThat(attempted).isZero();
        verify(remittanceTransactionRepository, never())
                .findPayoutRecoveryCandidateIds(any(), any(), any(), any(Pageable.class));
        assertThat(meterRegistry.get("fxflow.remittance.payout.stuck").gauge().value()).isZero();
    }

    @Test
    @DisplayName("선점에 성공한 FUNDED 건만 지급 흐름을 다시 태운다")
    void recover_claimed_processesPayout() {
        givenCandidates(10L);
        when(remittanceTransactionRepository.markManualReviewIfExhausted(
                eq(10L), eq(TransferStatus.FUNDED), eq(TransferStatus.MANUAL_REVIEW), eq(MAX_ATTEMPTS), anyString()))
                .thenReturn(0);
        when(remittanceTransactionRepository.claimPayoutRetry(10L, TransferStatus.FUNDED, MAX_ATTEMPTS, NOW, THRESHOLD))
                .thenReturn(1);

        int attempted = recoveryService.recoverStuckPayouts(NOW);

        assertThat(attempted).isEqualTo(1);
        verify(remittancePayoutService).processPayout(10L);
        assertThat(meterRegistry.get("fxflow.remittance.payout.stuck").gauge().value()).isEqualTo(1.0);
        assertThat(meterRegistry.get("fxflow.remittance.payout.recovery").tag("result", "attempted").counter().count())
                .isEqualTo(1.0);
    }

    @Test
    @DisplayName("다른 인스턴스가 먼저 선점해 0행이 갱신되면 지급하지 않는다")
    void recover_claimLost_skipsPayout() {
        givenCandidates(10L);
        when(remittanceTransactionRepository.markManualReviewIfExhausted(
                eq(10L), any(), any(), anyInt(), anyString()))
                .thenReturn(0);
        when(remittanceTransactionRepository.claimPayoutRetry(10L, TransferStatus.FUNDED, MAX_ATTEMPTS, NOW, THRESHOLD))
                .thenReturn(0);

        int attempted = recoveryService.recoverStuckPayouts(NOW);

        assertThat(attempted).isZero();
        verify(remittancePayoutService, never()).processPayout(any());
    }

    @Test
    @DisplayName("재시도 한도를 다 쓴 건은 MANUAL_REVIEW로 옮기고 더 이상 지급을 시도하지 않는다")
    void recover_exhausted_movesToManualReview() {
        givenCandidates(10L);
        when(remittanceTransactionRepository.markManualReviewIfExhausted(
                eq(10L), eq(TransferStatus.FUNDED), eq(TransferStatus.MANUAL_REVIEW), eq(MAX_ATTEMPTS), anyString()))
                .thenReturn(1);

        int attempted = recoveryService.recoverStuckPayouts(NOW);

        assertThat(attempted).isZero();
        verify(remittanceTransactionRepository, never())
                .claimPayoutRetry(any(), any(), anyInt(), any(), any());
        verify(remittancePayoutService, never()).processPayout(any());
        assertThat(meterRegistry.get("fxflow.remittance.payout.recovery").tag("result", "manual_review").counter().count())
                .isEqualTo(1.0);
    }

    @Test
    @DisplayName("한 건에서 예외가 나도 나머지 건은 계속 복구한다")
    void recover_oneFails_continuesOthers() {
        givenCandidates(10L, 11L);
        when(remittanceTransactionRepository.markManualReviewIfExhausted(
                any(), any(), any(), anyInt(), anyString()))
                .thenReturn(0);
        when(remittanceTransactionRepository.claimPayoutRetry(any(), eq(TransferStatus.FUNDED), eq(MAX_ATTEMPTS), eq(NOW), eq(THRESHOLD)))
                .thenReturn(1);
        doThrow(new IllegalStateException("예상치 못한 오류")).when(remittancePayoutService).processPayout(10L);

        int attempted = recoveryService.recoverStuckPayouts(NOW);

        assertThat(attempted).isEqualTo(1);
        verify(remittancePayoutService).processPayout(11L);
    }

    private void givenCandidates(Long... ids) {
        when(remittanceTransactionRepository.countStuckFunded(TransferStatus.FUNDED, THRESHOLD))
                .thenReturn((long) ids.length);
        when(remittanceTransactionRepository.findPayoutRecoveryCandidateIds(
                eq(TransferStatus.FUNDED), eq(THRESHOLD), eq(THRESHOLD), any(Pageable.class)))
                .thenReturn(List.of(ids));
    }
}
