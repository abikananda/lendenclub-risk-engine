package com.abikananda.lendenclub.service;

import com.abikananda.lendenclub.domain.InvestmentStatus;
import com.abikananda.lendenclub.domain.LendingDecision;
import com.abikananda.lendenclub.dto.InvestmentResponse;
import com.abikananda.lendenclub.dto.InvestmentStatusRequest;
import com.abikananda.lendenclub.dto.InvestmentSummaryResponse;
import com.abikananda.lendenclub.entity.BorrowerProfile;
import com.abikananda.lendenclub.entity.Investment;
import com.abikananda.lendenclub.entity.LendingSession;
import com.abikananda.lendenclub.exception.InvestmentConflictException;
import com.abikananda.lendenclub.repository.BorrowerSnapshotRepository;
import com.abikananda.lendenclub.repository.BorrowerEvaluationRepository;
import com.abikananda.lendenclub.repository.InvestmentRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.Objects;

@Service
public class InvestmentService {

    private static final Logger log = LoggerFactory.getLogger(InvestmentService.class);

    private final InvestmentRepository investmentRepository;
    private final BorrowerEvaluationRepository evaluationRepository;
    private final BorrowerSnapshotRepository snapshotRepository;
    private final LendingSessionService sessionService;
    private final BorrowerIdentityService borrowerIdentityService;
    private final AuditService auditService;

    public InvestmentService(InvestmentRepository investmentRepository,
                             BorrowerEvaluationRepository evaluationRepository,
                             BorrowerSnapshotRepository snapshotRepository,
                             LendingSessionService sessionService,
                             BorrowerIdentityService borrowerIdentityService,
                             AuditService auditService) {
        this.investmentRepository = investmentRepository;
        this.evaluationRepository = evaluationRepository;
        this.snapshotRepository = snapshotRepository;
        this.sessionService = sessionService;
        this.borrowerIdentityService = borrowerIdentityService;
        this.auditService = auditService;
    }

