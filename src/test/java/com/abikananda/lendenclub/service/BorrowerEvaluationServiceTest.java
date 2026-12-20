package com.abikananda.lendenclub.service;

import com.abikananda.lendenclub.domain.EvaluationResult;
import com.abikananda.lendenclub.domain.RiskLevel;
import com.abikananda.lendenclub.domain.LendingDecision;
import com.abikananda.lendenclub.domain.InvestmentStatus;
import com.abikananda.lendenclub.domain.AiRiskResult;
import com.abikananda.lendenclub.dto.BorrowerEvaluateRequest;
import com.abikananda.lendenclub.entity.BorrowerProfile;
import com.abikananda.lendenclub.entity.BorrowerSnapshot;
import com.abikananda.lendenclub.entity.Lender;
import com.abikananda.lendenclub.entity.LendingSession;
import com.abikananda.lendenclub.repository.BorrowerEvaluationRepository;
import com.abikananda.lendenclub.repository.InvestmentRepository;
import com.abikananda.lendenclub.repository.BorrowerSnapshotRepository;
import com.abikananda.lendenclub.repository.LenderRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import java.util.Optional;
import org.springframework.test.util.ReflectionTestUtils;

@ExtendWith(MockitoExtension.class)
class BorrowerEvaluationServiceTest {

    @Mock private LendingSessionService sessionService;
    @Mock private DroolsEvaluationService droolsService;
    @Mock private AiRiskService aiRiskService;
    @Mock private BorrowerSnapshotRepository snapshotRepository;
    @Mock private BorrowerEvaluationRepository evaluationRepository;
    @Mock private InvestmentRepository investmentRepository;
    @Mock private LenderRepository lenderRepository;
    @Mock private BorrowerIdentityService borrowerIdentityService;
    @Mock private TrustedBorrowerService trustedBorrowerService;
    @Mock private AuditService auditService;

    private BorrowerEvaluationService service;

    @BeforeEach
    void setUp() {
        lenient().when(sessionService.validateAndTouchSession("SESSION-1"))
                .thenReturn(LendingSession.builder().lender(Lender.builder().id(10L).build()).build());
        lenient().when(lenderRepository.lockByIdForUpdate(10L)).thenReturn(Optional.of(Lender.builder().id(10L).build()));
        lenient().when(investmentRepository.sumSuccessfulAmountByLender(10L)).thenReturn(BigDecimal.ZERO);
        lenient().when(evaluationRepository.sumActivePortfolioReservations(10L)).thenReturn(BigDecimal.ZERO);
        lenient().when(evaluationRepository.sumUnclaimedUnresolvedInvestments(10L)).thenReturn(BigDecimal.ZERO);
        lenient().when(investmentRepository.sumAmountByBorrowerProfileAndStatus(10L, InvestmentStatus.UNKNOWN))
                .thenReturn(BigDecimal.ZERO);
        service = new BorrowerEvaluationService(
                sessionService,
                droolsService,
                aiRiskService,
                new HybridRiskDecisionService("off"),
                snapshotRepository,
                evaluationRepository,
                investmentRepository,
                lenderRepository,
                borrowerIdentityService,
                trustedBorrowerService,
                auditService,
                new ObjectMapper(),
                "test-engine");
        ReflectionTestUtils.setField(service, "maxLenderPortfolioExposure", new BigDecimal("1000000.00"));
    }

    @Test
    void noMatchStillPersistsCompleteBorrowerSnapshotButDoesNotRunAiOrSaveEvaluation() {
        BorrowerEvaluateRequest request = request();
        BorrowerProfile profile = profile();
        when(borrowerIdentityService.resolveOrCreate("Test Borrower", "FEMALE", "SALARIED", 35)).thenReturn(profile);
        when(droolsService.evaluateSpecificRule(any(), eq("SESSION-1"), eq("Bulk Lenders")))
                .thenReturn(EvaluationResult.builder()
                        .decision(null)
                        .riskLevel(RiskLevel.HIGH)
                        .ruleName(null)
                        .reason("No match")
                        .build());

        var response = service.evaluateSpecificRule(request, "Bulk Lenders");

        assertNull(response.getDecision());
        assertNull(response.getEvaluationId());
        verify(sessionService).validateAndTouchSession("SESSION-1");

        ArgumentCaptor<BorrowerSnapshot> snapshotCaptor = ArgumentCaptor.forClass(BorrowerSnapshot.class);
        verify(snapshotRepository).save(snapshotCaptor.capture());
        BorrowerSnapshot snapshot = snapshotCaptor.getValue();

        assertEquals("LOAN-1", snapshot.getLoanId());
        assertEquals("Test Borrower", snapshot.getBorrowerName());
        assertEquals(profile, snapshot.getBorrowerProfile());
        assertEquals("PERSONAL", snapshot.getLoanType());
        assertEquals("MONTHLY", snapshot.getRepaymentFrequency());
        assertEquals("FEMALE", snapshot.getGender());
        assertEquals("LOW", snapshot.getRiskCategory());
        assertEquals(701, snapshot.getCreditScore());
        assertEquals(800, snapshot.getLendenScore());
        assertEquals(0, new BigDecimal("50000").compareTo(snapshot.getIncome()));

        verify(aiRiskService, never()).evaluate(any());
        verify(evaluationRepository, never()).save(any());
        verify(trustedBorrowerService, never()).isTrusted(any());
    }

