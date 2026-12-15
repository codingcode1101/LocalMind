WITH candidates AS (
    SELECT THREAD_ID, EVENT_ID, TIMER_START, TIMER_END, ROWS_AFFECTED, SQL_TEXT,
           CASE
               WHEN EVENT_NAME = 'statement/sql/commit' THEN 'COMMIT'
               WHEN EVENT_NAME = 'statement/sql/rollback' THEN 'ROLLBACK'
               WHEN REGEXP_LIKE(SQL_TEXT, '^INSERT[[:space:]]+INTO[[:space:]]+tb_voucher_order[[:space:](]', 'i')
                   THEN 'ORDER_INSERT'
               WHEN REGEXP_LIKE(SQL_TEXT, '^UPDATE[[:space:]]+tb_seckill_voucher[[:space:]]+SET[[:space:]]+stock', 'i')
                   THEN 'STOCK'
               WHEN REGEXP_LIKE(SQL_TEXT, '^UPDATE[[:space:]]+tb_seckill_order_task[[:space:]]+SET[[:space:]]+state', 'i')
                   AND SQL_TEXT LIKE '%SUCCESS%' THEN 'DECISION'
           END AS operation
    FROM performance_schema.events_statements_history_long
    WHERE CURRENT_SCHEMA = DATABASE() AND MYSQL_ERRNO = 0 AND TIMER_END IS NOT NULL
      AND EVENT_NAME IN ('statement/sql/commit', 'statement/sql/rollback', 'statement/sql/insert', 'statement/sql/update')
)
SELECT THREAD_ID, EVENT_ID, TIMER_START, TIMER_END, operation, ROWS_AFFECTED,
       CASE WHEN operation IN ('ORDER_INSERT', 'DECISION') THEN REGEXP_SUBSTR(SQL_TEXT, '[0-9]{15,}') END,
       CASE WHEN operation = 'STOCK' THEN REGEXP_SUBSTR(
           REGEXP_SUBSTR(SQL_TEXT, 'voucher_id[[:space:]]*=[[:space:]]*[0-9]+'), '[0-9]+') END
FROM candidates
WHERE operation IS NOT NULL
ORDER BY THREAD_ID, EVENT_ID