    @Transactional
    public InvestmentResponse recordStatus(InvestmentStatusRequest req) {
        log.info("sessionId={} loanId={} Investment status update received: status={} extId={}",
                req.getSessionId(), req.getLoanId(), req.getStatus(), req.getExternalInvestmentId());

        LendingSession session = sessionService.requireActiveSessionForUpdate(req.getSessionId());

        // An initiated loan is a live reservation. Treat a repeat from the same session
        // as idempotent and reject a competing session instead of creating a second row.
        if (req.getStatus() == InvestmentStatus.INITIATED) {
            Optional<Investment> pending = investmentRepository
                    .findFirstByLender_IdAndLoanIdAndStatusOrderByRequestedAtDesc(
                            session.getLender().getId(), req.getLoanId(), InvestmentStatus.INITIATED);
            if (pending.isPresent()) {
                Investment existing = pending.get();
                if (!existing.getSessionId().equals(req.getSessionId())) {
                    throw new InvestmentConflictException(
                            "Loan already has a pending investment for this lender; reconcile it before retrying");
                }
                assertSameInvestmentRequest(existing, req);
                return mapToResponse(existing);
            }
            if (investmentRepository.findFirstByLender_IdAndLoanIdAndStatusOrderByRequestedAtDesc(
                    session.getLender().getId(), req.getLoanId(), InvestmentStatus.UNKNOWN).isPresent()) {
                throw new InvestmentConflictException(
                        "Loan has an unresolved UNKNOWN investment for this lender; reconcile it before retrying");
            }
        }

        if (req.getStatus() != InvestmentStatus.SUCCESS
                && investmentRepository.findFirstByLender_IdAndLoanIdAndStatusOrderByRequestedAtDesc(
                        session.getLender().getId(), req.getLoanId(), InvestmentStatus.SUCCESS).isPresent()) {
            throw new InvestmentConflictException(
                    "Loan is already recorded as SUCCESS for this lender; conflicting status transition rejected");
        }

        Optional<Investment> pendingForTransition = Optional.empty();
        if (req.getStatus() != InvestmentStatus.INITIATED) {
            pendingForTransition = investmentRepository
                    .findFirstByLender_IdAndLoanIdAndStatusOrderByRequestedAtDesc(
                            session.getLender().getId(), req.getLoanId(), InvestmentStatus.INITIATED);
            if (pendingForTransition.isEmpty()) {
                pendingForTransition = investmentRepository
                        .findFirstByLender_IdAndLoanIdAndStatusOrderByRequestedAtDesc(
                                session.getLender().getId(), req.getLoanId(), InvestmentStatus.UNKNOWN);
            }
            if (pendingForTransition.isPresent()) {
                Investment pending = pendingForTransition.get();
                if (!pending.getSessionId().equals(req.getSessionId())) {
                    throw new InvestmentConflictException(
                            "Unresolved investment belongs to another session; reconcile it before changing status");
                }
                if (pending.getRequestedAmount() == null
                        || pending.getRequestedAmount().compareTo(req.getInvestmentAmount()) != 0) {
                    throw new InvestmentConflictException(
                            "Investment amount differs from the unresolved reservation; refusing status transition");
                }
                if (pending.getStatus() == req.getStatus()) {
                    return mapToResponse(pending);
                }
            }
        }

        if (req.getStatus() == InvestmentStatus.SUCCESS) {
            Optional<Investment> existingSuccess = investmentRepository
                    .findFirstBySessionIdAndLoanIdAndStatusOrderByRequestedAtDesc(
                            req.getSessionId(), req.getLoanId(), InvestmentStatus.SUCCESS);
            if (existingSuccess.isPresent()) {
                Investment existing = existingSuccess.get();
                assertSameInvestmentRequest(existing, req);
                log.info("Idempotent SUCCESS ignored for sessionId={} loanId={}",
                        req.getSessionId(), req.getLoanId());
                return mapToResponse(existing);
            }
        }

        if (req.getExternalInvestmentId() != null && !req.getExternalInvestmentId().isBlank()) {
            Optional<Investment> existing = investmentRepository.findByExternalInvestmentId(req.getExternalInvestmentId());
            if (existing.isPresent()) {
                Investment previous = existing.get();
                if (!previous.getSessionId().equals(req.getSessionId())
                        || !previous.getLoanId().equals(req.getLoanId())) {
                    throw new InvestmentConflictException("External investment ID already belongs to a different session or loan");
                }
                assertSameInvestmentRequest(previous, req);
                log.info("Idempotent duplicate ignored for externalInvestmentId={}", req.getExternalInvestmentId());
                return mapToResponse(previous);
            }
        }

        if (req.getStatus() == InvestmentStatus.SUCCESS) {
            var approval = evaluationRepository
                    .findFirstBySessionIdAndLoanIdAndDecisionOrderByEvaluatedAtDesc(
                            req.getSessionId(), req.getLoanId(), LendingDecision.INVEST);
            if (approval.isEmpty()
                    || approval.get().getInvestmentAmount() == null
                    || approval.get().getInvestmentAmount().compareTo(req.getInvestmentAmount()) != 0) {
                throw new InvestmentConflictException(
                        "Investment amount does not match the approved amount for this lender and loan");
            }
            if (evaluationRepository.markInvested(
                    session.getLender().getId(), req.getLoanId(), req.getSessionId()) == 0) {
                throw new InvestmentConflictException(
                        "Loan has no unspent approval for this lender and session; reconcile before recording success");
            }
        }

        BorrowerProfile borrowerProfile = snapshotRepository
                .findTopBySessionIdAndLoanIdOrderByScrapedAtDesc(req.getSessionId(), req.getLoanId())
                .map(snapshot -> snapshot.getBorrowerProfile())
                .orElse(null);

        // Complete the original reservation in place. Keeping one row per loan prevents
        // INITIATED exposure from being counted again after SUCCESS/UNKNOWN reconciliation.
        if (pendingForTransition.isPresent()) {
            Investment pending = pendingForTransition.get();
            pending.setStatus(req.getStatus());
            pending.setExternalInvestmentId(req.getExternalInvestmentId());
            pending.setFailureReason(req.getMessage());
            pending.setCompletedAt(req.getStatus() == InvestmentStatus.SUCCESS
                    ? OffsetDateTime.now(ZoneOffset.UTC) : null);
            Investment transitioned = investmentRepository.save(pending);

            boolean success = req.getStatus() == InvestmentStatus.SUCCESS;
            if (req.getStatus() != InvestmentStatus.UNKNOWN && req.getStatus() != InvestmentStatus.INITIATED) {
                sessionService.recordInvestmentResult(session, success, req.getInvestmentAmount());
            }
            if (req.getStatus() == InvestmentStatus.FAILED
                    || req.getStatus() == InvestmentStatus.CANCELLED
                    || req.getStatus() == InvestmentStatus.REJECTED) {
                evaluationRepository.releaseLoanClaim(
                        session.getLender().getId(), req.getLoanId(), req.getSessionId());
            }
            if (success && borrowerProfile != null) {
                borrowerIdentityService.recordSuccessfulInvestment(borrowerProfile, req.getInvestmentAmount());
            }
            auditService.logEvent("INVESTMENT_STATUS", req.getSessionId(), req.getLoanId(),
                    "Transitioned INITIATED to " + req.getStatus() + " Amount=" + req.getInvestmentAmount());
            return mapToResponse(transitioned);
        }

        Investment investment = Investment.builder()
                .loanId(req.getLoanId())
                .sessionId(req.getSessionId())
                .lender(session.getLender())
                .borrowerProfile(borrowerProfile)
                .requestedAmount(req.getInvestmentAmount())
                .status(req.getStatus())
                .externalInvestmentId(req.getExternalInvestmentId())
                .failureReason(req.getMessage())
                .completedAt(req.getStatus() == InvestmentStatus.SUCCESS ? OffsetDateTime.now(ZoneOffset.UTC) : null)
                .build();

        investment = investmentRepository.save(investment);

        boolean isSuccess = req.getStatus() == InvestmentStatus.SUCCESS;
        // UNKNOWN is not a failure or success: the platform outcome must be reconciled.
        // Do not distort success/failure counters while preserving the unresolved record.
        if (req.getStatus() != InvestmentStatus.UNKNOWN && req.getStatus() != InvestmentStatus.INITIATED) {
            sessionService.recordInvestmentResult(session, isSuccess, req.getInvestmentAmount());
        }
        if (req.getStatus() == InvestmentStatus.FAILED
                || req.getStatus() == InvestmentStatus.CANCELLED
                || req.getStatus() == InvestmentStatus.REJECTED) {
            evaluationRepository.releaseLoanClaim(
                    session.getLender().getId(), req.getLoanId(), req.getSessionId());
        }

        if (isSuccess && borrowerProfile != null) {
            borrowerIdentityService.recordSuccessfulInvestment(borrowerProfile, req.getInvestmentAmount());
            log.info("Borrower lifetime lending updated borrowerPublicId={} totalLent={} successfulInvestments={}",
                    borrowerProfile.getPublicId(), borrowerProfile.getTotalLent(),
                    borrowerProfile.getSuccessfulInvestmentCount());
        } else if (isSuccess) {
            log.warn("Successful investment has no borrower profile sessionId={} loanId={}; lifetime borrower total not updated",
                    req.getSessionId(), req.getLoanId());
        }

        auditService.logEvent("INVESTMENT_STATUS", req.getSessionId(), req.getLoanId(),
                "Status=" + req.getStatus() + " Amount=" + req.getInvestmentAmount());

        return mapToResponse(investment);
    }

