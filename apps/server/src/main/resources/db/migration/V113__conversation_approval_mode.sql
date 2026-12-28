ALTER TABLE agent_session ADD COLUMN approval_mode text NOT NULL DEFAULT 'required'
    CHECK (approval_mode IN ('required', 'autonomous'));
