package com.abikananda.lendenclub.repository;

import com.abikananda.lendenclub.domain.LendingDecision;
import com.abikananda.lendenclub.entity.BorrowerEvaluation;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.List;
import java.math.BigDecimal;
import java.util.Optional;

public interface BorrowerEvaluationRepository extends JpaRepository<BorrowerEvaluation, Long> {
    @Modifying
    @Query(value = "INSERT IGNORE INTO loan_approval (lender_id, loan_id, session_id, reserved_amount) VALUES (:lenderId, :loanId, :sessionId, :reservedAmount)", nativeQuery = true)
    int claimLoan(@Param("lenderId") Long lenderId, @Param("loanId") String loanId,
                  @Param("sessionId") String sessionId, @Param("reservedAmount") BigDecimal reservedAmount);

    @Query(value = "SELECT COALESCE(SUM(reserved_amount), 0) FROM loan_approval WHERE lender_id = :lenderId AND invested_at IS NULL", nativeQuery = true)
    BigDecimal sumActivePortfolioReservations(@Param("lenderId") Long lenderId);

    @Query(value = "SELECT COALESCE(SUM(i.requested_amount), 0) FROM investment i WHERE i.lender_id = :lenderId AND i.status IN ('INITIATED', 'UNKNOWN') AND NOT EXISTS (SELECT 1 FROM loan_approval a WHERE a.lender_id = i.lender_id AND a.loan_id = i.loan_id)", nativeQuery = true)
    BigDecimal sumUnclaimedUnresolvedInvestments(@Param("lenderId") Long lenderId);

    @Modifying
    @Query(value = "UPDATE loan_approval SET reserved_amount = 0 WHERE lender_id = :lenderId AND loan_id = :loanId AND session_id = :sessionId AND invested_at IS NULL", nativeQuery = true)
    int releaseLoanClaim(@Param("lenderId") Long lenderId, @Param("loanId") String loanId,
                         @Param("sessionId") String sessionId);

    @Modifying
    @Query(value = "UPDATE loan_approval SET invested_at = CURRENT_TIMESTAMP WHERE lender_id = :lenderId AND loan_id = :loanId AND session_id = :sessionId AND invested_at IS NULL", nativeQuery = true)
    int markInvested(@Param("lenderId") Long lenderId, @Param("loanId") String loanId,
                     @Param("sessionId") String sessionId);

    List<BorrowerEvaluation> findByLoanId(String loanId);
    Optional<BorrowerEvaluation> findFirstBySessionIdAndLoanIdAndDecisionOrderByEvaluatedAtDesc(
            String sessionId, String loanId, LendingDecision decision);
    Page<BorrowerEvaluation> findAllByOrderByEvaluatedAtDesc(Pageable pageable);
}
