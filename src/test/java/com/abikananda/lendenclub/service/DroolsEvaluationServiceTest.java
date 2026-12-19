package com.abikananda.lendenclub.service;

import com.abikananda.lendenclub.config.DroolsConfig;
import com.abikananda.lendenclub.domain.BorrowerFact;
import com.abikananda.lendenclub.domain.EvaluationResult;
import com.abikananda.lendenclub.domain.LendingDecision;
import com.abikananda.lendenclub.domain.RiskLevel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.*;

class DroolsEvaluationServiceTest {

    private DroolsEvaluationService droolsService;

    @BeforeEach
    void setUp() {
        DroolsConfig config = new DroolsConfig();
        droolsService = new DroolsEvaluationService(config.kieContainer());
    }

    @Test
    void testLowCreditScore_Rejection() {
        BorrowerFact fact = BorrowerFact.builder()
                .loanId("LOA-100")
                .creditScore(549)
                .lendenScore(800)
                .income(new BigDecimal("60000"))
                .loanAmount(new BigDecimal("10000"))
                .interestRate(new BigDecimal("20"))
                .tenure(6)
                .emi(new BigDecimal("2000"))
                .age(30)
                .borrowerType("SELF-EMPLOYED")
                .repeated(true)
                .build();

        EvaluationResult res = droolsService.evaluate(fact, "LS-TEST");
        assertEquals(LendingDecision.REJECT, res.getDecision());
        assertEquals(RiskLevel.HIGH, res.getRiskLevel());
        assertEquals("Reject - Low Credit Score", res.getRuleName());
    }

    @Test
    void testRepeatedLendersHighRisk_Success() {
        BorrowerFact fact = BorrowerFact.builder()
                .loanId("LOA-101")
                .creditScore(710)
                .lendenScore(780)
                .income(new BigDecimal("50000"))
                .loanAmount(new BigDecimal("15000"))
                .interestRate(new BigDecimal("22"))
                .tenure(6)
                .emi(new BigDecimal("2800"))
                .age(35)
                .borrowerType("SALARIED")
                .repeated(true)
                .build();

        EvaluationResult res = droolsService.evaluateSpecificRule(
                fact,
                "LS-TEST",
                "Repeated Lenders - High Risk"
        );
        assertEquals(LendingDecision.INVEST, res.getDecision());
        assertEquals(RiskLevel.HIGH, res.getRiskLevel());
        assertEquals("Repeated Lenders - High Risk", res.getRuleName());
        assertEquals(new BigDecimal("1000.00"), res.getInvestmentAmount());
    }

    @Test
    void testDefaultSkip() {
        BorrowerFact fact = BorrowerFact.builder()
                .loanId("LOA-102")
                .creditScore(680)
                .lendenScore(650)
                .income(new BigDecimal("40000"))
                .loanAmount(new BigDecimal("10000"))
                .interestRate(new BigDecimal("15"))
                .tenure(12)
                .emi(new BigDecimal("1000"))
                .age(25)
                .borrowerType("SALARIED")
                .repeated(false)
                .build();

        EvaluationResult res = droolsService.evaluate(fact, "LS-TEST");
        assertEquals(LendingDecision.SKIP, res.getDecision());
    }

    @Test
    void testBulkLenders_RepeatingDecimalRatio_DoesNotThrow() {
        BorrowerFact fact = BorrowerFact.builder()
                .loanId("LOA-RATIO-BULK")
                .creditScore(620)
                .lendenScore(760)
                .income(new BigDecimal("93566"))
                .loanAmount(new BigDecimal("5500"))
                .interestRate(new BigDecimal("36.48"))
                .tenure(4)
                .emi(new BigDecimal("1375"))
                .age(47)
                .borrowerType("SALARIED")
                .repeated(false)
                .build();

        EvaluationResult res = assertDoesNotThrow(
                () -> droolsService.evaluateSpecificRule(fact, "LS-TEST", "Bulk Lenders")
        );

        assertEquals(LendingDecision.INVEST, res.getDecision());
        assertEquals("Bulk Lenders", res.getRuleName());
        assertEquals(new BigDecimal("250.00"), res.getInvestmentAmount());
    }

