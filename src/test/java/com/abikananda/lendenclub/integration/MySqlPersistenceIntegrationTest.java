package com.abikananda.lendenclub.integration;

import com.abikananda.lendenclub.domain.InvestmentStatus;
import com.abikananda.lendenclub.domain.LendingDecision;
import com.abikananda.lendenclub.dto.BorrowerEvaluateRequest;
import com.abikananda.lendenclub.dto.BorrowerEvaluateResponse;
import com.abikananda.lendenclub.dto.InvestmentStatusRequest;
import com.abikananda.lendenclub.entity.BorrowerProfile;
import com.abikananda.lendenclub.entity.BorrowerSnapshot;
import com.abikananda.lendenclub.entity.Lender;
import com.abikananda.lendenclub.entity.LendingSession;
import com.abikananda.lendenclub.exception.InvestmentConflictException;
import com.abikananda.lendenclub.repository.BorrowerEvaluationRepository;
import com.abikananda.lendenclub.repository.BorrowerProfileRepository;
import com.abikananda.lendenclub.repository.BorrowerSnapshotRepository;
import com.abikananda.lendenclub.repository.InvestmentRepository;
import com.abikananda.lendenclub.repository.LenderRepository;
import com.abikananda.lendenclub.repository.LendingSessionRepository;
import com.abikananda.lendenclub.service.BorrowerEvaluationService;
import com.abikananda.lendenclub.service.InvestmentService;
import com.abikananda.lendenclub.service.LendingSessionService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest
class MySqlPersistenceIntegrationTest {

    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("lendenclub_test")
            .withUsername("test")
            .withPassword("test");

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("spring.flyway.baseline-on-migrate", () -> false);
        registry.add("server.address", () -> "0.0.0.0");
        registry.add("backend.auth.api-key", () -> "integration-test-api-key");
        registry.add("otp.credentials.encryption-key",
                () -> "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=");
    }

    @Autowired
    private LenderRepository lenderRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private LendingSessionService sessionService;

    @Autowired
    private LendingSessionRepository sessionRepository;

    @Autowired
    private InvestmentService investmentService;

    @Autowired
    private InvestmentRepository investmentRepository;

    @Autowired
    private BorrowerEvaluationService borrowerEvaluationService;

    @Autowired
    private BorrowerEvaluationRepository evaluationRepository;

    @Autowired
    private BorrowerSnapshotRepository snapshotRepository;

    @Autowired
    private BorrowerProfileRepository borrowerProfileRepository;

    @Test
    void flywayCreatesSchemaAndCrossStackPersistenceIsConsistent() {
        Lender lender = lenderRepository.save(Lender.builder()
                .externalLenderId("LENDER-TEST")
                .displayName("Integration Test Lender")
                .walletAmount(new BigDecimal("10000.00"))
                .username("integration-user")
                .mobileNumber("9999999999")
                .otpUsername("integration-otp")
                .otpPassword("test-password")
                .active(true)
                .build());

        String storedOtpPassword = jdbcTemplate.queryForObject(
                "SELECT otp_password FROM lender WHERE id = ?", String.class, lender.getId());
        assertNotNull(storedOtpPassword);
        assertTrue(storedOtpPassword.startsWith("enc:v1:"));

        LendingSession session = sessionService.createSession(lender);
        assertNotNull(session.getSessionId());

        BorrowerEvaluateRequest matchingBorrower = borrowerRequest(
                session.getSessionId(), "LOAN-EVAL-MATCH", 620, 760, "93566", "5500");
        BorrowerEvaluateResponse matched = borrowerEvaluationService.evaluateSpecificRule(
                matchingBorrower, "Bulk Lenders");

        assertEquals(LendingDecision.INVEST, matched.getDecision());
        assertNotNull(matched.getEvaluationId());
        assertEquals("BULK_LENDERS", matched.getRule());
        assertEquals(1, evaluationRepository.findByLoanId("LOAN-EVAL-MATCH").size());

        BorrowerEvaluateRequest noMatchBorrower = borrowerRequest(
                session.getSessionId(), "LOAN-EVAL-NO-MATCH", 620, 650, "93566", "5500");
        BorrowerEvaluateResponse noMatch = borrowerEvaluationService.evaluateSpecificRule(
                noMatchBorrower, "Bulk Lenders");

        assertNull(noMatch.getDecision());
        assertNull(noMatch.getEvaluationId());
        assertEquals(0, evaluationRepository.findByLoanId("LOAN-EVAL-NO-MATCH").size());
        assertEquals(2, snapshotRepository.count());
        assertEquals(1, borrowerProfileRepository.count());

        BorrowerSnapshot persistedSnapshot = snapshotRepository.findAll().stream()
                .filter(snapshot -> "LOAN-EVAL-MATCH".equals(snapshot.getLoanId()))
                .findFirst()
                .orElseThrow();
        assertEquals("Integration Borrower", persistedSnapshot.getBorrowerName());
        assertNotNull(persistedSnapshot.getBorrowerProfile());
        Long snapshotBorrowerProfileId = persistedSnapshot.getBorrowerProfile().getId();
        assertNotNull(snapshotBorrowerProfileId);
        assertEquals("PERSONAL", persistedSnapshot.getLoanType());
        assertEquals("MONTHLY", persistedSnapshot.getRepaymentFrequency());
        assertEquals("FEMALE", persistedSnapshot.getGender());
        assertEquals("LOW", persistedSnapshot.getRiskCategory());

        InvestmentStatusRequest request = InvestmentStatusRequest.builder()
                .sessionId(session.getSessionId())
                .loanId("LOAN-EVAL-MATCH")
                .investmentAmount(new BigDecimal("250.00"))
                .status(InvestmentStatus.SUCCESS)
                .externalInvestmentId("EXT-INTEGRATION-1")
                .message("success")
                .build();

        investmentService.recordStatus(request);
        investmentService.recordStatus(request);

        LendingSession laterSession = sessionService.createSession(lender);
        BorrowerEvaluateResponse duplicateAcrossSessions = borrowerEvaluationService.evaluateSpecificRule(
                borrowerRequest(laterSession.getSessionId(), "LOAN-EVAL-MATCH", 620, 760, "93566", "5500"),
                "Bulk Lenders");
        assertEquals(LendingDecision.SKIP, duplicateAcrossSessions.getDecision());
        assertEquals(1, evaluationRepository.findByLoanId("LOAN-EVAL-MATCH").size());

        assertThrows(InvestmentConflictException.class, () -> investmentService.recordStatus(
                InvestmentStatusRequest.builder().sessionId(laterSession.getSessionId())
                        .loanId("LOAN-EVAL-MATCH").investmentAmount(new BigDecimal("250.00"))
                        .status(InvestmentStatus.SUCCESS).build()));

        assertEquals(1, investmentRepository.countBySessionId(session.getSessionId()));

        LendingSession persisted = sessionRepository.findBySessionId(session.getSessionId()).orElseThrow();
        assertEquals(2, persisted.getTotalBorrowersEvaluated());
        assertEquals(1, persisted.getTotalInvestments());
        assertEquals(1, persisted.getSuccessfulInvestments());
        assertEquals(0, new BigDecimal("250.00").compareTo(persisted.getTotalAmountInvested()));

        var persistedInvestment = investmentRepository.findByExternalInvestmentId("EXT-INTEGRATION-1").orElseThrow();
        assertEquals(lender.getId(), persistedInvestment.getLender().getId());
        assertNotNull(persistedInvestment.getBorrowerProfile());
        assertEquals(snapshotBorrowerProfileId, persistedInvestment.getBorrowerProfile().getId());

        BorrowerProfile profile = borrowerProfileRepository.findById(snapshotBorrowerProfileId).orElseThrow();
        assertEquals(0, new BigDecimal("250.00").compareTo(profile.getTotalLent()));
        assertEquals(1L, profile.getSuccessfulInvestmentCount());
        assertNotNull(profile.getLastLentAt());
    }

    @Test
    void concurrentSessionsCannotApproveTheSameLoanTwice() throws Exception {
        Lender lender = lenderRepository.save(Lender.builder()
                .externalLenderId("LENDER-CONCURRENT")
                .displayName("Concurrent Test Lender")
                .walletAmount(new BigDecimal("10000.00"))
                .username("concurrent-user")
                .mobileNumber("9999999998")
                .otpUsername("concurrent-otp")
                .otpPassword("test-password")
                .active(true)
                .build());
        LendingSession first = sessionService.createSession(lender);
        LendingSession second = sessionService.createSession(lender);

        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        var start = new java.util.concurrent.CountDownLatch(1);
        try {
            var firstResult = pool.submit(() -> {
                start.await();
                return borrowerEvaluationService.evaluateSpecificRule(
                        borrowerRequest(first.getSessionId(), "LOAN-CONCURRENT-1", 620, 760, "93566", "5500"),
                        "Bulk Lenders");
            });
            var secondResult = pool.submit(() -> {
                start.await();
                return borrowerEvaluationService.evaluateSpecificRule(
                        borrowerRequest(second.getSessionId(), "LOAN-CONCURRENT-1", 620, 760, "93566", "5500"),
                        "Bulk Lenders");
            });

            start.countDown();
            BorrowerEvaluateResponse a = firstResult.get();
            BorrowerEvaluateResponse b = secondResult.get();

            assertEquals(1, java.util.stream.Stream.of(a, b)
                    .filter(response -> response.getDecision() == LendingDecision.INVEST).count());
            assertEquals(1, java.util.stream.Stream.of(a, b)
                    .filter(response -> response.getDecision() == LendingDecision.SKIP).count());
            assertEquals(1, evaluationRepository.findByLoanId("LOAN-CONCURRENT-1").size());
            assertEquals(1, jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM loan_approval WHERE lender_id = ? AND loan_id = ?",
                    Integer.class, lender.getId(), "LOAN-CONCURRENT-1"));
        } finally {
            pool.shutdownNow();
        }
    }

    private BorrowerEvaluateRequest borrowerRequest(
            String sessionId,
            String loanId,
            int creditScore,
            int lendenScore,
            String income,
            String loanAmount) {
        return BorrowerEvaluateRequest.builder()
                .sessionId(sessionId)
                .loanId(loanId)
                .borrowerName("Integration Borrower")
                .creditScore(creditScore)
                .lendenScore(lendenScore)
                .income(new BigDecimal(income))
                .loanAmount(new BigDecimal(loanAmount))
                .interestRate(new BigDecimal("36.48"))
                .tenure(4)
                .emi(new BigDecimal("1000.00"))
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
