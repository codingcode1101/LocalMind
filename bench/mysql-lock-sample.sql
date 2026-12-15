SELECT CAST(UNIX_TIMESTAMP(NOW(6)) * 1000000 AS UNSIGNED),
       waits.waiting_trx, waits.blocking_trx, waits.object_name,
       waits.index_name, waits.lock_type, waits.lock_data,
       waits.requested_mode, waits.blocking_mode, waits.blocking_status
FROM (SELECT 1) AS heartbeat
LEFT JOIN (
    SELECT w.REQUESTING_ENGINE_TRANSACTION_ID AS waiting_trx,
           w.BLOCKING_ENGINE_TRANSACTION_ID AS blocking_trx,
           r.OBJECT_NAME AS object_name, r.INDEX_NAME AS index_name,
           r.LOCK_TYPE AS lock_type, r.LOCK_DATA AS lock_data,
           r.LOCK_MODE AS requested_mode,
           b.LOCK_MODE AS blocking_mode, b.LOCK_STATUS AS blocking_status
    FROM performance_schema.data_lock_waits w
    JOIN performance_schema.data_locks r
      ON r.ENGINE = w.ENGINE AND r.ENGINE_LOCK_ID = w.REQUESTING_ENGINE_LOCK_ID
    LEFT JOIN performance_schema.data_locks b
      ON b.ENGINE = w.ENGINE AND b.ENGINE_LOCK_ID = w.BLOCKING_ENGINE_LOCK_ID
    WHERE r.OBJECT_SCHEMA = 'localmind'
) AS waits ON TRUE