    @Test
    void borrowerIdentityPersistenceFailureFailsClosedBeforeDroolsOrApprovalClaim() {
        when(borrowerIdentityService.resolveOrCreate("Test Borrower", "FEMALE", "SALARIED", 35))
                .thenThrow(new IllegalStateException("database unavailable"));

        org.junit.jupiter.api.Assertions.assertThrows(
                IllegalStateException.class,
                () -> service.evaluateSpecificRule(request(), "Bulk Lenders"));

        verify(droolsService, never()).evaluateSpecificRule(any(), any(), any());
        verify(aiRiskService, never()).evaluate(any());
        verify(evaluationRepository, never()).claimLoan(any(), any(), any(), any());
        verify(evaluationRepository, never()).save(any());
        verify(snapshotRepository, never()).save(any());
    }

    @Test
    void trustedRuleDerivesTrustedFlagFromRegistryInsteadOfRequestPayload() {
        BorrowerEvaluateRequest request = request();
        request.setTrusted(false);
        BorrowerProfile profile = profile();
        when(borrowerIdentityService.resolveOrCreate("Test Borrower", "FEMALE", "SALARIED", 35)).thenReturn(profile);
        when(trustedBorrowerService.isTrusted(profile)).thenReturn(true);
        when(droolsService.evaluateSpecificRule(any(), eq("SESSION-1"), eq("Trusted Lenders - Low Risk")))
                .thenReturn(EvaluationResult.builder().decision(null).reason("No match").build());

        service.evaluateSpecificRule(request, "Trusted Lenders - Low Risk");

        ArgumentCaptor<com.abikananda.lendenclub.domain.BorrowerFact> factCaptor =
                ArgumentCaptor.forClass(com.abikananda.lendenclub.domain.BorrowerFact.class);
        verify(droolsService).evaluateSpecificRule(factCaptor.capture(), eq("SESSION-1"), eq("Trusted Lenders - Low Risk"));
        assertEquals(true, factCaptor.getValue().getTrusted());
    }

    @Test
    void previouslyInvestedLoanSkipsWithoutRunningAnotherRule() {
        BorrowerEvaluateRequest request = request();
        when(investmentRepository.existsByLender_IdAndLoanIdAndStatus(10L, "LOAN-1", InvestmentStatus.SUCCESS))
                .thenReturn(true);

        var response = service.evaluateSpecificRule(request, "Daily Repayment Lenders");

        assertEquals(LendingDecision.SKIP, response.getDecision());
        assertEquals(BigDecimal.ZERO, response.getInvestmentAmount());
        verify(evaluationRepository, never()).save(any());
        verify(droolsService, never()).evaluateSpecificRule(any(), any(), any());
    }

    @Test
    void loanWithoutSuccessfulInvestmentCanBeApproved() {
        BorrowerEvaluateRequest request = request();
        request.setEmi(new BigDecimal("99999"));
        request.setRepaymentFrequency(" daily ");
        when(borrowerIdentityService.resolveOrCreate("Test Borrower", "FEMALE", "SALARIED", 35))
                .thenReturn(profile());
        when(borrowerIdentityService.lockForExposureCheck(any())).thenAnswer(invocation -> invocation.getArgument(0));
        when(investmentRepository.sumAmountByBorrowerProfileAndStatus(10L, InvestmentStatus.INITIATED))
                .thenReturn(BigDecimal.ZERO);
        when(droolsService.evaluateSpecificRule(any(), eq("SESSION-1"), eq("Bulk Lenders")))
                .thenReturn(EvaluationResult.builder().decision(LendingDecision.INVEST)
                        .riskLevel(RiskLevel.HIGH).investmentAmount(new BigDecimal("250"))
                        .ruleName("Bulk Lenders").build());
        when(aiRiskService.evaluate(any())).thenReturn(AiRiskResult.builder().build());
        when(evaluationRepository.claimLoan(10L, "LOAN-1", "SESSION-1", new BigDecimal("250"))).thenReturn(1);
        when(evaluationRepository.save(any())).thenAnswer(invocation -> {
            com.abikananda.lendenclub.entity.BorrowerEvaluation evaluation = invocation.getArgument(0);
            evaluation.setId(42L);
            return evaluation;
        });

        var response = service.evaluateSpecificRule(request, "Bulk Lenders");

        assertEquals(LendingDecision.INVEST, response.getDecision());
        assertEquals(42L, response.getEvaluationId());
        verify(investmentRepository).existsByLender_IdAndLoanIdAndStatus(10L, "LOAN-1", InvestmentStatus.SUCCESS);
        ArgumentCaptor<com.abikananda.lendenclub.domain.BorrowerFact> fact =
                ArgumentCaptor.forClass(com.abikananda.lendenclub.domain.BorrowerFact.class);
        verify(droolsService).evaluateSpecificRule(fact.capture(), eq("SESSION-1"), eq("Bulk Lenders"));
        assertEquals("DAILY", fact.getValue().getRepaymentFrequency());
        assertEquals(0, new BigDecimal("1250").compareTo(fact.getValue().getEmi()));
    }

