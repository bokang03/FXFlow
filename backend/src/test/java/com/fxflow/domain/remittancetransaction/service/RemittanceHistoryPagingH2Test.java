package com.fxflow.domain.remittancetransaction.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.fxflow.domain.remittancetransaction.dto.response.RemittanceTransactionPageResponse;
import com.fxflow.domain.remittancetransaction.dto.response.RemittanceTransactionSummaryResponse;
import com.fxflow.domain.remittancetransaction.entity.Recipient;
import com.fxflow.domain.remittancetransaction.entity.RemittanceTransaction;
import com.fxflow.domain.remittancetransaction.enums.RemittanceMethod;
import com.fxflow.domain.remittancetransaction.enums.RemittanceReason;
import com.fxflow.domain.remittancetransaction.enums.TransferStatus;
import com.fxflow.domain.remittancetransaction.repository.RecipientRepository;
import com.fxflow.domain.remittancetransaction.repository.RemittanceTransactionRepository;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 해외송금 내역 목록의 필터와 페이지 경계를 H2에서 검증한다.
 */
@SpringBootTest
@ActiveProfiles("h2")
@TestPropertySource(properties = {
        "spring.sql.init.mode=never",
        "remittance.payout-recovery.enabled=false"
})
class RemittanceHistoryPagingH2Test {

    private static final Long USER_ID = 1L;
    private static final LocalDateTime BASE = LocalDateTime.of(2026, 12, 10, 12, 0);

    @Autowired
    private RemittanceTransactionService remittanceTransactionService;

    @Autowired
    private RemittanceTransactionRepository remittanceTransactionRepository;

    @Autowired
    private RecipientRepository recipientRepository;

    @Autowired
    private EntityManager entityManager;

    @Autowired
    private TransactionTemplate transactionTemplate;

    private Recipient john;
    private Recipient jane;

    @BeforeEach
    void setUp() {
        john = saveRecipient("John Doe");
        jane = saveRecipient("Jane Roe");
    }

    @AfterEach
    void tearDown() {
        remittanceTransactionRepository.deleteAll();
        recipientRepository.deleteAll();
    }

    @Test
    @DisplayName("생성 시각이 같은 거래도 페이지 사이에서 중복되거나 빠지지 않는다")
    void sameCreatedAt_isStableAcrossPages() {
        List<Long> saved = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            saved.add(save(USER_ID, i % 2 == 0 ? john : jane, TransferStatus.COMPLETED, BASE));
        }

        List<Long> paged = new ArrayList<>();
        for (int page = 0; page < 3; page++) {
            paged.addAll(ids(remittanceTransactionService.getTransfers(USER_ID, null, null, null, page, 2)));
        }

        assertThat(paged).containsExactlyElementsOf(saved.reversed());
    }

    @Test
    @DisplayName("상태를 여러 개 지정하면 해당 상태만 세고, 전체 건수도 필터 기준으로 돌려준다")
    void statusFilter() {
        Long pending = save(USER_ID, john, TransferStatus.PENDING, BASE);
        save(USER_ID, john, TransferStatus.COMPLETED, BASE.plusMinutes(1));
        Long review = save(USER_ID, jane, TransferStatus.MANUAL_REVIEW, BASE.plusMinutes(2));

        RemittanceTransactionPageResponse response = remittanceTransactionService.getTransfers(
                USER_ID, List.of(TransferStatus.PENDING, TransferStatus.MANUAL_REVIEW), null, null, 0, 1);

        assertThat(ids(response)).containsExactly(review);
        assertThat(response.data().getFirst().recipientName()).isEqualTo("Jane Roe");
        assertThat(response.totalElements()).isEqualTo(2);
        assertThat(ids(remittanceTransactionService.getTransfers(
                USER_ID, List.of(TransferStatus.PENDING, TransferStatus.MANUAL_REVIEW), null, null, 1, 1)))
                .containsExactly(pending);
    }

    @Test
    @DisplayName("종료일은 그날의 마지막 순간까지 포함하고, 다른 사용자의 거래는 나오지 않는다")
    void dateFilter() {
        LocalDate day = LocalDate.of(2026, 12, 10);
        save(USER_ID, john, TransferStatus.COMPLETED, day.atStartOfDay().minusNanos(1000));
        Long first = save(USER_ID, john, TransferStatus.COMPLETED, day.atStartOfDay());
        Long last = save(USER_ID, john, TransferStatus.COMPLETED, day.plusDays(1).atStartOfDay().minusNanos(1000));
        save(USER_ID, john, TransferStatus.COMPLETED, day.plusDays(1).atStartOfDay());
        save(2L, john, TransferStatus.COMPLETED, BASE);

        RemittanceTransactionPageResponse response =
                remittanceTransactionService.getTransfers(USER_ID, null, day, day, 0, 20);

        assertThat(ids(response)).containsExactly(last, first);
    }

    private List<Long> ids(RemittanceTransactionPageResponse response) {
        return response.data().stream().map(RemittanceTransactionSummaryResponse::transferId).toList();
    }

    private Recipient saveRecipient(String name) {
        return recipientRepository.save(Recipient.create(
                USER_ID, name, "US", "USD", "Chase", "US-" + UUID.randomUUID().toString().substring(0, 8)));
    }

    private Long save(Long userId, Recipient recipient, TransferStatus status, LocalDateTime createdAt) {
        Long id = remittanceTransactionRepository.saveAndFlush(RemittanceTransaction.create(
                userId,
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
        )).getId();
        // createdAt은 감사(auditing)로만 채워지므로 테스트에서는 직접 바꾼다.
        transactionTemplate.executeWithoutResult(tx -> entityManager
                .createQuery("update RemittanceTransaction r set r.createdAt = :createdAt, r.status = :status where r.id = :id")
                .setParameter("createdAt", createdAt)
                .setParameter("status", status)
                .setParameter("id", id)
                .executeUpdate());
        return id;
    }
}
