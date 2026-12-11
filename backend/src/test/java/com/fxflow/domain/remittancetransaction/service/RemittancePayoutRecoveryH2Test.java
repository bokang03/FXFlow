package com.fxflow.domain.remittancetransaction.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fxflow.domain.companypool.service.CompanyPoolService;
import com.fxflow.domain.mockbankaccount.service.MockBankAccountService;
import com.fxflow.domain.remittancetransaction.entity.Recipient;
import com.fxflow.domain.remittancetransaction.entity.RemittanceTransaction;
import com.fxflow.domain.remittancetransaction.enums.RemittanceMethod;
import com.fxflow.domain.remittancetransaction.enums.RemittanceReason;
import com.fxflow.domain.remittancetransaction.enums.TransferStatus;
import com.fxflow.domain.remittancetransaction.repository.RecipientRepository;
import com.fxflow.domain.remittancetransaction.repository.RemittanceTransactionRepository;
import com.fxflow.global.util.KstClock;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * 지급 복구 스케줄러의 조회/선점/상태 전환 쿼리와 실제 지급 흐름(Processor, RefundService)을 H2에서 검증한다.
 * 잔액 이동(회사 풀, 모의계좌)은 별도 테스트가 있으므로 여기서는 Mock으로 호출 횟수만 확인한다.
 */
@SpringBootTest
@ActiveProfiles("h2")
@TestPropertySource(properties = {
        "spring.sql.init.mode=never",
        "remittance.payout-recovery.enabled=false",
        "remittance.payout-recovery.grace-period-seconds=120",
        "remittance.payout-recovery.max-attempts=3"
})
class RemittancePayoutRecoveryH2Test {

    @Autowired
    private RemittancePayoutRecoveryService recoveryService;

    @Autowired
    private RemittanceTransactionRepository remittanceTransactionRepository;

    @Autowired
    private RecipientRepository recipientRepository;

    @MockitoBean
    private CompanyPoolService companyPoolService;

    @MockitoBean
    private MockBankAccountService mockBankAccountService;

    private Recipient recipient;

    @BeforeEach
    void setUp() {
        recipient = recipientRepository.save(Recipient.create(
                1L, "John Doe", "US", "USD", "Chase", "US-" + UUID.randomUUID().toString().substring(0, 8)
        ));
        when(mockBankAccountService.depositForRemittance(
                anyString(), anyString(), anyString(), any(BigDecimal.class), anyString(), anyString()))
                .thenReturn(99L);
    }

    @AfterEach
    void tearDown() {
        remittanceTransactionRepository.deleteAll();
        recipientRepository.deleteAll();
    }

    @Test
    @DisplayName("유예 시간이 지난 FUNDED 건은 지급을 다시 시도해 COMPLETED가 된다")
    void stuckFunded_isRecoveredToCompleted() {
        LocalDateTime now = KstClock.now();
        Long transferId = saveFunded(now.minusMinutes(10), 0);

        int attempted = recoveryService.recoverStuckPayouts(now);

        RemittanceTransaction reloaded = remittanceTransactionRepository.findById(transferId).orElseThrow();
        assertThat(attempted).isEqualTo(1);
        assertThat(reloaded.getStatus()).isEqualTo(TransferStatus.COMPLETED);
        assertThat(reloaded.getTargetMockAccountId()).isEqualTo(99L);
        assertThat(reloaded.getPayoutAttemptCount()).isEqualTo(1);
        assertThat(reloaded.getLastPayoutAttemptAt()).isCloseTo(now, within(1, ChronoUnit.MILLIS));
        verify(companyPoolService, times(1))
                .withdrawForRemittance(anyString(), eq("USD"), any(BigDecimal.class), anyString());
    }

    @Test
    @DisplayName("막 입금 확인된 FUNDED 건은 정상 경로(afterCommit)에 맡기고 건드리지 않는다")
    void freshFunded_isNotTouched() {
        LocalDateTime now = KstClock.now();
        Long transferId = saveFunded(now.minusSeconds(10), 0);

        int attempted = recoveryService.recoverStuckPayouts(now);

        RemittanceTransaction reloaded = remittanceTransactionRepository.findById(transferId).orElseThrow();
        assertThat(attempted).isZero();
        assertThat(reloaded.getStatus()).isEqualTo(TransferStatus.FUNDED);
        assertThat(reloaded.getPayoutAttemptCount()).isZero();
        verify(companyPoolService, never()).withdrawForRemittance(anyString(), anyString(), any(), anyString());
    }