    @Test
    void lenderPortfolioExposureAboveConfiguredLimitIsSkippedBeforeLoanClaim() {
        ReflectionTestUtils.setField(service, "maxLenderPortfolioExposure", new BigDecimal("1000.00"));
        when(borrowerIdentityService.resolveOrCreate("Test Borrower", "FEMALE", "SALARIED", 35))
                .thenReturn(profile());
        when(investmentRepository.sumSuccessfulAmountByLender(10L))
                .thenReturn(new BigDecimal("900.00"));
        when(evaluationRepository.sumActivePortfolioReservations(10L)).thenReturn(BigDecimal.ZERO);
        when(droolsService.evaluateSpecificRule(any(), eq("SESSION-1"), eq("Bulk Lenders")))
                .thenReturn(EvaluationResult.builder().decision(LendingDecision.INVEST)
                        .riskLevel(RiskLevel.HIGH).investmentAmount(new BigDecimal("250.00"))
                        .ruleName("Bulk Lenders").build());
        when(aiRiskService.evaluate(any())).thenReturn(AiRiskResult.builder().build());

        var response = service.evaluateSpecificRule(request(), "Bulk Lenders");

        assertEquals(LendingDecision.SKIP, response.getDecision());
        org.junit.jupiter.api.Assertions.assertTrue(response.getReason().contains("portfolio exposure limit exceeded"));
        verify(lenderRepository).lockByIdForUpdate(10L);
        verify(evaluationRepository, never()).claimLoan(10L, "LOAN-1", "SESSION-1", new BigDecimal("250"));
    }

    @Test
    void missingLenderPortfolioLimitFailsClosed() {
        ReflectionTestUtils.setField(service, "maxLenderPortfolioExposure", BigDecimal.ZERO);
        when(borrowerIdentityService.resolveOrCreate("Test Borrower", "FEMALE", "SALARIED", 35))
                .thenReturn(profile());
        when(droolsService.evaluateSpecificRule(any(), eq("SESSION-1"), eq("Bulk Lenders")))
                .thenReturn(EvaluationResult.builder().decision(LendingDecision.INVEST)
                        .riskLevel(RiskLevel.HIGH).investmentAmount(new BigDecimal("250.00"))
                        .ruleName("Bulk Lenders").build());
        when(aiRiskService.evaluate(any())).thenReturn(AiRiskResult.builder().build());

        var response = service.evaluateSpecificRule(request(), "Bulk Lenders");

        assertEquals(LendingDecision.SKIP, response.getDecision());
        org.junit.jupiter.api.Assertions.assertTrue(response.getReason().contains("not configured"));
        verify(evaluationRepository, never()).claimLoan(10L, "LOAN-1", "SESSION-1", new BigDecimal("250"));
    }

