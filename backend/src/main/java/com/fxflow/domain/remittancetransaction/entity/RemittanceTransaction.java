package com.fxflow.domain.remittancetransaction.entity;

import com.fxflow.domain.remittancetransaction.enums.TransferStatus;
import com.fxflow.global.entity.BaseEntity;
import com.fxflow.global.util.KstClock;
import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDateTime;

@Entity
@Table(name = "remittance_transactions", indexes = {
        @Index(name = "idx_remittance_user_created", columnList = "user_id, created_at DESC")
})
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class RemittanceTransaction extends BaseEntity {

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "journal_id", length = 100)
    private String journalId;

    @Column(name = "recipient_id", nullable = false)
    private Long recipientId;

    @Column(name = "recipient_name", length = 100, nullable = false)
    private String recipientName;

    @Column(name = "recipient_country_code", length = 10, nullable = false)
    private String recipientCountryCode;

    @Column(name = "recipient_currency_code", length = 10, nullable = false)
    private String recipientCurrencyCode;

    @Column(name = "recipient_bank_name", length = 100, nullable = false)
    private String recipientBankName;

    @Column(name = "recipient_account_number", length = 50, nullable = false)
    private String recipientAccountNumber;

    @Column(name = "target_user_id")
    private Long targetUserId;

    @Column(name = "method", length = 30, nullable = false)
    private String method;

    @Column(name = "source_mock_account_id")
    private Long sourceMockAccountId;

    @Column(name = "target_mock_account_id")
    private Long targetMockAccountId;

    @Column(name = "send_currency", length = 10, nullable = false)
    private String sendCurrency;

    @Column(name = "send_amount", precision = 18, scale = 8, nullable = false)
    private BigDecimal sendAmount;

    @Column(name = "receive_currency", length = 10, nullable = false)
    private String receiveCurrency;

    @Column(name = "receive_amount", precision = 18, scale = 8, nullable = false)
    private BigDecimal receiveAmount;

    @Column(name = "applied_rate", precision = 18, scale = 8, nullable = false)
    private BigDecimal appliedRate;

    @Column(name = "fee_amount", precision = 18, scale = 8, nullable = false)
    private BigDecimal feeAmount;

    @Column(name = "amount_krw", precision = 18, scale = 8, nullable = false)
    private BigDecimal amountKrw;

    @Column(name = "amount_usd", precision = 18, scale = 8, nullable = false)
    private BigDecimal amountUsd;

    @Column(name = "reason", length = 50, nullable = false)
    private String reason;

    @Column(name = "reason_detail", length = 255)
    private String reasonDetail;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", length = 30, nullable = false)
    private TransferStatus status;

    @Column(name = "idempotency_key", length = 100, nullable = false, unique = true)
    private String idempotencyKey;

    /**
     * 주문에 사용한 견적. 같은 견적으로 주문이 두 번 생기는 것을 DB에서도 막는다. (컬럼 추가 이전 주문은 null)
     */
    @Column(name = "quote_id", length = 36, unique = true)
    private String quoteId;

    @Column(name = "failure_reason", columnDefinition = "TEXT")
    private String failureReason;

    /**
     * 입금 확인(FUNDED) 시각(KST). 지급 복구 스케줄러가 유예 시간을 계산하는 기준이다.
     * BaseEntity.updatedAt은 JVM 기본 타임존을 따르므로 KstClock과 섞어 비교하지 않기 위해 별도로 둔다.
     */
    @Column(name = "funded_at")
    private LocalDateTime fundedAt;

    /**
     * 지급 복구 스케줄러가 이 거래의 지급을 재시도한 횟수.
     * 기존 행에도 안전하게 컬럼이 추가되도록 DB 기본값 0을 둔다.
     */
    @Column(name = "payout_attempt_count", nullable = false, columnDefinition = "integer default 0")
    private int payoutAttemptCount = 0;

    /**
     * 지급 복구 스케줄러가 마지막으로 재시도를 선점한 시각(KST).
     */
    @Column(name = "last_payout_attempt_at")
    private LocalDateTime lastPayoutAttemptAt;

    private RemittanceTransaction(
            Long userId,
            Long recipientId,
            String recipientName,
            String recipientCountryCode,
            String recipientCurrencyCode,
            String recipientBankName,
            String recipientAccountNumber,
            Long targetUserId,
            String method,
            Long sourceMockAccountId,
            Long targetMockAccountId,
            String sendCurrency,
            BigDecimal sendAmount,
            String receiveCurrency,
            BigDecimal receiveAmount,
            BigDecimal appliedRate,
            BigDecimal feeAmount,
            BigDecimal amountKrw,
            BigDecimal amountUsd,
            String reason,
            String reasonDetail,
            String idempotencyKey,
            String journalId
    ) {
        this.userId = userId;
        this.journalId = journalId;
        this.recipientId = recipientId;
        this.recipientName = recipientName;
        this.recipientCountryCode = recipientCountryCode;
        this.recipientCurrencyCode = recipientCurrencyCode;
        this.recipientBankName = recipientBankName;
        this.recipientAccountNumber = recipientAccountNumber;
        this.targetUserId = targetUserId;
        this.method = method;
        this.sourceMockAccountId = sourceMockAccountId;
        this.targetMockAccountId = targetMockAccountId;
        this.sendCurrency = sendCurrency;
        this.sendAmount = sendAmount;
        this.receiveCurrency = receiveCurrency;
        this.receiveAmount = receiveAmount;
        this.appliedRate = appliedRate;
        this.feeAmount = feeAmount;
        this.amountKrw = amountKrw;
        this.amountUsd = amountUsd;
        this.reason = reason;
        this.reasonDetail = reasonDetail;
        this.status = TransferStatus.PENDING;
        this.idempotencyKey = idempotencyKey;
    }

    public static RemittanceTransaction create(
            Long userId,
            Long recipientId,
            String recipientName,
            String recipientCountryCode,
            String recipientCurrencyCode,
            String recipientBankName,
            String recipientAccountNumber,
            Long targetUserId,
            String method,
            Long sourceMockAccountId,
            Long targetMockAccountId,
            String sendCurrency,
            BigDecimal sendAmount,
            String receiveCurrency,
            BigDecimal receiveAmount,
            BigDecimal appliedRate,
            BigDecimal feeAmount,
            BigDecimal amountKrw,
            BigDecimal amountUsd,
            String reason,
            String reasonDetail,
            String idempotencyKey,
            String journalId
    ) {
        return new RemittanceTransaction(
                userId,
                recipientId,
                recipientName,
                recipientCountryCode,
                recipientCurrencyCode,
                recipientBankName,
                recipientAccountNumber,
                targetUserId,
                method,
                sourceMockAccountId,
                targetMockAccountId,
                sendCurrency,
                sendAmount,
                receiveCurrency,
                receiveAmount,
                appliedRate,
                feeAmount,
                amountKrw,
                amountUsd,
                reason,
                reasonDetail,
                idempotencyKey,
                journalId
        );
    }

    public static RemittanceTransaction create(
            Long userId,
            Long recipientId,
            Long targetUserId,
            String method,
            Long sourceMockAccountId,
            Long targetMockAccountId,
            String sendCurrency,
            BigDecimal sendAmount,
            String receiveCurrency,
            BigDecimal receiveAmount,
            BigDecimal appliedRate,
            BigDecimal feeAmount,
            BigDecimal amountKrw,
            BigDecimal amountUsd,
            String reason,
            String reasonDetail,
            String idempotencyKey,
            String journalId
    ) {
        return new RemittanceTransaction(
                userId,
                recipientId,
                "",
                "",
                "",
                "",
                "",
                targetUserId,
                method,
                sourceMockAccountId,
                targetMockAccountId,
                sendCurrency,
                sendAmount,
                receiveCurrency,
                receiveAmount,
                appliedRate,
                feeAmount,
                amountKrw,
                amountUsd,
                reason,
                reasonDetail,
                idempotencyKey,
                journalId
        );
    }

    /**
     * 주문 생성에 사용한 견적을 기록한다.
     */
    public void assignQuote(String quoteId) {
        this.quoteId = quoteId;
    }

    public void fund(Long sourceMockAccountId) {
        this.sourceMockAccountId = sourceMockAccountId;
        this.status = TransferStatus.FUNDED;
        this.fundedAt = KstClock.now();
    }

    public void startProcessing() {
        this.status = TransferStatus.PROCESSING;
    }

    public void complete(Long targetMockAccountId) {
        this.targetMockAccountId = targetMockAccountId;
        this.status = TransferStatus.COMPLETED;
    }

    public void cancel() {
        this.status = TransferStatus.CANCELED;
    }

    public void fail(String failureReason) {
        this.status = TransferStatus.FAILED;
        this.failureReason = failureReason;
    }

    public void refundFailed(String failureReason) {
        this.status = TransferStatus.REFUND_FAILED;
        this.failureReason = failureReason;
    }
}
