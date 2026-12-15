package com.hmdp.messaging.cache;

public record CacheInvalidationEvent(long eventId, long shopId, int generation) {
    public CacheInvalidationEvent {
        if (eventId <= 0 || shopId <= 0 || generation <= 0) {
            throw new IllegalArgumentException("Invalid cache event");
        }
    }
}
