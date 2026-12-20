-- Reserve approved loan amounts at evaluation time so concurrent sessions cannot
-- spend the same portfolio capacity before the browser submits the investment.
ALTER TABLE loan_approval
    ADD COLUMN reserved_amount DECIMAL(12,2) NOT NULL DEFAULT 0.00;

-- Reconstruct reservations for approved loans that have not been marked invested.
UPDATE loan_approval a
JOIN (
    SELECT s.lender_id, e.loan_id, COALESCE(MAX(e.investment_amount), 0.00) AS reserved_amount
    FROM borrower_evaluation e
    JOIN lending_session s ON s.session_id = e.session_id
    WHERE e.decision = 'INVEST'
    GROUP BY s.lender_id, e.loan_id
) approved
  ON approved.lender_id = a.lender_id
 AND approved.loan_id = a.loan_id
SET a.reserved_amount = approved.reserved_amount
WHERE a.invested_at IS NULL;

-- Existing unresolved investment rows are also reservations, even if their
-- historical evaluation row was not retained.
UPDATE loan_approval a
JOIN investment i
  ON i.lender_id = a.lender_id
 AND i.loan_id = a.loan_id
 AND i.session_id = a.session_id
SET a.reserved_amount = GREATEST(a.reserved_amount, i.requested_amount)
WHERE a.invested_at IS NULL
  AND i.status IN ('INITIATED', 'UNKNOWN');


-- Release legacy reservations for outcomes already known to have failed or been cancelled.
UPDATE loan_approval a
JOIN investment i
  ON i.lender_id = a.lender_id
 AND i.loan_id = a.loan_id
 AND i.session_id = a.session_id
SET a.reserved_amount = 0.00
WHERE a.invested_at IS NULL
  AND i.status IN ('FAILED', 'CANCELLED', 'REJECTED');
