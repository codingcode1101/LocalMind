-- Scoped to a freshly initialized, dedicated benchmark instance.
GRANT SELECT ON performance_schema.events_statements_history_long TO 'localmind'@'%';
GRANT SELECT ON performance_schema.events_stages_history_long TO 'localmind'@'%';
GRANT SELECT ON performance_schema.events_waits_history_long TO 'localmind'@'%';
GRANT SELECT ON performance_schema.setup_instruments TO 'localmind'@'%';
GRANT SELECT ON performance_schema.setup_consumers TO 'localmind'@'%';
GRANT SELECT (THREAD_ID, NAME) ON performance_schema.threads TO 'localmind'@'%';
