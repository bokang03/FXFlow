package com.fxflow.domain.wallet.service;

import com.fxflow.domain.fxrate.entity.FxRate;
import com.fxflow.domain.fxrate.repository.FxRateRepository;
import com.fxflow.domain.fxrate.service.FxRateQueryService;
import com.fxflow.domain.ledger.repository.LedgerEntryRepository;
import com.fxflow.domain.transactionlimit.entity.TransactionLimit;
import com.fxflow.domain.transactionlimit.enums.LimitTier;
import com.fxflow.domain.transactionlimit.enums.LimitType;
import com.fxflow.domain.transactionlimit.repository.TransactionLimitRepository;
import com.fxflow.domain.user.entity.User;
import com.fxflow.domain.user.repository.UserRepository;
import com.fxflow.domain.wallet.dto.request.ExchangeQuoteRequest;
import com.fxflow.domain.wallet.dto.request.ExchangeRequest;
import com.fxflow.domain.wallet.dto.response.ExchangeResponse;
import com.fxflow.domain.wallet.entity.Wallet;
import com.fxflow.domain.wallet.errorcode.ExchangeErrorCode;
import com.fxflow.domain.wallet.repository.ExchangeTransactionRepository;
import com.fxflow.domain.wallet.repository.WalletRepository;
import com.fxflow.global.exception.BusinessException;
import com.fxflow.global.exchange.ExchangeExecutionCommand;
import com.fxflow.global.exchange.ExchangeExecutor;
import com.fxflow.global.fx.FxRateSnapshot;
import com.fxflow.support.AbstractIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;

@DisplayName("환전 멱등성 통합 테스트")
class ExchangeIdempotencyIntegrationTest extends AbstractIntegrationTest {

    private static final BigDecimal INITIAL_KRW = new BigDecimal("1000000");
    private static final BigDecimal AMOUNT = new BigDecimal("100000");
    private static final BigDecimal DEBIT_PER_EXCHANGE = new BigDecimal("100100"); // 테스트 설정 수수료 0.1% 포함
    private static final int THREADS = 8;

    @Autowired private ExchangeService exchangeService;
    @Autowired private ExchangeExecutor exchangeExecutor;
    @Autowired private ExchangeTransactionRepository exchangeTransactionRepository;
    @Autowired private FxRateRepository fxRateRepository;
    @Autowired private LedgerEntryRepository ledgerEntryRepository;
    @Autowired private TransactionLimitRepository transactionLimitRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private WalletRepository walletRepository;
    @Autowired private JdbcTemplate jdbcTemplate;

    @MockitoBean private FxRateQueryService exchangeRateProvider;

    private Long userId;
    private FxRate savedRate;

    @BeforeEach
    void setUp() {
        truncateAll();
        for (LimitType type : LimitType.values()) {
            for (String currency : List.of("KRW", "USD")) {
                transactionLimitRepository.save(TransactionLimit.create(
                        type, LimitTier.STANDARD, currency, new BigDecimal("100000000")));
            }
        }
        given(exchangeRateProvider.getLatestRateOrThrowIfStale("USD", "KRW")).willReturn(Optional.of(rate()));
        given(exchangeRateProvider.getLatestRate("USD", "KRW")).willReturn(Optional.of(rate()));
        // 보유 한도 검증은 저장된 환율로 원화 환산을 하므로, 다른 테스트의 데이터에 기대지 않고 직접 넣는다.
        savedRate = fxRateRepository.save(FxRate.create(
                "USD", "KRW", new BigDecimal("1000"), "test", LocalDateTime.now()));
        userId = createUserWithWallets("exchange-idem@example.com");
    }

    @AfterEach
    void cleanUp() {
        fxRateRepository.delete(savedRate);
        truncateAll();
    }

    @Test
    @DisplayName("같은 키로 동시에 요청하면 한 번만 체결되고 모두 같은 결과를 받는다")
    void sameKeyConcurrently_executesOnceAndReplays() throws Exception {
        ExchangeRequest request = quote(userId);

        List<Object> results = runConcurrently(i -> () -> exchangeService.exchange(userId, request, "same-key"));

        assertThat(results).allSatisfy(r -> assertThat(r).isInstanceOf(ExchangeResponse.class));
        assertThat(results.stream().map(r -> ((ExchangeResponse) r).transactionId()).distinct()).hasSize(1);
        assertExchangedTimes(1);
    }

    @Test
    @DisplayName("같은 견적을 서로 다른 키로 동시에 요청해도 한 번만 체결된다")
    void sameQuoteWithDifferentKeysConcurrently_executesOnce() throws Exception {
        ExchangeRequest request = quote(userId);

        List<Object> results = runConcurrently(i -> () -> exchangeService.exchange(userId, request, "key-" + i));

        assertThat(results.stream().filter(ExchangeResponse.class::isInstance)).hasSize(1);
        assertThat(results.stream().filter(BusinessException.class::isInstance)
                .map(e -> (Object) ((BusinessException) e).getErrorCode()))
                .hasSize(THREADS - 1)
                .containsOnly(ExchangeErrorCode.QUOTE_ALREADY_USED);
        assertExchangedTimes(1);
    }

