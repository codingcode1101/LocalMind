-- Applies only during initialization of a dedicated benchmark database.
GRANT SELECT ON performance_schema.data_locks TO 'localmind'@'%';
GRANT SELECT ON performance_schema.data_lock_waits TO 'localmind'@'%';
