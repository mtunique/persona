ALTER TABLE todos ADD COLUMN IF NOT EXISTS depth text NOT NULL DEFAULT ''
    CHECK (depth IN ('', 'quick', 'deep'));