    @Test
    @DisplayName("체결 후 견적이 사라진 뒤 같은 키로 재요청하면 기존 결과를 돌려준다")
    void retryAfterCompletion_replaysResult() {
        ExchangeRequest request = quote(userId);

        ExchangeResponse first = exchangeService.exchange(userId, request, "retry-key");
        ExchangeResponse retried = exchangeService.exchange(userId, request, "retry-key");

        assertThat(retried.transactionId()).isEqualTo(first.transactionId());
        assertThat(retried.toAmount()).isEqualByComparingTo(first.toAmount());
        assertExchangedTimes(1);
    }

    @Test
    @DisplayName("같은 키로 다른 견적을 요청하면 체결하지 않고 거부한다")
    void sameKeyWithDifferentQuote_isRejected() {
        exchangeService.exchange(userId, quote(userId), "reused-key");
        ExchangeRequest other = quote(userId);

        assertErrorCode(() -> exchangeService.exchange(userId, other, "reused-key"),
                ExchangeErrorCode.INVALID_IDEMPOTENCY_REQUEST);
        assertExchangedTimes(1);
    }

    @Test
    @DisplayName("다른 사용자가 쓴 키로는 거래 결과를 볼 수도, 체결할 수도 없다")
    void keyUsedByAnotherUser_isRejected() {
        exchangeService.exchange(userId, quote(userId), "owned-key");
        Long otherId = createUserWithWallets("exchange-idem-other@example.com");
        ExchangeRequest other = quote(otherId);

        assertErrorCode(() -> exchangeService.exchange(otherId, other, "owned-key"),
                ExchangeErrorCode.IDEMPOTENCY_KEY_CONFLICT);
        assertExchangedTimes(1);
    }

    @Test
    @DisplayName("견적과 키가 다르면 동시에 요청해도 각각 체결된다")
    void independentExchangesConcurrently_allExecute() throws Exception {
        List<ExchangeRequest> requests = new ArrayList<>();
        for (int i = 0; i < THREADS; i++) {
            requests.add(quote(userId));
        }

        List<Object> results = runConcurrently(
                i -> () -> exchangeService.exchange(userId, requests.get(i), "independent-" + i));

        assertThat(results).allSatisfy(r -> assertThat(r).isInstanceOf(ExchangeResponse.class));
        assertExchangedTimes(THREADS);
    }

    @Test
    @DisplayName("예약 체결은 같은 키로 다시 실행해도 처음 만든 거래를 돌려준다")
    void reservationExecution_isIdempotent() {
        ExchangeExecutionCommand command =
                new ExchangeExecutionCommand(userId, "KRW", "USD", AMOUNT, "reservation:1");

        Long first = exchangeExecutor.execute(command);
        Long second = exchangeExecutor.execute(command);

        assertThat(second).isEqualTo(first);
        assertExchangedTimes(1);
    }

    private void assertExchangedTimes(int times) {
        Wallet krw = walletRepository.findByUserIdAndCurrencyCode(userId, "KRW").orElseThrow();
        assertThat(krw.getBalance())
                .isEqualByComparingTo(INITIAL_KRW.subtract(DEBIT_PER_EXCHANGE.multiply(BigDecimal.valueOf(times))));
        assertThat(exchangeTransactionRepository.count()).isEqualTo(times);
        assertThat(ledgerEntryRepository.count()).isEqualTo(times * 2L);
    }

    private void assertErrorCode(Callable<?> call, ExchangeErrorCode expected) {
        assertThatThrownBy(call::call)
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(expected);
    }

    /** 모든 요청을 동시에 출발시키고, 각 요청의 결과 또는 예외를 모아 돌려준다. */
    private List<Object> runConcurrently(IntFunction<Callable<?>> task) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(THREADS);
        CountDownLatch ready = new CountDownLatch(THREADS);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Object>> futures = new ArrayList<>();
            for (int i = 0; i < THREADS; i++) {
                Callable<?> call = task.apply(i);
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    start.await();
                    return call.call();
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            List<Object> results = new ArrayList<>();
            for (Future<Object> future : futures) {
                try {
                    results.add(future.get(20, TimeUnit.SECONDS));
                } catch (ExecutionException e) {
                    results.add(e.getCause());
                }
            }
            return results;
        } finally {
            executor.shutdownNow();
        }
    }

    private ExchangeRequest quote(Long ownerId) {
        return new ExchangeRequest(exchangeService
                .getExchangeQuote(ownerId, new ExchangeQuoteRequest("KRW", "USD", AMOUNT))
                .quoteId());
    }

    private Long createUserWithWallets(String email) {
        User user = userRepository.save(User.create(email, "password", "환전 사용자"));
        walletRepository.save(Wallet.create(user, "KRW", INITIAL_KRW));
        walletRepository.save(Wallet.create(user, "USD", BigDecimal.ZERO));
        return user.getId();
    }

    private FxRateSnapshot rate() {
        return new FxRateSnapshot("USD", "KRW", new BigDecimal("1000.00000000"), BigDecimal.ZERO, LocalDateTime.now());
    }

    private void truncateAll() {
        jdbcTemplate.execute("""
                TRUNCATE TABLE
                    ledger_entries,
                    exchange_transactions,
                    transaction_limits,
                    wallets,
                    users
                RESTART IDENTITY CASCADE
                """);
    }
}