    @Test
    void testRepeatedLenders_RepeatingDecimalRatio_DoesNotThrow() {
        BorrowerFact fact = BorrowerFact.builder()
                .loanId("LOA-RATIO-REPEATED")
                .creditScore(701)
                .lendenScore(800)
                .income(new BigDecimal("25026"))
                .loanAmount(new BigDecimal("4000"))
                .interestRate(new BigDecimal("36.48"))
                .tenure(4)
                .emi(new BigDecimal("1000"))
                .age(42)
                .borrowerType("SALARIED")
                .repeated(true)
                .build();

        EvaluationResult res = assertDoesNotThrow(
                () -> droolsService.evaluateSpecificRule(fact, "LS-TEST", "Repeated Lenders - High Risk")
        );

        assertEquals(LendingDecision.INVEST, res.getDecision());
        assertEquals("Repeated Lenders - High Risk", res.getRuleName());
        assertEquals(new BigDecimal("1000.00"), res.getInvestmentAmount());
    }

    @Test
    void bulkLendersAcceptsExactLoanToIncomeBoundary() {
        BorrowerFact fact = BorrowerFact.builder()
                .loanId("LOA-BULK-BOUNDARY")
                .creditScore(620)
                .lendenScore(760)
                .income(new BigDecimal("30000"))
                .loanAmount(new BigDecimal("27000"))
                .interestRate(new BigDecimal("36.48"))
                .tenure(4)
                .emi(new BigDecimal("6750"))
                .age(35)
                .borrowerType("SALARIED")
                .repeated(false)
                .build();

        EvaluationResult result = droolsService.evaluateSpecificRule(fact, "LS-TEST", "Bulk Lenders");

        assertEquals(LendingDecision.INVEST, result.getDecision());
        assertEquals(new BigDecimal("250.00"), result.getInvestmentAmount());
    }

    @Test
    void bulkLendersRejectsLoanToIncomeRatioJustAboveBoundary() {
        BorrowerFact fact = BorrowerFact.builder()
                .loanId("LOA-BULK-ABOVE-BOUNDARY")
                .creditScore(620)
                .lendenScore(760)
                .income(new BigDecimal("30000"))
                .loanAmount(new BigDecimal("27001"))
                .interestRate(new BigDecimal("36.48"))
                .tenure(4)
                .emi(new BigDecimal("6750.25"))
                .age(35)
                .borrowerType("SALARIED")
                .repeated(false)
                .build();

        EvaluationResult result = droolsService.evaluateSpecificRule(fact, "LS-TEST", "Bulk Lenders");

        assertNull(result.getDecision());
    }

    @Test
    void repaymentRulesRequireMatchingFrequency() {
        BorrowerFact fact = BorrowerFact.builder().loanId("FREQUENCY-1")
                .creditScore(760).lendenScore(800).income(new BigDecimal("80000"))
                .loanAmount(new BigDecimal("10000")).interestRate(new BigDecimal("25"))
                .tenure(6).age(35).borrowerType("SALARIED").build();

        fact.setRepaymentFrequency("MONTHLY");
        assertNull(droolsService.evaluateSpecificRule(fact, "LS-TEST", "Daily Repayment Lenders").getDecision());
        assertEquals(LendingDecision.INVEST,
                droolsService.evaluateSpecificRule(fact, "LS-TEST", "Monthly Repayment - High Risk").getDecision());

        fact.setRepaymentFrequency("DAILY");
        assertEquals(LendingDecision.INVEST,
                droolsService.evaluateSpecificRule(fact, "LS-TEST", "Daily Repayment Lenders").getDecision());
        assertNull(droolsService.evaluateSpecificRule(fact, "LS-TEST", "Monthly Repayment - High Risk").getDecision());
    }

    @Test
    void highEmiRejectionUsesLoanAndTenureRatherThanProvidedEmi() {
        BorrowerFact fact = BorrowerFact.builder().loanId("EMI-1")
                .creditScore(700).lendenScore(800).income(new BigDecimal("10000"))
                .loanAmount(new BigDecimal("5000")).interestRate(new BigDecimal("25"))
                .tenure(2).emi(BigDecimal.ONE).age(35).borrowerType("SALARIED").build();
        assertEquals(LendingDecision.REJECT,
                droolsService.evaluateSpecificRule(fact, "LS-TEST", "Reject - Monthly Payment Too High").getDecision());
    }
}
