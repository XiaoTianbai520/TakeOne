-- Existing sessions and requests never confer permission to start another task.
ALTER TABLE generation_request DROP CONSTRAINT generation_request_state_check;
ALTER TABLE generation_request
    ADD COLUMN plan_approved_at timestamptz,
    ADD COLUMN plan_dependencies text[],
    ADD COLUMN plan_note text,
    ADD CONSTRAINT generation_request_state_check CHECK (state IN
        ('submitting','checking','retryable','accepted','invalidated','expired','waiting')),
    ADD CONSTRAINT confirmed_dependencies CHECK (state <> 'waiting' OR
        (plan_approved_at IS NOT NULL AND batch_id IS NOT NULL AND
         plan_dependencies IS NOT NULL AND cardinality(plan_dependencies) > 0));
CREATE INDEX generation_request_waiting ON generation_request(inspect_at) WHERE state='waiting';
CREATE INDEX generation_request_plans ON generation_request(owner_id,file_id,plan_approved_at DESC)
    WHERE plan_approved_at IS NOT NULL;
