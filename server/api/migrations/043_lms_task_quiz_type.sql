ALTER TABLE lms_tasks
    DROP CONSTRAINT lms_tasks_task_type_check,
    ADD CONSTRAINT lms_tasks_task_type_check CHECK (task_type IN ('lecture', 'assignment', 'notice', 'quiz'));
