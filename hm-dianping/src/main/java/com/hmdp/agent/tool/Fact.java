package com.hmdp.agent.tool;

import java.math.BigDecimal;
import java.time.LocalDateTime;

public sealed interface Fact {
    @com.fasterxml.jackson.annotation.JsonProperty("kind")
    String kind();
    long shopId();

    record Shop(long shopId, String name, String area, String address, Long averagePriceYuan,
                BigDecimal rating, String hours) implements Fact {
        @Override public String kind() { return "shop"; }
    }

    record Review(long shopId, String reviewId, String source, String text) implements Fact {
        @Override public String kind() { return "review"; }
    }

    record Voucher(long shopId, long voucherId, String title, BigDecimal payYuan,
                   BigDecimal valueYuan, String rules, boolean seckill, LocalDateTime endsAt) implements Fact {
        @Override public String kind() { return "voucher"; }
    }
}
