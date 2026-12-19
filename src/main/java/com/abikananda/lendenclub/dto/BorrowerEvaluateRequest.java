package com.abikananda.lendenclub.dto;

import jakarta.validation.constraints.*;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import java.math.BigDecimal;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class BorrowerEvaluateRequest {

    @NotBlank
    private String sessionId;

    @NotBlank
    private String loanId;

    @NotBlank\n    private String borrowerName;

    @NotNull
    private Integer creditScore;

    @NotNull
    private Integer lendenScore;

    @NotNull @Positive
    private BigDecimal income;

    @NotNull @Positive
    private BigDecimal loanAmount;

    @NotNull @Positive
    private BigDecimal interestRate;

    @NotNull @Positive
    private Integer tenure;

    // Retained for backward compatibility. The platform does not provide EMI;
    // risk evaluation derives monthly principal payment from loanAmount / tenure.
    private BigDecimal emi;

    @NotNull
    private Integer age;

    @NotBlank
    private String borrowerType;

    @NotNull
    private Boolean repeated;

    private Boolean trusted;

    private String loanType;
    private String repaymentFrequency;
    private String gender;
    private String riskCategory;
}
