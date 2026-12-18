-- Apply before upgrading a JDBC execution store with schema initialization disabled.
-- All existing durable goals retain their original host and deadline behavior.
ALTER TABLE ai_specialist_execution ADD COLUMN IF NOT EXISTS external_goal BOOLEAN NOT NULL DEFAULT FALSE;
CREATE INDEX IF NOT EXISTS idx_ai_execution_external_deadline
    ON ai_specialist_execution (external_goal, status, deadline);
