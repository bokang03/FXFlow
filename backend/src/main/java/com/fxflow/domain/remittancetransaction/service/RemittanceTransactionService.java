package com.fxflow.domain.remittancetransaction.service;

import com.fxflow.domain.companypool.service.CompanyPoolService;
import com.fxflow.global.util.KstClock;
import com.fxflow.domain.ledger.entity.LedgerEntry;
import com.fxflow.domain.ledger.enums.LedgerRefType;
import com.fxflow.domain.ledger.repository.LedgerEntryRepository;
import com.fxflow.domain.mockbankaccount.service.MockBankAccountService;
import com.fxflow.domain.remittancetransaction.dto.cache.RemittanceQuoteCache;
import com.fxflow.domain.remittancetransaction.dto.request.RemittanceTransactionCreateRequest;
import com.fxflow.domain.remittancetransaction.dto.request.RemittanceTransactionQuoteRequest;
import com.fxflow.domain.remittancetransaction.dto.response.*;
import com.fxflow.domain.remittancetransaction.entity.Recipient;
import com.fxflow.domain.remittancetransaction.entity.RemittanceTransaction;
import com.fxflow.domain.remittancetransaction.entity.VirtualAccount;
import com.fxflow.domain.remittancetransaction.enums.RemittanceMethod;
import com.fxflow.domain.remittancetransaction.enums.TransferStatus;
import com.fxflow.domain.remittancetransaction.enums.VirtualAccountStatus;
import com.fxflow.domain.remittancetransaction.errorcode.RecipientErrorCode;
import com.fxflow.domain.remittancetransaction.errorcode.RemittanceTransactionErrorCode;
import com.fxflow.domain.remittancetransaction.repository.RecipientRepository;
import com.fxflow.domain.remittancetransaction.repository.RemittanceTransactionRepository;
import com.fxflow.domain.remittancetransaction.repository.VirtualAccountRepository;
import com.fxflow.domain.remittancetransaction.validator.RemittanceValidator;
import com.fxflow.domain.transactionlimit.entity.TransactionLimit;
import com.fxflow.domain.transactionlimit.enums.LimitTier;
import com.fxflow.domain.transactionlimit.enums.LimitType;
import com.fxflow.domain.transactionlimit.errorcode.TransactionLimitErrorCode;
import com.fxflow.domain.transactionlimit.repository.TransactionLimitRepository;
import com.fxflow.domain.user.repository.UserRepository;
import com.fxflow.domain.userlimitusage.entity.UserAnnualUsage;
import com.fxflow.domain.userlimitusage.repository.UserAnnualUsageRepository;
import com.fxflow.global.exception.BusinessException;
import com.fxflow.global.fx.ExchangeRateProvider;
import com.fxflow.global.fx.FxRateSnapshot;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class RemittanceTransactionService {

    private static final String KRW = "KRW";
    private static final String USD = "USD";
    private static final LimitTier STANDARD_TIER = LimitTier.STANDARD;
    private static final String DEFAULT_VIRTUAL_ACCOUNT_BANK_NAME = "최강은행";
    private static final String REMITTANCE_REF_TYPE = "REMITTANCE";

    private final UserAnnualUsageRepository userAnnualUsageRepository;
    private final TransactionLimitRepository transactionLimitRepository;
    private final UserRepository userRepository;
    private final RecipientRepository recipientRepository;
    private final RemittanceTransactionRepository remittanceTransactionRepository;
    private final VirtualAccountRepository virtualAccountRepository;
    private final LedgerEntryRepository ledgerEntryRepository;
    private final RemittanceQuoteProvider remittanceQuoteProvider;
    private final RemittanceValidator remittanceValidator;
    private final MockBankAccountService mockBankAccountService;
    private final CompanyPoolService companyPoolService;
    private final RecipientPayoutAccountService recipientPayoutAccountService;
    private final RemittancePayoutService remittancePayoutService;

    private static final BigDecimal FIXED_FEE_KRW = new BigDecimal("5000.00000000");
    private static final BigDecimal PERCENT_FEE_RATE = new BigDecimal("0.005");
    private static final BigDecimal REMITTANCE_EXCHANGE_SPREAD_RATE = new BigDecimal("0.000");
    private static final BigDecimal MIN_SEND_AMOUNT_KRW = new BigDecimal("10000.00000000");
    private static final long QUOTE_EXPIRATION_MINUTES = 5L;
    private static final long VIRTUAL_ACCOUNT_EXPIRATION_MINUTES = 10L;
    private static final String REMITTANCE_QUOTE_KEY_PREFIX = "remittance:quote:";
    private static final long VIRTUAL_ACCOUNT_NUMBER_UNIT = 1_000_000L;

    private final ExchangeRateProvider exchangeRateProvider;
    private final RedisTemplate<String, Object> redisTemplate;

    /**
     * 유저의 해외송금 잔여 한도를 조회한다.
     */
    public RemittanceLimitResponse getRemittanceLimit(Long userId) {
        int currentYear = LocalDate.now(ZoneId.of("Asia/Seoul")).getYear();

        BigDecimal currentYearTotalUsd = userAnnualUsageRepository
                .findByUserIdAndYear(userId, currentYear)
                .map(UserAnnualUsage::getAnnualUsedUsd)
                .orElse(BigDecimal.ZERO);

        BigDecimal maxPerTransactionUsd = getLimitAmount(LimitType.PER_REMITTANCE);
        BigDecimal maxPerYearUsd = getLimitAmount(LimitType.ANNUAL_REMITTANCE);

        return RemittanceLimitResponse.of(
                maxPerTransactionUsd,
                maxPerYearUsd,
                currentYearTotalUsd
        );
    }

    /**
     * 로그인한 사용자의 해외송금 내역 목록을 최신순으로 조회한다.
     */
    public RemittanceTransactionPageResponse getTransfers(
            Long userId,
            List<TransferStatus> statuses,
            LocalDate from,
            LocalDate to,
            int page,
            int size
    ) {
        PageRequest pageRequest = PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "createdAt", "id"));
        Page<RemittanceTransaction> remittanceTransactions = remittanceTransactionRepository.findHistory(
                userId,
                statuses == null || statuses.isEmpty() ? EnumSet.allOf(TransferStatus.class) : statuses,
                from != null ? from.atStartOfDay() : null,
                to != null ? to.plusDays(1).atStartOfDay() : null,
                pageRequest
        );

        Map<Long, Recipient> recipients = getRecipientsForHistory(remittanceTransactions.getContent());
        List<RemittanceTransactionSummaryResponse> data = remittanceTransactions
                .map(remittanceTransaction -> RemittanceTransactionSummaryResponse.from(
                        remittanceTransaction,
                        recipients.get(remittanceTransaction.getRecipientId())
                ))
                .toList();

        return RemittanceTransactionPageResponse.from(remittanceTransactions, data);
    }

    /**
     * 로그인한 사용자의 특정 해외송금 내역을 상세 조회한다.
     */
    public RemittanceTransactionDetailResponse getTransfer(Long userId, Long transferId) {
        RemittanceTransaction remittanceTransaction = remittanceTransactionRepository.findByIdAndUserId(
                        transferId,
                        userId
                )
                .orElseThrow(() -> new BusinessException(
                        RemittanceTransactionErrorCode.REMITTANCE_TRANSACTION_NOT_FOUND
                ));

        Recipient recipient = getRecipientForHistory(remittanceTransaction.getRecipientId());
        VirtualAccount virtualAccount = virtualAccountRepository
                .findByRemittanceTransactionId(remittanceTransaction.getId())
                .orElse(null);

        return RemittanceTransactionDetailResponse.from(remittanceTransaction, recipient, virtualAccount);
    }

    /**
     * 특정 해외송금에 연결된 LedgerEntry 목록을 조회한다.
     * 송금 주문은 RemittanceTransaction이 원본이고, 실제 계좌/풀 이동 기록은 journalId로 묶인 LedgerEntry를 참조한다.
     */
    public RemittanceLedgerEntryListResponse getTransferLedgerEntries(Long userId, Long transferId) {
        RemittanceTransaction remittanceTransaction = remittanceTransactionRepository.findByIdAndUserId(
                        transferId,
                        userId
                )
                .orElseThrow(() -> new BusinessException(
                        RemittanceTransactionErrorCode.REMITTANCE_TRANSACTION_NOT_FOUND
                ));

        List<LedgerEntry> entries = ledgerEntryRepository.findRemittanceEntriesByJournalId(
                LedgerRefType.REMITTANCE,
                remittanceTransaction.getJournalId()
        );

        return RemittanceLedgerEntryListResponse.from(entries);
    }

    /**
     * 송금 사유를 검증하고 송금 주문 생성 후 입금용 가상계좌를 발급한다.
     */
    @Transactional
    public RemittanceTransactionCreateResponse createTransfer(
            Long userId,
            RemittanceTransactionCreateRequest request,
            String idempotencyKey
    ) {
        validateIdempotencyKey(idempotencyKey);

        RemittanceTransaction existingTransaction = remittanceTransactionRepository
                .findByIdempotencyKey(idempotencyKey)
                .orElse(null);
        if (existingTransaction != null) {
            if (!existingTransaction.getUserId().equals(userId)) {
                throw new BusinessException(RemittanceTransactionErrorCode.IDEMPOTENCY_KEY_CONFLICT);
            }
            RemittanceQuoteSnapshot quote = remittanceQuoteProvider.getQuote(request.quoteId());
            validateSameIdempotencyRequest(existingTransaction, quote);

            VirtualAccount existingVirtualAccount = getVirtualAccount(existingTransaction.getId());
            return RemittanceTransactionCreateResponse.of(existingTransaction, existingVirtualAccount);
        }

        RemittanceQuoteSnapshot quote = remittanceQuoteProvider.getQuote(request.quoteId());
        Recipient recipient = getRecipient(userId, quote.recipientId());
        recipientPayoutAccountService.ensurePayoutAccount(recipient);

        // 연간 한도는 주문 생성 시점의 원자적 선점으로 최종 검증하므로, 여기서는 건당 한도만 검증한다.
        remittanceValidator.validatePerRemittanceLimit(userId, quote.amountUsd());

        // 송금 주문 생성(PENDING) 시점에 연간 한도를 선점한다.
        // TRF-09는 조회만 담당하고, 실제 한도 정합성은 주문 생성 트랜잭션에서 보장한다.
        reserveAnnualRemittanceLimit(userId, quote.amountUsd());

        RemittanceTransaction remittanceTransaction = RemittanceTransaction.create(
                userId,
                quote.recipientId(),
                recipient.getName(),
                recipient.getCountryCode(),
                recipient.getCurrencyCode(),
                recipient.getBankName(),
                recipient.getAccountNumber(),
                null,
                RemittanceMethod.BANK_TRANSFER.name(),
                null,
                null,
                quote.sendCurrency(),
                quote.sendAmount(),
                quote.receiveCurrency(),
                quote.receiveAmount(),
                quote.appliedRate(),
                quote.feeAmount(),
                quote.amountKrw(),
                quote.amountUsd(),
                request.reason().name(),
                request.reasonDetail(),
                idempotencyKey,
                LedgerEntry.generateJournalId()
        );

        RemittanceTransaction savedTransaction = remittanceTransactionRepository.save(remittanceTransaction);

        VirtualAccount virtualAccount = createVirtualAccount(userId, savedTransaction, quote.totalPaymentAmount());
        VirtualAccount savedVirtualAccount = virtualAccountRepository.save(virtualAccount);

        return RemittanceTransactionCreateResponse.of(savedTransaction, savedVirtualAccount);
    }

    /**
     * 같은 Idempotency-Key로 다른 수취인/금액의 송금 요청이 재사용되는 것을 방지한다.
     */
    private void validateSameIdempotencyRequest(
            RemittanceTransaction existingTransaction,
            RemittanceQuoteSnapshot quote
    ) {
        boolean sameRequest = existingTransaction.getRecipientId().equals(quote.recipientId())
                && hasSameAmount(existingTransaction.getSendAmount(), quote.sendAmount())
                && hasSameAmount(existingTransaction.getReceiveAmount(), quote.receiveAmount())
                && hasSameAmount(existingTransaction.getAmountUsd(), quote.amountUsd());

        if (!sameRequest) {
            throw new BusinessException(RemittanceTransactionErrorCode.INVALID_IDEMPOTENCY_REQUEST);
        }
    }

    private boolean hasSameAmount(BigDecimal first, BigDecimal second) {
        return first.compareTo(second) == 0;
    }

    /**
     * Mock 입금 확인을 처리하고 송금 주문을 입금 완료 상태로 변경한다.
     */
    @Transactional
    public RemittanceMockFundedResponse mockFundTransfer(Long userId, Long transferId) {
        RemittanceTransaction remittanceTransaction = remittanceTransactionRepository.findByIdForUpdate(transferId)
                .orElseThrow(() -> new BusinessException(
                        RemittanceTransactionErrorCode.REMITTANCE_TRANSACTION_NOT_FOUND
                ));

        validateTransferOwner(userId, remittanceTransaction);
        validatePendingTransfer(remittanceTransaction);

        VirtualAccount virtualAccount = virtualAccountRepository
                .findByRemittanceTransactionId(remittanceTransaction.getId())
                .orElseThrow(() -> new BusinessException(
                        RemittanceTransactionErrorCode.VIRTUAL_ACCOUNT_NOT_FOUND
                ));

        validateIssuedVirtualAccount(virtualAccount);

        LocalDateTime paidAt = KstClock.now();
        validateVirtualAccountNotExpired(virtualAccount, paidAt);

        String journalId = remittanceTransaction.getJournalId();
        String refId = remittanceTransaction.getJournalId();
        BigDecimal krwAmount = virtualAccount.getExpectedAmount();

        Long sourceMockAccountId = mockBankAccountService.withdrawForRemittance(
                userId,
                journalId,
                krwAmount,
                KRW,
                refId
        );

        companyPoolService.depositForRemittance(journalId, KRW, krwAmount, refId);

        remittanceTransaction.fund(sourceMockAccountId);
        virtualAccount.pay(paidAt);

        runPayoutAfterCommit(remittanceTransaction.getId());

        return RemittanceMockFundedResponse.of(remittanceTransaction, virtualAccount);
    }

    private void runPayoutAfterCommit(Long transferId) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            remittancePayoutService.processPayout(transferId);
            return;
        }

        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                remittancePayoutService.processPayout(transferId);
            }
        });
    }

    /**
     * 사용자가 입금 대기 중인 송금 주문을 취소한다.
     */
    @Transactional
    public RemittanceCancelResponse cancelTransfer(Long userId, Long transferId) {
        RemittanceTransaction remittanceTransaction = remittanceTransactionRepository.findByIdForUpdate(transferId)
                .orElseThrow(() -> new BusinessException(
                        RemittanceTransactionErrorCode.REMITTANCE_TRANSACTION_NOT_FOUND
                ));

        validateTransferOwner(userId, remittanceTransaction);
        validateCancelableTransfer(remittanceTransaction);

        VirtualAccount virtualAccount = getVirtualAccount(remittanceTransaction.getId());
        validateIssuedVirtualAccount(virtualAccount);

        int reservedYear = getReservedAnnualLimitYear(remittanceTransaction);
        releaseReservedAnnualLimit(userId, remittanceTransaction.getAmountUsd(), reservedYear);
        remittanceTransaction.cancel();
        virtualAccount.cancel();

        return RemittanceCancelResponse.of(remittanceTransaction, virtualAccount);
    }

    /**
     * 입금 기한이 지난 가상계좌를 만료시키고 연결된 송금 주문을 취소 처리한다.
     * 사용자가 돈을 입금하지 않은 주문이므로 환불은 발생하지 않고, 선점한 연간 한도만 복구한다.
     */
    @Transactional
    public int expirePendingTransfers(LocalDateTime now) {
        List<VirtualAccount> expiredVirtualAccounts = virtualAccountRepository
                .findByStatusAndExpiredAtLessThanEqual(VirtualAccountStatus.ISSUED, now);

        int expiredCount = 0;
        for (VirtualAccount virtualAccount : expiredVirtualAccounts) {
            boolean expired = expirePendingTransfer(virtualAccount);
            if (expired) {
                expiredCount++;
            }
        }

        return expiredCount;
    }

    private boolean expirePendingTransfer(VirtualAccount virtualAccount) {
        return remittanceTransactionRepository
                .findByIdForUpdate(virtualAccount.getRemittanceTransactionId())
                .filter(remittanceTransaction -> remittanceTransaction.getStatus() == TransferStatus.PENDING)
                .map(remittanceTransaction -> {
                    int reservedYear = getReservedAnnualLimitYear(remittanceTransaction);
                    releaseReservedAnnualLimit(
                            remittanceTransaction.getUserId(),
                            remittanceTransaction.getAmountUsd(),
                            reservedYear
                    );
                    remittanceTransaction.cancel();
                    virtualAccount.expire();
                    return true;
                })
                .orElse(false);
    }

    private void validateIdempotencyKey(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new BusinessException(RemittanceTransactionErrorCode.IDEMPOTENCY_KEY_REQUIRED);
        }
    }

    /**
     * 한도 정책에서 특정 한도 타입의 기준 금액을 조회한다.
     */
    private BigDecimal getLimitAmount(LimitType limitType) {
        return transactionLimitRepository
                .findByLimitTypeAndTierAndCurrencyCodeAndIsActiveTrue(
                        limitType,
                        STANDARD_TIER,
                        USD
                )
                .map(TransactionLimit::getLimitAmount)
                .orElseThrow(() -> new BusinessException(TransactionLimitErrorCode.LIMIT_POLICY_NOT_FOUND));
    }

    /**
     * 송금 주문 생성 시점에 연간 송금 한도를 선점한다.
     *
     * 정책:
     * - PENDING 주문 생성 시 annual_used_usd에 송금 USD 금액을 반영한다.
     * - 같은 유저/연도 사용량 row를 조건부 UPDATE로 갱신해 동시 주문의 한도 초과를 막는다.
     * - 이후 CANCELED / FAILED / EXPIRED 상태가 구현되면 선점한 한도를 복구해야 한다.
     */
    private void reserveAnnualRemittanceLimit(Long userId, BigDecimal amountUsd) {
        int currentYear = LocalDate.now(ZoneId.of("Asia/Seoul")).getYear();
        BigDecimal annualLimitUsd = getLimitAmount(LimitType.ANNUAL_REMITTANCE);

        ensureAnnualUsageExists(userId, currentYear);

        int updatedCount = userAnnualUsageRepository.reserveAnnualLimit(
                userId,
                currentYear,
                amountUsd,
                annualLimitUsd
        );

        if (updatedCount == 0) {
            throw new BusinessException(TransactionLimitErrorCode.ANNUAL_REMITTANCE_LIMIT_EXCEEDED);
        }
    }

    /**
     * 송금 취소 시 주문 생성 단계에서 선점했던 연간 송금 한도를 복구한다.
     */
    private void releaseReservedAnnualLimit(Long userId, BigDecimal amountUsd, int year) {
        userAnnualUsageRepository
                .findByUserIdAndYearForUpdate(userId, year)
                .ifPresent(usage -> usage.subtractUsage(amountUsd));
    }

    /**
     * 한도 선점은 송금 주문 생성 연도 기준이므로 취소 시에도 같은 연도 사용량을 복구한다.
     */
    private int getReservedAnnualLimitYear(RemittanceTransaction remittanceTransaction) {
        if (remittanceTransaction.getCreatedAt() == null) {
            return LocalDate.now(ZoneId.of("Asia/Seoul")).getYear();
        }

        return remittanceTransaction.getCreatedAt().getYear();
    }

    /**
     * 해당 연도의 송금 한도 사용량 데이터가 없으면 새로 생성한다.
     * 최초 송금 주문 생성 시점에 만들어지며, 동시 생성 요청은 DB unique 제약으로 무시한다.
     */
    private void ensureAnnualUsageExists(Long userId, int year) {
        userAnnualUsageRepository.insertIfAbsent(userId, year);
    }

    /**
     * 송금 주문 생성 시 사용할 수취인을 조회한다.
     * 조회한 수취인 정보는 송금 당시 정보 보존을 위해 거래 스냅샷으로 저장한다.
     */
    private Recipient getRecipient(Long userId, Long recipientId) {
        return recipientRepository.findByIdAndUserIdAndDeletedAtIsNull(recipientId, userId)
                .orElseThrow(() -> new BusinessException(RecipientErrorCode.RECIPIENT_NOT_FOUND));
    }

    /**
     * 송금 내역 조회에 사용할 수취인을 조회한다.
     * Soft Delete 된 수취인도 과거 송금 내역에서는 보여야 하므로 deletedAt 조건을 걸지 않는다.
     */
    private Recipient getRecipientForHistory(Long recipientId) {
        return recipientRepository.findById(recipientId)
                .orElseThrow(() -> new BusinessException(RecipientErrorCode.RECIPIENT_NOT_FOUND));
    }

    /**
     * 목록에 필요한 수취인을 한 번의 쿼리로 조회한다.
     */
    private Map<Long, Recipient> getRecipientsForHistory(List<RemittanceTransaction> remittanceTransactions) {
        Set<Long> recipientIds = remittanceTransactions.stream()
                .map(RemittanceTransaction::getRecipientId)
                .collect(Collectors.toSet());
        Map<Long, Recipient> recipients = recipientRepository.findAllById(recipientIds).stream()
                .collect(Collectors.toMap(Recipient::getId, Function.identity()));

        if (!recipients.keySet().containsAll(recipientIds)) {
            throw new BusinessException(RecipientErrorCode.RECIPIENT_NOT_FOUND);
        }
        return recipients;
    }

    /**
     * 송금 주문에 발급된 가상계좌를 조회한다.
     */
    private VirtualAccount getVirtualAccount(Long remittanceTransactionId) {
        return virtualAccountRepository
                .findByRemittanceTransactionId(remittanceTransactionId)
                .orElseThrow(() -> new BusinessException(
                        RemittanceTransactionErrorCode.VIRTUAL_ACCOUNT_NOT_FOUND
                ));
    }

    /**
     * 로그인한 사용자의 송금 거래인지 확인한다.
     */
    private void validateTransferOwner(Long userId, RemittanceTransaction remittanceTransaction) {
        if (!remittanceTransaction.getUserId().equals(userId)) {
            throw new BusinessException(RemittanceTransactionErrorCode.REMITTANCE_TRANSACTION_NOT_FOUND);
        }
    }

    /**
     * 입금 대기 상태의 송금 주문만 Mock 입금 확인을 허용한다.
     */
    private void validatePendingTransfer(RemittanceTransaction remittanceTransaction) {
        if (remittanceTransaction.getStatus() != TransferStatus.PENDING) {
            throw new BusinessException(RemittanceTransactionErrorCode.INVALID_REMITTANCE_TRANSACTION_STATUS);
        }
    }

    /**
     * 가상계좌 입금 전 상태의 송금만 사용자가 취소할 수 있다.
     */
    private void validateCancelableTransfer(RemittanceTransaction remittanceTransaction) {
        if (remittanceTransaction.getStatus() != TransferStatus.PENDING) {
            throw new BusinessException(RemittanceTransactionErrorCode.REMITTANCE_CANCEL_NOT_ALLOWED);
        }
    }

    /**
     * 발급 완료 상태의 가상계좌만 입금 확인을 허용한다.
     */
    private void validateIssuedVirtualAccount(VirtualAccount virtualAccount) {
        if (virtualAccount.getStatus() != VirtualAccountStatus.ISSUED) {
            throw new BusinessException(RemittanceTransactionErrorCode.INVALID_VIRTUAL_ACCOUNT_STATUS);
        }
    }

    /**
     * 가상계좌 입금 기한이 지나지 않았는지 확인한다.
     */
    private void validateVirtualAccountNotExpired(VirtualAccount virtualAccount, LocalDateTime now) {
        if (!virtualAccount.getExpiredAt().isAfter(now)) {
            throw new BusinessException(RemittanceTransactionErrorCode.VIRTUAL_ACCOUNT_EXPIRED);
        }
    }

    /**
     * 송금 주문 입금을 위한 가상계좌 엔티티를 생성한다.
     */
    private VirtualAccount createVirtualAccount(
            Long userId,
            RemittanceTransaction remittanceTransaction,
            BigDecimal expectedAmount
    ) {
        LocalDateTime issuedAt = KstClock.now();
        LocalDateTime expiredAt = issuedAt.plusMinutes(VIRTUAL_ACCOUNT_EXPIRATION_MINUTES);

        return VirtualAccount.create(
                userId,
                remittanceTransaction.getId(),
                DEFAULT_VIRTUAL_ACCOUNT_BANK_NAME,
                generateVirtualAccountNumber(remittanceTransaction.getId()),
                expectedAmount,
                REMITTANCE_REF_TYPE,
                String.valueOf(remittanceTransaction.getId()),
                issuedAt,
                expiredAt
        );
    }

    /**
     * 송금 주문 ID를 기반으로 충돌 없는 테스트용 가상계좌 번호를 생성한다.
     */
    private String generateVirtualAccountNumber(Long remittanceTransactionId) {
        long upper = remittanceTransactionId / VIRTUAL_ACCOUNT_NUMBER_UNIT;
        long lower = remittanceTransactionId % VIRTUAL_ACCOUNT_NUMBER_UNIT;

        return "777-%06d-%06d".formatted(upper, lower);
    }

    /**
     * 수취인, 송금 금액, 송금 사유를 기준으로 해외송금 견적을 산출하고 Redis에 저장한다.
     */
    public RemittanceTransactionQuoteResponse createQuote(
            Long userId,
            RemittanceTransactionQuoteRequest request
    ) {
        Recipient recipient = getRecipient(userId, request.recipientId());

        FxRateSnapshot fxRateSnapshot = exchangeRateProvider.getLatestRateOrThrowIfStale(USD, KRW)
                .orElseThrow(() -> new BusinessException(
                        RemittanceTransactionErrorCode.REMITTANCE_EXCHANGE_RATE_NOT_FOUND
                ));

        BigDecimal exchangeRate = applyRemittanceExchangeSpread(fxRateSnapshot.midRate());
        validateQuoteAmountRequest(request);
        BigDecimal receiveAmountUsd = resolveReceiveAmountUsd(request, exchangeRate);
        BigDecimal sendAmountKrw = resolveSendAmountKrw(request, exchangeRate, receiveAmountUsd);
        validateMinimumSendAmount(sendAmountKrw);
        BigDecimal percentFee = sendAmountKrw.multiply(PERCENT_FEE_RATE).setScale(8, RoundingMode.DOWN);
        BigDecimal totalFee = FIXED_FEE_KRW.add(percentFee).setScale(8, RoundingMode.DOWN);

        // 견적의 USD 환산 금액으로 건당/연간 해외송금 한도를 검증한다.
        remittanceValidator.validateLimits(userId, receiveAmountUsd);

        String quoteId = UUID.randomUUID().toString();
        LocalDateTime expiredAt = KstClock.now().plusMinutes(QUOTE_EXPIRATION_MINUTES);

        RemittanceQuoteCache cache = new RemittanceQuoteCache(
                userId,
                recipient.getId(),
                KRW,
                sendAmountKrw,
                USD,
                receiveAmountUsd,
                exchangeRate,
                totalFee,
                sendAmountKrw,
                receiveAmountUsd
        );

        redisTemplate.opsForValue().set(
                createQuoteKey(quoteId),
                cache,
                Duration.ofMinutes(QUOTE_EXPIRATION_MINUTES)
        );

        return RemittanceTransactionQuoteResponse.of(
                sendAmountKrw,
                receiveAmountUsd,
                exchangeRate,
                FIXED_FEE_KRW,
                percentFee,
                totalFee,
                quoteId,
                expiredAt
        );
    }

    private void validateQuoteAmountRequest(RemittanceTransactionQuoteRequest request) {
        boolean hasSendAmount = request.sendAmountKrw() != null;
        boolean hasReceiveAmount = request.receiveAmountUsd() != null;

        if (hasSendAmount == hasReceiveAmount) {
            throw new BusinessException(RemittanceTransactionErrorCode.INVALID_REMITTANCE_AMOUNT);
        }
    }

    private BigDecimal resolveReceiveAmountUsd(
            RemittanceTransactionQuoteRequest request,
            BigDecimal exchangeRate
    ) {
        if (request.receiveAmountUsd() != null) {
            return request.receiveAmountUsd().setScale(8, RoundingMode.DOWN);
        }

        return request.sendAmountKrw()
                .setScale(8, RoundingMode.DOWN)
                .divide(exchangeRate, 8, RoundingMode.DOWN);
    }

    private BigDecimal resolveSendAmountKrw(
            RemittanceTransactionQuoteRequest request,
            BigDecimal exchangeRate,
            BigDecimal receiveAmountUsd
    ) {
        if (request.sendAmountKrw() != null) {
            return request.sendAmountKrw().setScale(8, RoundingMode.DOWN);
        }

        return receiveAmountUsd
                .multiply(exchangeRate)
                .setScale(8, RoundingMode.DOWN);
    }

    private void validateMinimumSendAmount(BigDecimal sendAmountKrw) {
        if (sendAmountKrw.compareTo(MIN_SEND_AMOUNT_KRW) < 0) {
            throw new BusinessException(RemittanceTransactionErrorCode.INVALID_REMITTANCE_AMOUNT);
        }
    }

    private BigDecimal applyRemittanceExchangeSpread(BigDecimal midRate) {
        return midRate.multiply(BigDecimal.ONE.add(REMITTANCE_EXCHANGE_SPREAD_RATE));
    }

    /**
     * 해외송금 견적 Redis key를 생성한다.
     */
    private String createQuoteKey(String quoteId) {
        return REMITTANCE_QUOTE_KEY_PREFIX + quoteId;
    }
}
