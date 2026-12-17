-- Run in the selected invite database, after 005 and before enabling invite.display.enabled.
ALTER TABLE invite_outbox
  MODIFY COLUMN aggregate_id BIGINT NULL,
  ADD CONSTRAINT ck_outbox_claim_aggregate CHECK (
    (event_type = 'DISPLAY_CACHE_INVALIDATE' AND aggregate_id IS NULL)
    OR (event_type <> 'DISPLAY_CACHE_INVALIDATE' AND aggregate_id IS NOT NULL)
  );
