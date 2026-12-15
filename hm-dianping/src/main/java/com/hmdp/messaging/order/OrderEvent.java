package com.hmdp.messaging.order;

public record OrderEvent(long orderId, long userId, long voucherId) {
    public OrderEvent {
        if (orderId <= 0 || userId <= 0 || voucherId <= 0) {
            throw new IllegalArgumentException("Invalid order event identifiers");
        }
    }
}
