-- Additive migration. Run against the selected LocalMind database.
CREATE TABLE IF NOT EXISTS tb_seckill_order_task (
    order_id BIGINT NOT NULL,
    user_id BIGINT UNSIGNED NOT NULL,
    voucher_id BIGINT UNSIGNED NOT NULL,
    state VARCHAR(16) NOT NULL,
    reason VARCHAR(40) NULL,
    created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (order_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS tb_cache_invalidation_outbox (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    shop_id BIGINT UNSIGNED NOT NULL,
    generation INT UNSIGNED NOT NULL DEFAULT 1,
    publish_state VARCHAR(24) NOT NULL DEFAULT 'PENDING',
    consume_state VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    publish_attempts INT UNSIGNED NOT NULL DEFAULT 0,
    lease_token CHAR(36) NULL,
    next_attempt_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    failure_code VARCHAR(40) NULL,
    created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    KEY ix_cache_outbox_due (consume_state, next_attempt_at, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
