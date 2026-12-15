package com.hmdp.agent.runtime;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmdp.agent.tool.Fact;
import com.hmdp.agent.tool.ToolExecutor.Observation;
import com.hmdp.agent.tool.ToolExecutor.Status;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Component;

@Component
public class GroundedReply {
    private static final int MAX_SHOPS = 5;
    private static final int MAX_QUOTE_LENGTH = 100;
    private final ObjectMapper json;

    public GroundedReply(ObjectMapper json) {
        this.json = json;
    }

    public record Answer(String text, List<Fact> facts, boolean invalidPlan) {}

    public Answer render(String plan, List<Observation> observations) {
        List<Fact> facts = observations.stream().flatMap(result -> result.facts().stream()).distinct().toList();
        JsonNode proposal = parse(plan);
        Set<Long> available = new LinkedHashSet<>();
        facts.forEach(fact -> available.add(fact.shopId()));
        Set<Long> selected = new LinkedHashSet<>();
        boolean badPlan = proposal == null;
        if (proposal != null) {
            for (JsonNode id : proposal.path("shopIds")) {
                if (id.isIntegralNumber() && id.canConvertToLong() && available.contains(id.longValue())) {
                    selected.add(id.longValue());
                } else {
                    badPlan = true;
                }
            }
        }
        if (selected.isEmpty()) {
            selected.addAll(available);
        }
        List<Long> shops = selected.stream().limit(MAX_SHOPS).toList();
        if (shops.isEmpty()) {
            return new Answer(noEvidence(observations), List.of(), badPlan);
        }
        List<String> lines = new ArrayList<>();
        List<Fact> shown = new ArrayList<>();
        for (long shopId : shops) {
            Fact.Shop shop = facts.stream().filter(Fact.Shop.class::isInstance).map(Fact.Shop.class::cast)
                    .filter(fact -> fact.shopId() == shopId).findFirst().orElse(null);
            if (shop == null) {
                lines.add("商铺 #" + shopId);
            } else {
                lines.add(describe(shop));
                shown.add(shop);
            }
            List<Fact.Voucher> vouchers = facts.stream().filter(Fact.Voucher.class::isInstance)
                    .map(Fact.Voucher.class::cast).filter(fact -> fact.shopId() == shopId).toList();
            for (Fact.Voucher voucher : vouchers) {
                lines.add(describe(voucher));
                shown.add(voucher);
            }
            if (vouchers.isEmpty() && empty(observations, "get_available_vouchers", shopId)) {
                lines.add("当前数据中没有查询到可用优惠券。");
            }
            List<Fact.Review> reviews = facts.stream().filter(Fact.Review.class::isInstance)
                    .map(Fact.Review.class::cast).filter(fact -> fact.shopId() == shopId).toList();
            shown.addAll(reviews);
            int quoted = 0;
            Set<String> usedQuotes = new LinkedHashSet<>();
            if (proposal != null) {
                for (JsonNode quote : proposal.path("quotes")) {
                    if (!quote.path("shopId").isIntegralNumber() || !quote.path("shopId").canConvertToLong()
                            || quote.path("shopId").longValue() != shopId) {
                        continue;
                    }
                    String excerpt = quote.path("quote").asText();
                    String reviewId = quote.path("reviewId").asText();
                    String aspect = label(quote.path("aspect").asText());
                    Fact.Review source = reviews.stream().filter(review -> review.reviewId().equals(reviewId)
                            && review.text().contains(excerpt)).findFirst().orElse(null);
                    if (excerpt.isBlank() || excerpt.codePointCount(0, excerpt.length()) > MAX_QUOTE_LENGTH
                            || source == null || aspect == null) {
                        badPlan = true;
                    } else if (quoted < 3 && usedQuotes.add(excerpt)) {
                        lines.add(aspect + "（" + source.source() + "）：“" + excerpt + "”");
                        quoted++;
                    }
                }
            }
            if (quoted == 0 && !reviews.isEmpty()) {
                Fact.Review first = reviews.get(0);
                String text = first.text();
                int end = text.offsetByCodePoints(0, Math.min(MAX_QUOTE_LENGTH, text.codePointCount(0, text.length())));
                lines.add(first.source() + "摘录：“" + text.substring(0, end) + "”");
            } else if (reviews.isEmpty() && empty(observations, "get_shop_reviews", shopId)) {
                lines.add("当前数据中没有查询到可引用的探店内容或评论。");
            }
        }
        return new Answer(String.join("\n", lines), List.copyOf(shown), badPlan);
    }

    private JsonNode parse(String plan) {
        if (plan == null || plan.length() > 5000) {
            return null;
        }
        try {
            JsonNode parsed = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(plan);
            return parsed != null && parsed.isObject() && parsed.path("shopIds").isArray()
                    && parsed.path("quotes").isArray() ? parsed : null;
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    private static boolean empty(List<Observation> observations, String tool, long id) {
        return observations.stream().anyMatch(result -> tool.equals(result.name()) && result.shopId() != null
                && result.shopId() == id && result.status() == Status.EMPTY);
    }

    private static String noEvidence(List<Observation> observations) {
        if (observations.isEmpty()) {
            return "请提供要查询的商铺名称、类别或消费预算。本服务支持查询商铺、探店内容和可用优惠券。";
        }
        if (observations.stream().anyMatch(result -> result.status() == Status.EMPTY)) {
            return "当前数据中没有查询到符合条件的结果。";
        }
        return "本次查询未取得有效数据。";
    }

    private static String describe(Fact.Shop shop) {
        List<String> fields = new ArrayList<>();
        fields.add(shop.name() + "（商铺 #" + shop.shopId() + "）");
        if (shop.averagePriceYuan() != null) {
            fields.add("人均 ¥" + shop.averagePriceYuan());
        }
        if (shop.rating() != null) {
            fields.add("评分 " + shop.rating().toPlainString() + "/5");
        }
        if (shop.address() != null && !shop.address().isBlank()) {
            fields.add(shop.address());
        }
        if (shop.hours() != null && !shop.hours().isBlank()) {
            fields.add("营业时间 " + shop.hours());
        }
        return String.join(" · ", fields);
    }

    private static String describe(Fact.Voucher voucher) {
        String text = (voucher.seckill() ? "秒杀券 " : "普通券 ") + voucher.title() + "（券 #" + voucher.voucherId() + "）";
        if (voucher.payYuan() != null && voucher.valueYuan() != null) {
            text += " · 支付 ¥" + voucher.payYuan().toPlainString() + "，抵扣 ¥" + voucher.valueYuan().toPlainString();
        }
        if (voucher.endsAt() != null) {
            text += " · 截止 " + voucher.endsAt().toString().replace('T', ' ');
        }
        if (voucher.rules() != null && !voucher.rules().isBlank()) {
            text += " · 规则 " + voucher.rules();
        }
        return text;
    }

    private static String label(String aspect) {
        return switch (aspect) {
            case "POSITIVE" -> "正向反馈";
            case "NEGATIVE" -> "负向反馈";
            case "SCENE" -> "场景线索";
            default -> null;
        };
    }
}
