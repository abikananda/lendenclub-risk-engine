package com.abikananda.lendenclub.service;

import com.abikananda.lendenclub.domain.InvestmentStatus;
import com.abikananda.lendenclub.dto.InvestmentStatusRequest;
import com.abikananda.lendenclub.entity.BorrowerProfile;
import com.abikananda.lendenclub.entity.BorrowerSnapshot;
import com.abikananda.lendenclub.entity.Investment;
import com.abikananda.lendenclub.entity.Lender;
import com.abikananda.lendenclub.entity.LendingSession;
import com.abikananda.lendenclub.repository.BorrowerSnapshotRepository;
import com.abikananda.lendenclub.repository.BorrowerEvaluationRepository;
import com.abikananda.lendenclub.repository.InvestmentRepository;
import com.abikananda.lendenclub.exception.InvestmentConflictException;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.isA;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class InvestmentServiceTest {

    @Mock
    private InvestmentRepository investmentRepository;
    @Mock
    private BorrowerEvaluationRepository evaluationRepository;
    @Mock
    private BorrowerSnapshotRepository snapshotRepository;
    @Mock
    private LendingSessionService sessionService;
    @Mock
    private BorrowerIdentityService borrowerIdentityService;
    @Mock
    private AuditService auditService;

    private InvestmentService service;

    @BeforeEach
    void setUp() {
        service = new InvestmentService(
                investmentRepository,
                evaluationRepository,
                snapshotRepository,
                sessionService,
                borrowerIdentityService,
                auditService);
    }

    @Test
    void successfulStatusPersistsInvestmentAndUpdatesBorrowerLifetimeOnce() {
        Lender lender = Lender.builder().id(10L).username("test-user").build();
        LendingSession session = LendingSession.builder().sessionId("SESSION-1").lender(lender).build();
        BorrowerProfile profile = BorrowerProfile.builder()
                .id(7L)
                .publicId("profile-1")
                .displayName("Test Borrower")
                .normalizedName("test borrower")
                .totalLent(BigDecimal.ZERO)
                .successfulInvestmentCount(0L)
                .build();
        BorrowerSnapshot snapshot = BorrowerSnapshot.builder().borrowerProfile(profile).build();

        when(sessionService.requireActiveSessionForUpdate("SESSION-1")).thenReturn(session);
        when(investmentRepository.findByExternalInvestmentId("EXT-1")).thenReturn(Optional.empty());
        when(evaluationRepository.findFirstBySessionIdAndLoanIdAndDecisionOrderByEvaluatedAtDesc(
                "SESSION-1", "LOAN-1", com.abikananda.lendenclub.domain.LendingDecision.INVEST))
                .thenReturn(Optional.of(com.abikananda.lendenclub.entity.BorrowerEvaluation.builder()
                        .investmentAmount(new BigDecimal("250.00")).build()));
        when(evaluationRepository.markInvested(10L, "LOAN-1", "SESSION-1")).thenReturn(1);
        when(snapshotRepository.findTopBySessionIdAndLoanIdOrderByScrapedAtDesc("SESSION-1", "LOAN-1"))
                .thenReturn(Optional.of(snapshot));
        when(investmentRepository.save(any())).thenAnswer(invocation -> {
            Investment investment = invocation.getArgument(0);
            investment.setId(55L);
            return investment;
        });

        var response = service.recordStatus(request("SESSION-1", "EXT-1", InvestmentStatus.SUCCESS));

        assertEquals(55L, response.getId());
        assertEquals(InvestmentStatus.SUCCESS, response.getStatus());

        ArgumentCaptor<Investment> captor = ArgumentCaptor.forClass(Investment.class);
        verify(investmentRepository).save(captor.capture());
        Investment saved = captor.getValue();
        assertEquals("LOAN-1", saved.getLoanId());
        assertEquals(lender, saved.getLender());
        assertEquals(profile, saved.getBorrowerProfile());
        assertEquals(0, new BigDecimal("250.00").compareTo(saved.getRequestedAmount()));

        verify(sessionService).recordInvestmentResult(session, true, new BigDecimal("250.00"));
        verify(borrowerIdentityService).recordSuccessfulInvestment(profile, new BigDecimal("250.00"));
        verify(auditService).logEvent("INVESTMENT_STATUS", "SESSION-1", "LOAN-1", "Status=SUCCESS Amount=250.00");
    }

    @Test
    void duplicateSuccessForSameSessionAndLoanIsIdempotent() {
        Lender lender = Lender.builder().id(10L).username("test-user").build();
        LendingSession session = LendingSession.builder().sessionId("SESSION-1").lender(lender).build();
        Investment existing = Investment.builder()
                .id(99L)
                .loanId("LOAN-1")
                .sessionId("SESSION-1")
                .lender(lender)
                .requestedAmount(new BigDecimal("250.00"))
                .status(InvestmentStatus.SUCCESS)
                .externalInvestmentId("EXT-1")
                .build();

        when(sessionService.requireActiveSessionForUpdate("SESSION-1")).thenReturn(session);
        when(investmentRepository.findFirstBySessionIdAndLoanIdAndStatusOrderByRequestedAtDesc(
                "SESSION-1", "LOAN-1", InvestmentStatus.SUCCESS)).thenReturn(Optional.of(existing));

        var response = service.recordStatus(request("SESSION-1", "EXT-1", InvestmentStatus.SUCCESS));

        assertEquals(99L, response.getId());
        verify(investmentRepository, never()).save(any());
        verify(sessionService, never()).recordInvestmentResult(isA(LendingSession.class), anyBoolean(), isA(BigDecimal.class));
        verify(borrowerIdentityService, never()).recordSuccessfulInvestment(any(), any());
        verify(auditService, never()).logEvent(any(), any(), any(), any());
    }

    @Test
    void successStatusMustMatchTheAmountApprovedByRiskEngine() {
        LendingSession session = LendingSession.builder()
                .sessionId("SESSION-1").lender(Lender.builder().id(10L).build()).build();
        when(sessionService.requireActiveSessionForUpdate("SESSION-1")).thenReturn(session);
        when(investmentRepository.findFirstBySessionIdAndLoanIdAndStatusOrderByRequestedAtDesc(
                "SESSION-1", "LOAN-1", InvestmentStatus.SUCCESS)).thenReturn(Optional.empty());
        when(investmentRepository.findByExternalInvestmentId("EXT-1")).thenReturn(Optional.empty());
        when(evaluationRepository.findFirstBySessionIdAndLoanIdAndDecisionOrderByEvaluatedAtDesc(
                "SESSION-1", "LOAN-1", com.abikananda.lendenclub.domain.LendingDecision.INVEST))
                .thenReturn(Optional.of(com.abikananda.lendenclub.entity.BorrowerEvaluation.builder()
                        .investmentAmount(new BigDecimal("250.00")).build()));

        InvestmentStatusRequest mismatched = request("SESSION-1", "EXT-1", InvestmentStatus.SUCCESS);
        mismatched.setInvestmentAmount(new BigDecimal("500.00"));

        assertThrows(InvestmentConflictException.class, () -> service.recordStatus(mismatched));

        verify(evaluationRepository, never()).markInvested(any(), any(), any());
        verify(investmentRepository, never()).save(any());
    }

    @Test
    void duplicateSuccessWithDifferentAmountIsRejectedInsteadOfSilentlyAccepted() {
        LendingSession session = LendingSession.builder()
                .sessionId("SESSION-1").lender(Lender.builder().id(10L).build()).build();
        Investment existing = Investment.builder()
                .id(99L).loanId("LOAN-1").sessionId("SESSION-1")
                .requestedAmount(new BigDecimal("250.00"))
                .status(InvestmentStatus.SUCCESS).externalInvestmentId("EXT-1").build();
        when(sessionService.requireActiveSessionForUpdate("SESSION-1")).thenReturn(session);
        when(investmentRepository.findFirstBySessionIdAndLoanIdAndStatusOrderByRequestedAtDesc(
                "SESSION-1", "LOAN-1", InvestmentStatus.SUCCESS)).thenReturn(Optional.of(existing));

        InvestmentStatusRequest conflicting = request("SESSION-1", "EXT-1", InvestmentStatus.SUCCESS);
        conflicting.setInvestmentAmount(new BigDecimal("500.00"));

        assertThrows(InvestmentConflictException.class, () -> service.recordStatus(conflicting));
        verify(investmentRepository, never()).save(any());
        verify(sessionService, never()).recordInvestmentResult(isA(LendingSession.class), anyBoolean(), isA(BigDecimal.class));
    }

    @Test
    void reusedExternalIdWithDifferentStatusIsRejected() {
        LendingSession session = LendingSession.builder()
                .sessionId("SESSION-1").lender(Lender.builder().id(10L).build()).build();
        Investment existing = Investment.builder()
                .id(99L).loanId("LOAN-1").sessionId("SESSION-1")
                .requestedAmount(new BigDecimal("250.00"))
                .status(InvestmentStatus.SUCCESS).externalInvestmentId("EXT-1").build();
        when(sessionService.requireActiveSessionForUpdate("SESSION-1")).thenReturn(session);
        when(investmentRepository.findByExternalInvestmentId("EXT-1")).thenReturn(Optional.of(existing));

        assertThrows(InvestmentConflictException.class,
                () -> service.recordStatus(request("SESSION-1", "EXT-1", InvestmentStatus.FAILED)));
        verify(investmentRepository, never()).save(any());
    }

    @Test
    void duplicateExternalIdFromDifferentSessionIsRejected() {
        LendingSession session = LendingSession.builder()
                .sessionId("SESSION-2")
                .lender(Lender.builder().id(20L).build())
                .build();
        Investment existing = Investment.builder()
                .sessionId("SESSION-1")
                .externalInvestmentId("EXT-1")
                .build();

        when(sessionService.requireActiveSessionForUpdate("SESSION-2")).thenReturn(session);
        when(investmentRepository.findFirstBySessionIdAndLoanIdAndStatusOrderByRequestedAtDesc(
                "SESSION-2", "LOAN-1", InvestmentStatus.SUCCESS)).thenReturn(Optional.empty());
        when(investmentRepository.findByExternalInvestmentId("EXT-1")).thenReturn(Optional.of(existing));

        assertThrows(InvestmentConflictException.class,
                () -> service.recordStatus(request("SESSION-2", "EXT-1", InvestmentStatus.SUCCESS)));

        verify(investmentRepository, never()).save(any());
        verify(sessionService, never()).recordInvestmentResult(isA(LendingSession.class), anyBoolean(), isA(BigDecimal.class));
    }

    @Test
    void alreadySuccessfulInvestmentForSameLenderCannotBeRecordedAgain() {
        LendingSession session = LendingSession.builder()
                .sessionId("SESSION-2").lender(Lender.builder().id(10L).build()).build();
        when(sessionService.requireActiveSessionForUpdate("SESSION-2")).thenReturn(session);
        when(evaluationRepository.findFirstBySessionIdAndLoanIdAndDecisionOrderByEvaluatedAtDesc(
                "SESSION-2", "LOAN-1", com.abikananda.lendenclub.domain.LendingDecision.INVEST))
                .thenReturn(Optional.of(com.abikananda.lendenclub.entity.BorrowerEvaluation.builder()
                        .investmentAmount(new BigDecimal("250.00")).build()));
        when(evaluationRepository.markInvested(10L, "LOAN-1", "SESSION-2")).thenReturn(0);

        assertThrows(InvestmentConflictException.class,
                () -> service.recordStatus(request("SESSION-2", null, InvestmentStatus.SUCCESS)));

        verify(evaluationRepository).markInvested(10L, "LOAN-1", "SESSION-2");
        verify(investmentRepository, never()).save(any());
    }

    @Test
    void duplicateInitiatedInvestmentInSameSessionIsIdempotent() {
        Lender lender = Lender.builder().id(10L).build();
        LendingSession session = LendingSession.builder().sessionId("SESSION-1").lender(lender).build();
        Investment pending = Investment.builder()
                .id(101L).loanId("LOAN-1").sessionId("SESSION-1").lender(lender)
                .requestedAmount(new BigDecimal("250.00")).status(InvestmentStatus.INITIATED).build();
        when(sessionService.requireActiveSessionForUpdate("SESSION-1")).thenReturn(session);
        when(investmentRepository.findFirstByLender_IdAndLoanIdAndStatusOrderByRequestedAtDesc(
                10L, "LOAN-1", InvestmentStatus.INITIATED)).thenReturn(Optional.of(pending));

        var response = service.recordStatus(request("SESSION-1", null, InvestmentStatus.INITIATED));

        assertEquals(101L, response.getId());
        verify(investmentRepository, never()).save(any());
        verify(sessionService, never()).recordInvestmentResult(
                isA(LendingSession.class), anyBoolean(), isA(BigDecimal.class));
    }

    @Test
    void pendingInvestmentFromAnotherSessionBlocksRetry() {
        Lender lender = Lender.builder().id(10L).build();
        LendingSession session = LendingSession.builder().sessionId("SESSION-2").lender(lender).build();
        Investment pending = Investment.builder()
                .id(101L).loanId("LOAN-1").sessionId("SESSION-1").lender(lender)
                .requestedAmount(new BigDecimal("250.00")).status(InvestmentStatus.INITIATED).build();
        when(sessionService.requireActiveSessionForUpdate("SESSION-2")).thenReturn(session);
        when(investmentRepository.findFirstByLender_IdAndLoanIdAndStatusOrderByRequestedAtDesc(
                10L, "LOAN-1", InvestmentStatus.INITIATED)).thenReturn(Optional.of(pending));

        assertThrows(InvestmentConflictException.class,
                () -> service.recordStatus(request("SESSION-2", null, InvestmentStatus.INITIATED)));
        verify(investmentRepository, never()).save(any());
        verify(sessionService, never()).recordInvestmentResult(
                isA(LendingSession.class), anyBoolean(), isA(BigDecimal.class));
    }

    @Test
    void summaryIncludesUnresolvedInvestmentCountAndAmount() {
        when(investmentRepository.count()).thenReturn(3L);
        when(investmentRepository.countByStatus(InvestmentStatus.SUCCESS)).thenReturn(1L);
        when(investmentRepository.countByStatus(InvestmentStatus.FAILED)).thenReturn(0L);
        when(investmentRepository.countByStatus(InvestmentStatus.INITIATED)).thenReturn(0L);
        when(investmentRepository.countByStatus(InvestmentStatus.UNKNOWN)).thenReturn(2L);
        when(investmentRepository.sumAmountByStatus(InvestmentStatus.UNKNOWN))
                .thenReturn(new BigDecimal("500.00"));
        when(investmentRepository.sumTotalSuccessfulAmount()).thenReturn(new BigDecimal("250.00"));
        when(investmentRepository.countTodaySuccessful(any())).thenReturn(1L);
        when(investmentRepository.sumTodaySuccessfulAmount(any())).thenReturn(new BigDecimal("250.00"));

        var summary = service.getSummaryData();

        assertEquals(2L, summary.getUnknownInvestments());
        assertEquals(0, new BigDecimal("500.00").compareTo(summary.getUnknownInvestmentAmount()));
    }

    @Test
    void unknownOutcomeIsPersistedWithoutCountingAsSuccessOrFailure() {
        LendingSession session = LendingSession.builder()
                .sessionId("SESSION-1").lender(Lender.builder().id(10L).build()).build();
        when(sessionService.requireActiveSessionForUpdate("SESSION-1")).thenReturn(session);
        when(snapshotRepository.findTopBySessionIdAndLoanIdOrderByScrapedAtDesc("SESSION-1", "LOAN-1"))
                .thenReturn(Optional.empty());
        when(investmentRepository.save(any())).thenAnswer(invocation -> {
            Investment value = invocation.getArgument(0);
            value.setId(77L);
            return value;
        });

        InvestmentStatusRequest unknown = request("SESSION-1", null, InvestmentStatus.UNKNOWN);
        unknown.setMessage("Browser confirmation timed out; reconcile before retry");

        var response = service.recordStatus(unknown);

        assertEquals(77L, response.getId());
        assertEquals(InvestmentStatus.UNKNOWN, response.getStatus());
        verify(sessionService, never()).recordInvestmentResult(
                isA(LendingSession.class), anyBoolean(), isA(BigDecimal.class));
        verify(auditService).logEvent("INVESTMENT_STATUS", "SESSION-1", "LOAN-1",
                "Status=UNKNOWN Amount=250.00");
    }

    @Test
    void successTransitionsTheExistingInitiatedReservationInsteadOfCreatingAnotherRow() {
        Lender lender = Lender.builder().id(10L).username("test-user").build();
        LendingSession session = LendingSession.builder().sessionId("SESSION-1").lender(lender).build();
        BorrowerProfile profile = BorrowerProfile.builder().id(7L).publicId("profile-1")
                .displayName("Test Borrower").normalizedName("test borrower").build();
        Investment pending = Investment.builder().id(55L).loanId("LOAN-1").sessionId("SESSION-1")
                .lender(lender).requestedAmount(new BigDecimal("250.00"))
                .status(InvestmentStatus.INITIATED).build();
        when(sessionService.requireActiveSessionForUpdate("SESSION-1")).thenReturn(session);
        when(investmentRepository.findFirstByLender_IdAndLoanIdAndStatusOrderByRequestedAtDesc(
                10L, "LOAN-1", InvestmentStatus.INITIATED)).thenReturn(Optional.of(pending));
        when(investmentRepository.findByExternalInvestmentId("EXT-1")).thenReturn(Optional.empty());
        when(evaluationRepository.findFirstBySessionIdAndLoanIdAndDecisionOrderByEvaluatedAtDesc(
                "SESSION-1", "LOAN-1", com.abikananda.lendenclub.domain.LendingDecision.INVEST))
                .thenReturn(Optional.of(com.abikananda.lendenclub.entity.BorrowerEvaluation.builder()
                        .investmentAmount(new BigDecimal("250.00")).build()));
        when(evaluationRepository.markInvested(10L, "LOAN-1", "SESSION-1")).thenReturn(1);
        when(snapshotRepository.findTopBySessionIdAndLoanIdOrderByScrapedAtDesc("SESSION-1", "LOAN-1"))
                .thenReturn(Optional.of(BorrowerSnapshot.builder().borrowerProfile(profile).build()));
        when(investmentRepository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        var response = service.recordStatus(request("SESSION-1", "EXT-1", InvestmentStatus.SUCCESS));

        assertEquals(55L, response.getId());
        assertEquals(InvestmentStatus.SUCCESS, response.getStatus());
        verify(investmentRepository).save(pending);
        verify(sessionService).recordInvestmentResult(session, true, new BigDecimal("250.00"));
        verify(borrowerIdentityService).recordSuccessfulInvestment(profile, new BigDecimal("250.00"));
    }

    @Test
    void unknownTransitionsExistingInitiatedReservationWithoutCountingItAsFailure() {
        Lender lender = Lender.builder().id(10L).username("test-user").build();
        LendingSession session = LendingSession.builder().sessionId("SESSION-1").lender(lender).build();
        Investment pending = Investment.builder().id(56L).loanId("LOAN-1").sessionId("SESSION-1")
                .lender(lender).requestedAmount(new BigDecimal("250.00"))
                .status(InvestmentStatus.INITIATED).build();
        when(sessionService.requireActiveSessionForUpdate("SESSION-1")).thenReturn(session);
        when(investmentRepository.findFirstByLender_IdAndLoanIdAndStatusOrderByRequestedAtDesc(
                10L, "LOAN-1", InvestmentStatus.SUCCESS)).thenReturn(Optional.empty());
        when(investmentRepository.findFirstByLender_IdAndLoanIdAndStatusOrderByRequestedAtDesc(
                10L, "LOAN-1", InvestmentStatus.INITIATED)).thenReturn(Optional.of(pending));
        when(snapshotRepository.findTopBySessionIdAndLoanIdOrderByScrapedAtDesc("SESSION-1", "LOAN-1"))
                .thenReturn(Optional.empty());
        when(investmentRepository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        InvestmentStatusRequest request = request("SESSION-1", null, InvestmentStatus.UNKNOWN);
        request.setMessage("Browser outcome uncertain; reconcile manually");
        var response = service.recordStatus(request);

        assertEquals(56L, response.getId());
        assertEquals(InvestmentStatus.UNKNOWN, response.getStatus());
        verify(investmentRepository).save(pending);
        verify(sessionService, never()).recordInvestmentResult(
                isA(LendingSession.class), anyBoolean(), isA(BigDecimal.class));
    }

    @Test
    void successReconcilesAnUnknownInvestmentInPlace() {
        Lender lender = Lender.builder().id(10L).username("test-user").build();
        LendingSession session = LendingSession.builder().sessionId("SESSION-1").lender(lender).build();
        Investment unknown = Investment.builder().id(57L).loanId("LOAN-1").sessionId("SESSION-1")
                .lender(lender).requestedAmount(new BigDecimal("250.00"))
                .status(InvestmentStatus.UNKNOWN).build();
        when(sessionService.requireActiveSessionForUpdate("SESSION-1")).thenReturn(session);
        when(investmentRepository.findFirstByLender_IdAndLoanIdAndStatusOrderByRequestedAtDesc(
                10L, "LOAN-1", InvestmentStatus.INITIATED)).thenReturn(Optional.empty());
        when(investmentRepository.findFirstByLender_IdAndLoanIdAndStatusOrderByRequestedAtDesc(
                10L, "LOAN-1", InvestmentStatus.UNKNOWN)).thenReturn(Optional.of(unknown));
        when(investmentRepository.findByExternalInvestmentId("EXT-1")).thenReturn(Optional.empty());
        when(evaluationRepository.findFirstBySessionIdAndLoanIdAndDecisionOrderByEvaluatedAtDesc(
                "SESSION-1", "LOAN-1", com.abikananda.lendenclub.domain.LendingDecision.INVEST))
                .thenReturn(Optional.of(com.abikananda.lendenclub.entity.BorrowerEvaluation.builder()
                        .investmentAmount(new BigDecimal("250.00")).build()));
        when(evaluationRepository.markInvested(10L, "LOAN-1", "SESSION-1")).thenReturn(1);
        when(snapshotRepository.findTopBySessionIdAndLoanIdOrderByScrapedAtDesc("SESSION-1", "LOAN-1"))
                .thenReturn(Optional.empty());
        when(investmentRepository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        var response = service.recordStatus(request("SESSION-1", "EXT-1", InvestmentStatus.SUCCESS));

        assertEquals(57L, response.getId());
        assertEquals(InvestmentStatus.SUCCESS, response.getStatus());
        verify(investmentRepository).save(unknown);
        verify(sessionService).recordInvestmentResult(session, true, new BigDecimal("250.00"));
    }

    @Test
    void failedOutcomeReleasesTheReservedPortfolioCapacity() {
        Lender lender = Lender.builder().id(10L).username("test-user").build();
        LendingSession session = LendingSession.builder().sessionId("SESSION-1").lender(lender).build();
        Investment pending = Investment.builder().id(58L).loanId("LOAN-1").sessionId("SESSION-1")
                .lender(lender).requestedAmount(new BigDecimal("250.00"))
                .status(InvestmentStatus.INITIATED).build();
        when(sessionService.requireActiveSessionForUpdate("SESSION-1")).thenReturn(session);
        when(investmentRepository.findFirstByLender_IdAndLoanIdAndStatusOrderByRequestedAtDesc(
                10L, "LOAN-1", InvestmentStatus.SUCCESS)).thenReturn(Optional.empty());
        when(investmentRepository.findFirstByLender_IdAndLoanIdAndStatusOrderByRequestedAtDesc(
                10L, "LOAN-1", InvestmentStatus.INITIATED)).thenReturn(Optional.of(pending));
        when(snapshotRepository.findTopBySessionIdAndLoanIdOrderByScrapedAtDesc("SESSION-1", "LOAN-1"))
                .thenReturn(Optional.empty());
        when(investmentRepository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        var response = service.recordStatus(request("SESSION-1", null, InvestmentStatus.FAILED));

        assertEquals(InvestmentStatus.FAILED, response.getStatus());
        verify(evaluationRepository).releaseLoanClaim(10L, "LOAN-1", "SESSION-1");
        verify(sessionService).recordInvestmentResult(session, false, new BigDecimal("250.00"));
    }

    @Test
    void unresolvedQueueIncludesInitiatedAndUnknownReservationsOnly() {
        var pageable = PageRequest.of(0, 20);
        var page = new PageImpl<Investment>(List.of(), pageable, 0);
        when(investmentRepository.findAllByStatusInOrderByRequestedAtDesc(
                List.of(InvestmentStatus.INITIATED, InvestmentStatus.UNKNOWN), pageable)).thenReturn(page);

        var result = service.getUnresolvedInvestments(pageable);

        assertEquals(page, result);
        verify(investmentRepository).findAllByStatusInOrderByRequestedAtDesc(
                List.of(InvestmentStatus.INITIATED, InvestmentStatus.UNKNOWN), pageable);
    }

    @Test
    void initiatedReservationIsPersistedWithoutCountingAsFailure() {
        Lender lender = Lender.builder().id(10L).username("test-user").build();
        LendingSession session = LendingSession.builder().sessionId("SESSION-1").lender(lender).build();
        when(sessionService.requireActiveSessionForUpdate("SESSION-1")).thenReturn(session);
        when(investmentRepository.findFirstByLender_IdAndLoanIdAndStatusOrderByRequestedAtDesc(
                10L, "LOAN-1", InvestmentStatus.INITIATED)).thenReturn(Optional.empty());
        when(investmentRepository.findFirstByLender_IdAndLoanIdAndStatusOrderByRequestedAtDesc(
                10L, "LOAN-1", InvestmentStatus.UNKNOWN)).thenReturn(Optional.empty());
        when(investmentRepository.findFirstByLender_IdAndLoanIdAndStatusOrderByRequestedAtDesc(
                10L, "LOAN-1", InvestmentStatus.SUCCESS)).thenReturn(Optional.empty());
        when(snapshotRepository.findTopBySessionIdAndLoanIdOrderByScrapedAtDesc("SESSION-1", "LOAN-1"))
                .thenReturn(Optional.empty());
        when(investmentRepository.save(any())).thenAnswer(invocation -> {
            Investment value = invocation.getArgument(0);
            value.setId(59L);
            return value;
        });

        var response = service.recordStatus(request("SESSION-1", null, InvestmentStatus.INITIATED));

        assertEquals(59L, response.getId());
        assertEquals(InvestmentStatus.INITIATED, response.getStatus());
        verify(sessionService, never()).recordInvestmentResult(
                isA(LendingSession.class), anyBoolean(), isA(BigDecimal.class));
    }

    private InvestmentStatusRequest request(String sessionId, String externalId, InvestmentStatus status) {
        return InvestmentStatusRequest.builder()
                .sessionId(sessionId)
                .loanId("LOAN-1")
                .investmentAmount(new BigDecimal("250.00"))
                .status(status)
                .externalInvestmentId(externalId)
                .message("ok")
                .build();
    }
}
