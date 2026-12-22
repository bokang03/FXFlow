package com.fxflow.domain.remittancetransaction.repository;

import com.fxflow.domain.remittancetransaction.entity.RemittanceTransaction;
import com.fxflow.domain.remittancetransaction.enums.TransferStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface RemittanceTransactionRepository extends JpaRepository<RemittanceTransaction, Long> {

    /**
     * 특정 유저의 해외송금 거래 이력을 최신순으로 조회한다.
     */
    List<RemittanceTransaction> findByUserIdOrderByCreatedAtDesc(Long userId);

    /**
     * 특정 유저의 해외송금 거래 이력을 상태와 기간 조건으로 페이지 조회한다.
     * 기간은 from 이상 to 미만이며, null이면 해당 조건을 적용하지 않는다.
     */
    @Query("""
            select r
            from RemittanceTransaction r
            where r.userId = :userId
              and r.status in :statuses
              and (cast(:from as localdatetime) is null or r.createdAt >= :from)
              and (cast(:to as localdatetime) is null or r.createdAt < :to)
            """)
    Page<RemittanceTransaction> findHistory(
            @Param("userId") Long userId,
            @Param("statuses") Collection<TransferStatus> statuses,
            @Param("from") LocalDateTime from,
            @Param("to") LocalDateTime to,
            Pageable pageable
    );

    /**
     * 특정 송금 거래가 로그인한 사용자의 거래인지 확인하며 조회한다.
     */
    Optional<RemittanceTransaction> findByIdAndUserId(Long id, Long userId);

    /**
     * 동일 Idempotency-Key 송금 주문을 조회한다.
     */
    Optional<RemittanceTransaction> findByIdempotencyKey(String idempotencyKey);

    List<RemittanceTransaction> findAllByJournalIdIn(List<String> journalIds);

    /**
     * 상태 변경 대상 송금 거래를 잠금 조회한다.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from RemittanceTransaction r where r.id = :id")
    Optional<RemittanceTransaction> findByIdForUpdate(@Param("id") Long id);

    /**
     * 특정 유저의 진행중인 거래가 있는지 조회한다.
     */
    boolean existsByUserIdAndStatusIn(Long userId, List<TransferStatus> statuses);

    // 수취인 계좌번호와 상태로 완료된 송금 내역 조회 쿼리 추가
    Page<RemittanceTransaction> findByRecipientAccountNumberAndStatus(
            String accountNumber,
            TransferStatus status,
            Pageable pageable
    );
    /**
     * 입금 확인(FUNDED) 후 유예 시간이 지나도록 지급/환불로 넘어가지 못한 거래 ID를 조회한다.
     * afterCommit 즉시 지급이 서버 중단 등으로 유실된 건을 복구 스케줄러가 다시 집어 들기 위해 사용한다.
     * fundedAt이 없는 기존 행(컬럼 추가 이전에 FUNDED가 된 건)도 복구 대상에 포함한다.
     */
    @Query("""
            select r.id
            from RemittanceTransaction r
            where r.status = :status
              and (r.fundedAt is null or r.fundedAt <= :fundedBefore)
              and (r.lastPayoutAttemptAt is null or r.lastPayoutAttemptAt <= :attemptBefore)
            order by r.id
            """)
    List<Long> findPayoutRecoveryCandidateIds(
            @Param("status") TransferStatus status,
            @Param("fundedBefore") LocalDateTime fundedBefore,
            @Param("attemptBefore") LocalDateTime attemptBefore,
            Pageable pageable
    );

    /**
     * 유예 시간이 지난 FUNDED 거래 수를 센다. 복구 스케줄러의 고착 건수 지표에 사용한다.
     */
    @Query("""
            select count(r)
            from RemittanceTransaction r
            where r.status = :status
              and (r.fundedAt is null or r.fundedAt <= :fundedBefore)
            """)
    long countStuckFunded(
            @Param("status") TransferStatus status,
            @Param("fundedBefore") LocalDateTime fundedBefore
    );

    /**
     * 지급 재시도를 조건부 UPDATE로 선점한다. 영향 행이 1일 때만 선점에 성공한 것이다.
     *
     * - 여전히 FUNDED이고, 재시도 한도 미만이며, 직전 시도 후 유예 시간이 지난 경우에만 갱신한다.
     * - 여러 인스턴스가 같은 행을 동시에 선점하려 해도, 먼저 커밋한 쪽이 lastPayoutAttemptAt을 바꾸므로
     *   나머지는 WHERE 재평가에서 0행이 되어 중복 지급 시도가 생기지 않는다.
     * - 별도 트랜잭션으로 즉시 커밋해 선점 기록이 지급 처리 결과와 무관하게 남도록 한다.
     */
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update RemittanceTransaction r
            set r.payoutAttemptCount = r.payoutAttemptCount + 1,
                r.lastPayoutAttemptAt = :now
            where r.id = :id
              and r.status = :status
              and r.payoutAttemptCount < :maxAttempts
              and (r.lastPayoutAttemptAt is null or r.lastPayoutAttemptAt <= :attemptBefore)
            """)
    int claimPayoutRetry(
            @Param("id") Long id,
            @Param("status") TransferStatus status,
            @Param("maxAttempts") int maxAttempts,
            @Param("now") LocalDateTime now,
            @Param("attemptBefore") LocalDateTime attemptBefore
    );

    /**
     * 재시도 한도를 모두 쓴 FUNDED 거래를 운영자 확인 상태로 조건부 전환한다.
     * 자금은 회사 KRW 풀에 그대로 있으므로 한도 복구나 환불은 하지 않는다.
     */
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update RemittanceTransaction r
            set r.status = :targetStatus,
                r.failureReason = :reason
            where r.id = :id
              and r.status = :expectedStatus
              and r.payoutAttemptCount >= :maxAttempts
            """)
    int markManualReviewIfExhausted(
            @Param("id") Long id,
            @Param("expectedStatus") TransferStatus expectedStatus,
            @Param("targetStatus") TransferStatus targetStatus,
            @Param("maxAttempts") int maxAttempts,
            @Param("reason") String reason
    );
}
