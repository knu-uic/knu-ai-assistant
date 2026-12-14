ALTER TABLE users ADD COLUMN IF NOT EXISTS academic_observed_at JSONB NOT NULL DEFAULT '{}';

CREATE OR REPLACE FUNCTION knu_signal_academic_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'UPDATE' AND
        ROW(NEW.name, NEW.major, NEW.year, NEW.timetable, NEW.grade_distribution_json,
            NEW.cumulative_grades_json, NEW.graduation_credits, NEW.academic_observed_at)
        IS NOT DISTINCT FROM
        ROW(OLD.name, OLD.major, OLD.year, OLD.timetable, OLD.grade_distribution_json,
            OLD.cumulative_grades_json, OLD.graduation_credits, OLD.academic_observed_at)
    THEN
        RETURN NEW;
    END IF;
    PERFORM pg_notify('knu_academic_changes', NEW.student_id::text);
    RETURN NEW;
END;
$$;

DROP TRIGGER IF EXISTS knu_signal_academic_change ON users;
CREATE TRIGGER knu_signal_academic_change
AFTER INSERT OR UPDATE ON users FOR EACH ROW EXECUTE FUNCTION knu_signal_academic_change();
