package com.hmdp.messaging.order;

public record OrderStatus(String orderId, OrderJournal.State state, String publishState, String reason) {}
