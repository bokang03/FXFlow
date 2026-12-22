package com.fxflow.domain.wallet.service;

import com.fxflow.domain.companypool.service.CompanyPoolService;
import com.fxflow.domain.ledger.entity.LedgerEntry;
import com.fxflow.domain.ledger.enums.LedgerDirection;
import com.fxflow.domain.ledger.enums.LedgerEntryType;
import com.fxflow.domain.ledger.enums.LedgerRefType;
import com.fxflow.domain.ledger.repository.LedgerEntryRepository;
import com.fxflow.domain.transactionlimit.validator.TransactionLimitValidator;
import com.fxflow.domain.user.entity.User;
import com.fxflow.domain.user.service.UserService;
import com.fxflow.domain.userlimitusage.service.UserExchangeUsageService;
import com.fxflow.domain.wallet.config.ExchangeFeeProperties;
import com.fxflow.domain.wallet.config.ExchangeProperties;
import com.fxflow.domain.wallet.dto.cache.ExchangeQuoteCache;
import com.fxflow.domain.wallet.dto.request.ExchangeQuoteRequest;
import com.fxflow.domain.wallet.dto.request.ExchangeRequest;
import com.fxflow.domain.wallet.dto.response.ExchangeQuoteResponse;
import com.fxflow.domain.wallet.dto.response.ExchangeResponse;
import com.fxflow.domain.wallet.entity.ExchangeTransaction;
import com.fxflow.domain.wallet.entity.Wallet;
import com.fxflow.domain.wallet.errorcode.ExchangeErrorCode;
import com.fxflow.domain.wallet.errorcode.WalletErrorCode;
import com.fxflow.domain.wallet.repository.ExchangeTransactionRepository;
import com.fxflow.domain.wallet.repository.WalletRepository;
import com.fxflow.global.exception.BusinessException;
import com.fxflow.global.exchange.ExchangeExecutionCommand;
import com.fxflow.global.fx.ExchangeRateProvider;
import com.fxflow.global.fx.FxRateSnapshot;
import com.fxflow.global.util.KstClock;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class ExchangeService {

    private static final BigDecimal MIN_KRW_AMOUNT = new BigDecimal("1000"); // 1,000원
    private static final BigDecimal MIN_USD_AMOUNT = new BigDecimal("1");
    private static final int MAX_IDEMPOTENCY_KEY_LENGTH = 100;

    private final ExchangeRateProvider exchangeRateProvider;
    private final ExchangeFeeProperties exchangeFeeProperties;
    private final ExchangeProperties exchangeProperties;
    private final RedisTemplate<String, Object> redisTemplate;
    private final TransactionLimitValidator transactionLimitValidator;
    private final UserService userService;
    private final WalletService walletService;
    private final WalletRepository walletRepository;
    private final ExchangeTransactionRepository exchangeTransactionRepository;
    private final LedgerEntryRepository ledgerEntryRepository;
    private final CompanyPoolService companyPoolService;
    private final CurrencyLotService currencyLotService;
    private final UserExchangeUsageService userExchangeUsageService;

    public ExchangeQuoteResponse getExchangeQuote(Long userId, ExchangeQuoteRequest request) {

        /*
         * base=USD, quote=KRW로 고정
         * from == "USD"(USD→KRW, base 매도) → sellRate,
         * from == "KRW"(KRW→USD, base 매수) → buyRate,
         * */

        String fromCurrency = request.fromCurrency();
        String toCurrency = request.toCurrency();
        BigDecimal amount = request.amount();

        // 환전 최소값 검증
        if (fromCurrency.equals("KRW") && amount.compareTo(MIN_KRW_AMOUNT) < 0) {
            throw new BusinessException(ExchangeErrorCode.MINIMUM_AMOUNT_NOT_MET);
        } else if (fromCurrency.equals("USD") && amount.compareTo(MIN_USD_AMOUNT) < 0) {
            throw new BusinessException(ExchangeErrorCode.MINIMUM_AMOUNT_NOT_MET);
        }

        FxRateSnapshot fxRateSnapshot = exchangeRateProvider.getLatestRateOrThrowIfStale("USD", "KRW")
                .orElseThrow( () -> new BusinessException(ExchangeErrorCode.FEE_RATE_NOT_FOUND));
        BigDecimal appliedRate = fromCurrency.equals("USD") ? fxRateSnapshot.sellRate() : fxRateSnapshot.buyRate(); // todo: 현재 USD <-> WON 고정, 추후 다른 환율 추가 시 수정 필요

        BigDecimal feeRate = exchangeFeeProperties.getRates().get(fromCurrency + "-" + toCurrency);
        if (feeRate == null) {
            throw new BusinessException(ExchangeErrorCode.FEE_RATE_NOT_FOUND);
        }

        BigDecimal toAmount = fromCurrency.equals("KRW")
                ? amount.divide(appliedRate, 2, RoundingMode.FLOOR) // 소수점 버림
                : amount.multiply(appliedRate).setScale(0, RoundingMode.FLOOR); // 소수점 버림
        BigDecimal feeAmount = amount.multiply(feeRate);  // 출발 통화 기준 수수료
        BigDecimal totalAmount = amount.add(feeAmount);  // 출발 통화 기준 총 차감액
        LocalDateTime expiredAt = KstClock.now().plusMinutes(exchangeProperties.getQuoteExpirationMinutes());
        String quoteId = UUID.randomUUID().toString();

        // Quote redis에 저장
        ExchangeQuoteCache cache = new ExchangeQuoteCache(
                userId, fromCurrency, toCurrency, amount, toAmount,
                fxRateSnapshot.midRate(), fxRateSnapshot.spread(), appliedRate,
                feeAmount, totalAmount
        );
        redisTemplate.opsForValue().set(
                "quote:" + quoteId,
                cache,
                Duration.ofMinutes(exchangeProperties.getQuoteExpirationMinutes())
        );

        return ExchangeQuoteResponse.from(
                fromCurrency,
                toCurrency,
                amount,
                toAmount,
                appliedRate,
                feeAmount,
                totalAmount,
                expiredAt,
                quoteId
        );
    }

    /**
     * 사용자가 요청한 환전을 체결한다. 같은 멱등 키로 다시 요청하면 처음 체결한 결과를 그대로 돌려준다.
     */
    @Transactional
    public ExchangeResponse exchange(Long userId, ExchangeRequest request, String idempotencyKey) {
        // 서버가 만드는 키(예약 체결)를 사용자가 먼저 써서 체결을 막거나 바꿔치기하지 못하게 한다.
        if (idempotencyKey == null || idempotencyKey.isBlank()
                || idempotencyKey.length() > MAX_IDEMPOTENCY_KEY_LENGTH
                || idempotencyKey.startsWith(ExchangeExecutionCommand.RESERVED_KEY_PREFIX)) {
            throw new BusinessException(ExchangeErrorCode.INVALID_IDEMPOTENCY_KEY);
        }
        return executeExchange(userId, request, idempotencyKey);
    }

    /**
     * 환전 체결 본체. 서버 내부 체결(예약 환전)은 키 형식 검증 없이 이 메서드를 직접 호출한다.
     */
    @Transactional
    public ExchangeResponse executeExchange(Long userId, ExchangeRequest request, String idempotencyKey) {
        String quoteId = request.quoteId();

        // 멱등 키와 견적을 확인하기 전에 지갑부터 잠가 같은 사용자의 환전을 직렬화한다.
        // 확인을 먼저 하면 동시 요청이 모두 '아직 체결 전'으로 보고 같은 견적을 여러 번 체결한다.
        walletRepository.findAllByUserIdWithLock(userId);

        ExchangeTransaction existing = exchangeTransactionRepository.findByIdempotencyKey(idempotencyKey).orElse(null);
        if (existing != null) {
            return replay(userId, quoteId, existing);
        }
        if (exchangeTransactionRepository.existsByQuoteId(quoteId)) {
            throw new BusinessException(ExchangeErrorCode.QUOTE_ALREADY_USED);
        }

        // check quote (redis)
        ExchangeQuoteCache cache = (ExchangeQuoteCache) redisTemplate.opsForValue().get("quote:" + quoteId);
        if (cache == null) {throw new BusinessException(ExchangeErrorCode.QUOTE_NOT_FOUND);}
        if (!cache.userId().equals(userId)) {
            throw new BusinessException(ExchangeErrorCode.QUOTE_NOT_FOUND); // 본인 견적 아님
        }

        // check balance in user wallet
        String fromCurrency = cache.fromCurrency();
        String toCurrency = cache.toCurrency();
        Wallet fromWallet = walletService.getWalletWithLock(userId, cache.fromCurrency());
        Wallet toWallet = walletService.getWalletWithLock(userId, cache.toCurrency());

        if (fromWallet.getBalance().compareTo(cache.totalAmount()) < 0){
            throw new BusinessException(WalletErrorCode.INSUFFICIENT_BALANCE);
        }

        // -- 제한 검증 --
        // USD -> KRW 환전은 한도 제한 없음 (KRW -> USD 방향에만 건당/일일/연간 환전 한도 적용)
        boolean isLimitedDirection = fromCurrency.equals("KRW");

        User user = userService.getUser(userId);
        if (isLimitedDirection) {
            // 건당/일일 한도는 KRW 기준, 연간 한도는 USD 기준이므로 단위를 맞춰 각각 검증한다.
            transactionLimitValidator.validatePerExchange(user, cache.fromAmount());
            transactionLimitValidator.validateDailyExchange(user, cache.fromAmount());
            transactionLimitValidator.validateAnnualExchange(user, cache.toAmount());
        }

        // check wallet holding (KRW+USD 합산 기준, 환전으로 양쪽 지갑이 모두 바뀌므로 둘 다 갱신 후 잔액으로 계산)
        BigDecimal fromBalanceAfter = fromWallet.getBalance().subtract(cache.totalAmount()); // 차감 전에 미리 계산
        BigDecimal toBalanceAfter = toWallet.getBalance().add(cache.toAmount()); // deposit 전에 미리 계산
        BigDecimal totalHoldingKrw = walletService.toKrwEquivalent(fromCurrency, fromBalanceAfter)
                .add(walletService.toKrwEquivalent(toCurrency, toBalanceAfter));
        transactionLimitValidator.validateWalletHolding(user, totalHoldingKrw);

        // -- exchange --
        BigDecimal fromBalanceBefore = fromWallet.getBalance();
        BigDecimal toBalanceBefore = toWallet.getBalance();

        // wallet 값 정산
        fromWallet.withdraw(cache.totalAmount());  // 수수료 값이랑 환전하려는 돈
        toWallet.deposit(cache.toAmount());
        walletRepository.save(fromWallet);
        walletRepository.save(toWallet);

        // lot 정산
        String transferId = ExchangeTransaction.generateTransferId();
        currencyLotService.settleLots(fromWallet, toWallet, cache.fromAmount(), cache.toAmount(), cache.finalRate(), transferId);
        // Exchange transaction 저장
        String journalId = LedgerEntry.generateJournalId();

        ExchangeTransaction exchangeTransaction = ExchangeTransaction.create(
                transferId,
                user,
                fromWallet,
                toWallet,
                fromCurrency,
                toCurrency,
                cache.fromAmount(),
                cache.toAmount(),
                cache.baseRate(),
                cache.spreadRate(),
                cache.finalRate(),
                idempotencyKey,
                quoteId,
                cache.feeAmount());
        exchangeTransactionRepository.save(exchangeTransaction);

        // ledger entry 저장
        LedgerEntry fromEntry = LedgerEntry.create(
                journalId, LedgerEntryType.EXCHANGE, LedgerDirection.DEBIT,
                fromWallet.getId(), null, null,
                cache.fromCurrency(), cache.totalAmount(),
                fromBalanceBefore, fromWallet.getBalance(),
                LedgerRefType.EXCHANGE, exchangeTransaction.getTransactionId()
        );
        LedgerEntry toEntry = LedgerEntry.create(
                journalId, LedgerEntryType.EXCHANGE, LedgerDirection.CREDIT,
                toWallet.getId(), null, null,
                cache.toCurrency(), cache.toAmount(),
                toBalanceBefore, toWallet.getBalance(),
                LedgerRefType.EXCHANGE, exchangeTransaction.getTransactionId()
        );
        ledgerEntryRepository.save(fromEntry);
        ledgerEntryRepository.save(toEntry);

        // pool 갱신 X, 출금할 때 실제 자금 이동

        // 일일/연간 환전 한도 사용량 갱신 (USD -> KRW는 한도 제한 대상이 아니므로 누적하지 않음)
        // fromWallet/toWallet에 대한 비관적 락을 이미 보유한 트랜잭션 안에서 처리되므로,
        // 같은 유저의 동시 환전 요청은 직렬화되어 usage row 동시 갱신 문제가 발생하지 않는다.
        if (isLimitedDirection) {
            LocalDate today = LocalDate.now(ZoneId.of("Asia/Seoul"));
            int currentYear = today.getYear();
            userExchangeUsageService.addDailyExchange(userId, today, cache.fromAmount()); // KRW 기준
            userExchangeUsageService.addAnnualExchange(userId, currentYear, cache.toAmount()); // USD 기준 (KRW -> USD 환전 결과 수령액)
        }

        // transaction 완료 후 quote 삭제
        redisTemplate.delete("quote:" + quoteId);

        return ExchangeResponse.from(exchangeTransaction);
    }

    /** 이미 체결된 멱등 키: 같은 사용자·같은 견적이면 기존 결과를 돌려주고, 아니면 충돌로 본다. */
    private ExchangeResponse replay(Long userId, String quoteId, ExchangeTransaction existing) {
        if (!existing.getUser().getId().equals(userId)) {
            throw new BusinessException(ExchangeErrorCode.IDEMPOTENCY_KEY_CONFLICT);
        }
        if (!quoteId.equals(existing.getQuoteId())) {
            throw new BusinessException(ExchangeErrorCode.INVALID_IDEMPOTENCY_REQUEST);
        }
        return ExchangeResponse.from(existing);
    }
}
