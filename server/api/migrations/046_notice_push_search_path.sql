-- PostgreSQL dump files clear the session search path before inserting rows.
ALTER FUNCTION public.enqueue_notice_push() SET search_path TO pg_catalog, public, pg_temp;
