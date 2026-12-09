-- Risk Appetite candidates (change risk-appetite-rm-confirmation, design.md decision 1): an early risk or blocker the
-- assignee raised, a POC / spike / R&D issue, or a merged core refactor / performance PR is saved as a pending
-- extra-mile item of kind "risk" for the manager to confirm or reject. Its signal says which of the three it is; the
-- three Risk Appetite culture parameters count confirmed items of their own signal. Additive: a nullable column and
-- wider checks, so earlier rows are untouched.
-- Numbered V288, below already-applied versions: the work range V200–V399 has no free number above V388, and the
-- migration runner applies a lower pending version out of order (with a warning).

ALTER TABLE extra_items DROP CONSTRAINT extra_items_kind_check;

ALTER TABLE extra_items ADD CONSTRAINT extra_items_kind_check
    CHECK (kind IN ('midsprint', 'incident', 'takeover', 'help', 'untracked', 'reviews',
                    'support', 'proactivefix', 'visit', 'risk'));  -- keys of the "pts" rule

ALTER TABLE extra_items ADD COLUMN signal text
    CHECK (signal IN ('blocker', 'poc', 'refactor'));

ALTER TABLE extra_items ADD CONSTRAINT extra_items_risk_signal_check
    CHECK ((kind = 'risk') = (signal IS NOT NULL));