    @Test
    void borrowerExposureAboveConfiguredLimitIsSkippedBeforeLoanClaim() {
        BorrowerEvaluateRequest request = request();
        BorrowerProfile existingProfile = profile();
        existingProfile.setTotalLent(new BigDecimal("49900.00"));
        when(borrowerIdentityService.resolveOrCreate("Test Borrower", "FEMALE", "SALARIED", 35))
                .thenReturn(existingProfile);
        when(droolsService.evaluateSpecificRule(any(), eq("SESSION-1"), eq("Bulk Lenders")))
                .thenReturn(EvaluationResult.builder().decision(LendingDecision.INVEST)
                        .riskLevel(RiskLevel.HIGH).investmentAmount(new BigDecimal("250.00"))
                        .ruleName("Bulk Lenders").build());
        when(aiRiskService.evaluate(any())).thenReturn(AiRiskResult.builder().build());
        when(borrowerIdentityService.lockForExposureCheck(existingProfile)).thenReturn(existingProfile);
        when(investmentRepository.sumAmountByBorrowerProfileAndStatus(10L, InvestmentStatus.INITIATED))
                .thenReturn(BigDecimal.ZERO);

        var response = service.evaluateSpecificRule(request, "Bulk Lenders");

        assertEquals(LendingDecision.SKIP, response.getDecision());
        assertEquals(BigDecimal.ZERO, response.getInvestmentAmount());
        org.junit.jupiter.api.Assertions.assertTrue(response.getReason().contains("exposure limit exceeded"));
        verify(evaluationRepository, never()).claimLoan(10L, "LOAN-1", "SESSION-1", new BigDecimal("250"));
        verify(evaluationRepository, never()).save(any());
    }

    @Test
    void concurrentEvaluationsOnlyAllowOneAtomicLoanClaim() throws Exception {
        AtomicBoolean claimed = new AtomicBoolean();
        when(borrowerIdentityService.resolveOrCreate("Test Borrower", "FEMALE", "SALARIED", 35))
                .thenReturn(profile());
        when(borrowerIdentityService.lockForExposureCheck(any())).thenAnswer(invocation -> invocation.getArgument(0));
        when(investmentRepository.sumAmountByBorrowerProfileAndStatus(10L, InvestmentStatus.INITIATED))
                .thenReturn(BigDecimal.ZERO);
        when(droolsService.evaluateSpecificRule(any(), eq("SESSION-1"), eq("Bulk Lenders")))
                .thenAnswer(invocation -> EvaluationResult.builder()
                        .decision(LendingDecision.INVEST)
                        .riskLevel(RiskLevel.HIGH)
                        .investmentAmount(new BigDecimal("250"))
                        .ruleName("Bulk Lenders")
                        .build());
        when(aiRiskService.evaluate(any())).thenReturn(AiRiskResult.builder().build());
        when(evaluationRepository.claimLoan(10L, "LOAN-1", "SESSION-1", new BigDecimal("250")))
                .thenAnswer(invocation -> claimed.compareAndSet(false, true) ? 1 : 0);
        when(evaluationRepository.save(any())).thenAnswer(invocation -> {
            com.abikananda.lendenclub.entity.BorrowerEvaluation evaluation = invocation.getArgument(0);
            evaluation.setId(42L);
            return evaluation;
        });

        var pool = Executors.newFixedThreadPool(2);
        var start = new CountDownLatch(1);
        try {
            var first = pool.submit(() -> {
                start.await();
                return service.evaluateSpecificRule(request(), "Bulk Lenders");
            });
            var second = pool.submit(() -> {
                start.await();
                return service.evaluateSpecificRule(request(), "Bulk Lenders");
            });
            start.countDown();

            var a = first.get();
            var b = second.get();
            assertEquals(1, java.util.stream.Stream.of(a, b)
                    .filter(response -> response.getDecision() == LendingDecision.INVEST).count());
            assertEquals(1, java.util.stream.Stream.of(a, b)
                    .filter(response -> response.getDecision() == LendingDecision.SKIP).count());
            verify(evaluationRepository, times(2)).claimLoan(10L, "LOAN-1", "SESSION-1", new BigDecimal("250"));
            verify(evaluationRepository, times(1)).save(any());
        } finally {
            pool.shutdownNow();
        }
    }

    private BorrowerProfile profile() {
        return BorrowerProfile.builder()
                .id(10L)
                .publicId("profile-1")
                .displayName("Test Borrower")
                .normalizedName("test borrower")
                .borrowerTypeNormalized("salaried")
                .totalLent(BigDecimal.ZERO)
                .successfulInvestmentCount(0L)
                .build();
    }

    private BorrowerEvaluateRequest request() {
        return BorrowerEvaluateRequest.builder()
                .sessionId("SESSION-1")
                .loanId("LOAN-1")
                .borrowerName("Test Borrower")
                .creditScore(701)
                .lendenScore(800)
                .income(new BigDecimal("50000"))
                .loanAmount(new BigDecimal("5000"))
                .interestRate(new BigDecimal("36.48"))
                .tenure(4)
                .emi(new BigDecimal("1250"))
                .age(35)
                .borrowerType("SALARIED")
                .repeated(false)
                .loanType("PERSONAL")
                .repaymentFrequency("MONTHLY")
                .gender("FEMALE")
                .riskCategory("LOW")
                .build();
    }
}
