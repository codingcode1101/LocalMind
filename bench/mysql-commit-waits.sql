SELECT w.THREAD_ID, w.EVENT_ID, w.NESTING_EVENT_ID, w.NESTING_EVENT_TYPE,
       w.TIMER_START, w.TIMER_END, w.EVENT_NAME, w.OPERATION, w.NUMBER_OF_BYTES, t.NAME
FROM performance_schema.events_waits_history_long w
LEFT JOIN performance_schema.threads t ON t.THREAD_ID = w.THREAD_ID
WHERE w.TIMER_END >= /*round_start*/ 0
  AND (w.EVENT_NAME = 'wait/io/file/sql/binlog'
       OR w.EVENT_NAME LIKE 'wait/io/file/innodb/%log%file%'
       OR w.EVENT_NAME LIKE 'wait/synch/%/sql/MYSQL_BIN_LOG%'
       OR w.EVENT_NAME LIKE 'wait/synch/%/innodb/log%')
ORDER BY w.TIMER_START, w.THREAD_ID, w.EVENT_ID
