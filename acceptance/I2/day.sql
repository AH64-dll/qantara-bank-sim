-- A disposable database contains just one run. Derive cash and capital from
-- ledger lines independently of both the worker and the bank's totals API.
WITH entries AS (
 SELECT l.*, g.code, CASE l.side WHEN 'D' THEN l.amount ELSE -l.amount END AS delta
 FROM ledger.line l JOIN ledger.gl_account g ON (g.run,g.id)=(l.run,l.gl)
)
SELECT json_build_object(
 'runId', (SELECT id FROM integration.run),
 'sealedPeriod', (SELECT id FROM ledger.period WHERE state='SEALED'),
 'journalIds', (SELECT json_agg(id ORDER BY id) FROM ledger.journal),
 'cash', (SELECT json_object_agg(cash_unit, net::text) FROM
   (SELECT cash_unit, sum(delta) AS net FROM entries WHERE code='1020' GROUP BY cash_unit) t),
 'positions', (SELECT json_object_agg(a.reference,p.booked::text)
   FROM accounts.position p JOIN accounts.account a ON (a.run,a.id)=(p.run,p.account)),
 'capital', (-sum(delta) FILTER (WHERE code='3010'))::text,
 'totalCash', (sum(delta) FILTER (WHERE code='1020'))::text,
 'grossDebits', (sum(amount) FILTER (WHERE side='D'))::text,
 'grossCredits', (sum(amount) FILTER (WHERE side='C'))::text
) FROM entries;
