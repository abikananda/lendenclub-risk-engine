# Investment reconciliation API

The risk engine exposes a paginated queue of unresolved platform investment outcomes:

`GET /api/investment/unresolved?page=0&size=20`

The queue includes `INITIATED` and `UNKNOWN` records, newest first. These states represent reserved portfolio capacity and must be investigated before the same loan is submitted again.

After checking LenDenClub's actual transaction history, reconcile the original record through `POST /api/investment/status` using the same session, loan ID, and amount, with a verified terminal status. A confirmed platform investment becomes `SUCCESS`; a definitively absent investment can become `FAILED`; unresolved evidence must remain `UNKNOWN`.

Do not retry a loan merely because the browser timed out. Use the queue to find the original reservation and preserve the audit history.
