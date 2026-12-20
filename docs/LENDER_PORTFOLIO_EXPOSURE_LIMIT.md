# Lender-wide portfolio exposure limit

The risk engine enforces a lender-wide exposure ceiling before approving a borrower.

Configure `MAX_LENDER_PORTFOLIO_EXPOSURE` as a positive INR amount in the risk-engine environment. The default is deliberately `0.00`, which blocks every new INVEST approval until an operator explicitly chooses a ceiling.

The calculation includes recorded investments in `SUCCESS`, `INITIATED`, and `UNKNOWN` states. INITIATED rows reserve capacity as soon as the automation selects a loan; UNKNOWN rows continue to consume capacity until manually reconciled. FAILED, CANCELLED, and REJECTED rows do not consume portfolio exposure.

The check obtains a pessimistic write lock on the lender row before calculating exposure, serializing concurrent approval attempts for that lender. Keep this setting consistent with the actual capital allocated to LenDenClub. Do not choose a value merely to make CI pass.

Example deployment setting (replace with the lender's approved cap):
```text
MAX_LENDER_PORTFOLIO_EXPOSURE=<approved INR limit>
```

This is a control on new approvals, not a substitute for comparing the ledger against the actual platform wallet and outstanding portfolio.
