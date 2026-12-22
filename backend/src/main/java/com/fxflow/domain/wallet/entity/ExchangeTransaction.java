package com.fxflow.domain.wallet.entity;

import com.fxflow.domain.user.entity.User;
import com.fxflow.global.entity.BaseEntity;
import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.util.UUID;

@Entity
@Table(name = "exchange_transactions")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class ExchangeTransaction extends BaseEntity {

    @Column(unique = true, nullable = false)
    private String transactionId;

    @ManyToOne
    @JoinColumn(name = "user_id")
    private User user;

    @ManyToOne
    @JoinColumn(name = "from_wallet_id")
    private Wallet fromWallet;

    @ManyToOne
    @JoinColumn(name = "to_wallet_id")
    private Wallet toWallet;

    @Column(name = "from_currency_code", length = 3, nullable = false)
    private String fromCurrencyCode;

    @Column(name = "to_currency_code", length = 3, nullable = false)
    private String toCurrencyCode;

    @Column(name = "from_amount", precision = 18, scale = 8, nullable = false)
    private BigDecimal fromAmount;

    @Column(name = "to_amount", precision = 18, scale = 8, nullable = false)
    private BigDecimal toAmount;

    @Column(name = "base_rate", precision = 18, scale = 8, nullable = false)
    private BigDecimal baseRate;

    @Column(name = "spread_rate", precision = 18, scale = 8, nullable = false)
    private BigDecimal spreadRate;

    @Column(name = "final_rate", precision = 18, scale = 8, nullable = false)
    private BigDecimal finalRate;

    @Column(length = 100, nullable = false, unique = true)
    private String idempotencyKey;

    // 체결에 사용한 견적. 같은 견적의 이중 체결을 DB 에서도 막는다. (컬럼 추가 이전 거래는 null)
    @Column(name = "quote_id", length = 36, unique = true)
    private String quoteId;

    @Column(name = "fee_amount", precision = 18, scale = 8, nullable = false)
    private BigDecimal feeAmount;


    private ExchangeTransaction(String transferId, User user, Wallet fromWallet, Wallet toWallet, String fromCurrencyCode, String toCurrencyCode, BigDecimal fromAmount, BigDecimal toAmount, BigDecimal baseRate, BigDecimal spreadRate, BigDecimal finalRate, String idempotencyKey, String quoteId, BigDecimal feeAmount) {
        this.transactionId = transferId;
        this.user = user;
        this.fromWallet = fromWallet;
        this.toWallet = toWallet;
        this.fromCurrencyCode = fromCurrencyCode;
        this.toCurrencyCode = toCurrencyCode;
        this.fromAmount = fromAmount;
        this.toAmount = toAmount;
        this.baseRate = baseRate;
        this.spreadRate = spreadRate;
        this.finalRate = finalRate;
        this.idempotencyKey = idempotencyKey;
        this.quoteId = quoteId;
        this.feeAmount = feeAmount;
    }

    public static ExchangeTransaction create(String transferId, User user, Wallet fromWallet, Wallet toWallet, String fromCurrencyCode, String toCurrencyCode, BigDecimal fromAmount, BigDecimal toAmount, BigDecimal baseRate, BigDecimal spreadRate, BigDecimal finalRate, String idempotencyKey, String quoteId, BigDecimal feeAmount) {
        return new ExchangeTransaction(transferId, user, fromWallet, toWallet, fromCurrencyCode, toCurrencyCode, fromAmount, toAmount, baseRate, spreadRate, finalRate, idempotencyKey, quoteId, feeAmount);
    }

    public static String generateTransferId() {
        return "EX-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase();
    }
}