    @Test
    @DisplayName("직전 재시도 후 유예 시간이 지나지 않았으면 다시 시도하지 않는다")
    void recentlyAttempted_isBackedOff() {
        LocalDateTime now = KstClock.now();
        Long transferId = saveFunded(now.minusMinutes(10), 1);
        RemittanceTransaction transaction = remittanceTransactionRepository.findById(transferId).orElseThrow();
        ReflectionTestUtils.setField(transaction, "lastPayoutAttemptAt", now.minusSeconds(30));
        remittanceTransactionRepository.saveAndFlush(transaction);

        int attempted = recoveryService.recoverStuckPayouts(now);

        assertThat(attempted).isZero();
        assertThat(remittanceTransactionRepository.findById(transferId).orElseThrow().getStatus())
                .isEqualTo(TransferStatus.FUNDED);
    }

    @Test
    @DisplayName("재시도 한도를 다 쓴 FUNDED 건은 MANUAL_REVIEW로 전환되고 지급하지 않는다")
    void exhaustedFunded_movesToManualReview() {
        LocalDateTime now = KstClock.now();
        Long transferId = saveFunded(now.minusMinutes(30), 3);

        int attempted = recoveryService.recoverStuckPayouts(now);

        RemittanceTransaction reloaded = remittanceTransactionRepository.findById(transferId).orElseThrow();
        assertThat(attempted).isZero();
        assertThat(reloaded.getStatus()).isEqualTo(TransferStatus.MANUAL_REVIEW);
        assertThat(reloaded.getFailureReason()).isEqualTo(RemittancePayoutRecoveryService.MANUAL_REVIEW_REASON);
        verify(companyPoolService, never()).withdrawForRemittance(anyString(), anyString(), any(), anyString());
    }

    @Test
    @DisplayName("두 인스턴스가 동시에 복구를 돌려도 지급은 한 번만 일어난다")
    void concurrentRecovery_paysOnlyOnce() throws InterruptedException {
        LocalDateTime now = KstClock.now();
        Long transferId = saveFunded(now.minusMinutes(10), 0);

        int threads = 2;
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        for (int i = 0; i < threads; i++) {
            executor.submit(() -> {
                try {
                    start.await();
                    recoveryService.recoverStuckPayouts(now);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertThat(done.await(30, TimeUnit.SECONDS)).isTrue();
        executor.shutdown();

        RemittanceTransaction reloaded = remittanceTransactionRepository.findById(transferId).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(TransferStatus.COMPLETED);
        assertThat(reloaded.getPayoutAttemptCount()).isEqualTo(1);
        verify(companyPoolService, times(1))
                .withdrawForRemittance(anyString(), eq("USD"), any(BigDecimal.class), anyString());
    }

    private Long saveFunded(LocalDateTime fundedAt, int payoutAttemptCount) {
        RemittanceTransaction transaction = RemittanceTransaction.create(
                1L,
                recipient.getId(),
                recipient.getName(),
                recipient.getCountryCode(),
                recipient.getCurrencyCode(),
                recipient.getBankName(),
                recipient.getAccountNumber(),
                null,
                RemittanceMethod.BANK_TRANSFER.name(),
                null,
                null,
                "KRW",
                new BigDecimal("1000000.00"),
                "USD",
                new BigDecimal("736.52"),
                new BigDecimal("1351.00000000"),
                new BigDecimal("10000.00"),
                new BigDecimal("1000000.00"),
                new BigDecimal("736.52"),
                RemittanceReason.LIVING_EXPENSES.name(),
                "생활비 송금",
                UUID.randomUUID().toString(),
                "JNL-" + UUID.randomUUID()
        );
        transaction.fund(30L);
        ReflectionTestUtils.setField(transaction, "fundedAt", fundedAt);
        ReflectionTestUtils.setField(transaction, "payoutAttemptCount", payoutAttemptCount);
        return remittanceTransactionRepository.saveAndFlush(transaction).getId();
    }
}
