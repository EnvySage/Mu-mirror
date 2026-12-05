DO $$
BEGIN
  IF NOT EXISTS (
    SELECT 1 FROM pg_attribute
    WHERE attrelid = 'vault_items'::regclass AND attname = 'payment_receipt' AND NOT attisdropped
  ) THEN
    ALTER TABLE vault_items ADD COLUMN payment_receipt BOOLEAN NOT NULL DEFAULT FALSE;

    -- Backfill once so a later release cannot override the owner's classification.
    UPDATE vault_items AS item
    SET payment_receipt = TRUE
    WHERE item.deleted_at IS NULL
      AND item.mime LIKE 'image/%'
      AND (item.description = '对话支付截图' OR EXISTS (
        SELECT 1 FROM ledger_flows AS flow
        WHERE flow.evidence_id = item.id AND flow.user_id = item.user_id
      ));
  END IF;
END
$$;
