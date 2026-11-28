-- Education stage is independent of enrollment status. Historical rows remain intact.
ALTER TABLE notice_target DROP CONSTRAINT IF EXISTS notice_audience_kind_check;
ALTER TABLE notice_target ADD CONSTRAINT notice_audience_kind_check
    CHECK (kind IN ('department','grade','enrollment_status','student_level','eligibility'));
ALTER TABLE notice_target ADD CONSTRAINT notice_target_student_level_value_check
    CHECK (kind <> 'student_level' OR value IN ('학부생','대학원생'));
