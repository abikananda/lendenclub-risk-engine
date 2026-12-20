# Recovering an UNKNOWN investment

An `UNKNOWN` investment means the browser invoked a financial action but could not prove whether LenDenClub accepted it. It is neither a success nor a failure.

## Mandatory handling

1. Stop the lending workflow. Do not rerun the same loan or click Continue again.
2. Open LenDenClub independently and inspect the investment/loan history using the exact loan ID and amount.
3. If the platform shows the investment, capture its external investment reference and record `SUCCESS` with the exact approved amount.
4. If the platform definitively confirms that no investment was created, record `FAILED` with the evidence in the message.
5. If the platform state is still unclear, leave the record as `UNKNOWN` and escalate for manual investigation.

Never convert a timeout into a failure by assumption. Never create a replacement investment to “test” the state.

## Monitoring

The investment summary exposes `unknownInvestments` and `unknownInvestmentAmount`. Treat both as unresolved financial exposure until reconciled. The status endpoint accepts `UNKNOWN`; unknown records are excluded from success/failure counters.

All timestamps should be interpreted as instants stored in UTC and displayed in IST.