    public InvestmentSummaryResponse getSummaryData() {
        OffsetDateTime startOfDay = OffsetDateTime.now(ZoneId.of("Asia/Kolkata"))
                .toLocalDate().atStartOfDay(ZoneId.of("Asia/Kolkata")).toOffsetDateTime();

        return InvestmentSummaryResponse.builder()
                .totalInvestments(investmentRepository.count())
                .successfulInvestments(investmentRepository.countByStatus(InvestmentStatus.SUCCESS))
                .failedInvestments(investmentRepository.countByStatus(InvestmentStatus.FAILED))
                .pendingInvestments(investmentRepository.countByStatus(InvestmentStatus.INITIATED))
                .unknownInvestments(investmentRepository.countByStatus(InvestmentStatus.UNKNOWN))
                .unknownInvestmentAmount(investmentRepository.sumAmountByStatus(InvestmentStatus.UNKNOWN))
                .totalAmountInvested(investmentRepository.sumTotalSuccessfulAmount())
                .todayInvestmentCount(investmentRepository.countTodaySuccessful(startOfDay))
                .todayInvestmentAmount(investmentRepository.sumTodaySuccessfulAmount(startOfDay))
                .build();
    }

    public List<Investment> getInvestmentsForLoan(String loanId) {
        return investmentRepository.findByLoanId(loanId);
    }

    public Page<Investment> getRecentInvestments(Pageable pageable) {
        return investmentRepository.findAllByOrderByRequestedAtDesc(pageable);
    }

    public Page<Investment> getUnresolvedInvestments(Pageable pageable) {
        return investmentRepository.findAllByStatusInOrderByRequestedAtDesc(
                List.of(InvestmentStatus.INITIATED, InvestmentStatus.UNKNOWN), pageable);
    }

    private void assertSameInvestmentRequest(Investment existing, InvestmentStatusRequest request) {
        boolean sameAmount = existing.getRequestedAmount() != null
                && request.getInvestmentAmount() != null
                && existing.getRequestedAmount().compareTo(request.getInvestmentAmount()) == 0;
        boolean sameStatus = existing.getStatus() == request.getStatus();
        boolean sameExternalId = Objects.equals(
                existing.getExternalInvestmentId(), request.getExternalInvestmentId());
        if (!sameAmount || !sameStatus || !sameExternalId) {
            throw new InvestmentConflictException(
                    "Conflicting duplicate investment status request; amount, status and external investment ID must match the original record");
        }
    }

    private InvestmentResponse mapToResponse(Investment i) {
        return InvestmentResponse.builder()
                .id(i.getId())
                .loanId(i.getLoanId())
                .sessionId(i.getSessionId())
                .requestedAmount(i.getRequestedAmount())
                .status(i.getStatus())
                .externalInvestmentId(i.getExternalInvestmentId())
                .failureReason(i.getFailureReason())
                .requestedAt(i.getRequestedAt())
                .build();
    }
}
