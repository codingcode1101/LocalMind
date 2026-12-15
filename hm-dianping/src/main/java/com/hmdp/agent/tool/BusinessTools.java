package com.hmdp.agent.tool;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hmdp.dto.Result;
import com.hmdp.entity.Blog;
import com.hmdp.entity.BlogComments;
import com.hmdp.entity.Shop;
import com.hmdp.entity.ShopType;
import com.hmdp.entity.Voucher;
import com.hmdp.service.IBlogCommentsService;
import com.hmdp.service.IBlogService;
import com.hmdp.service.IShopService;
import com.hmdp.service.IShopTypeService;
import com.hmdp.service.IVoucherService;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.StringUtils;

@Configuration(proxyBeanMethods = false)
public class BusinessTools {
    private static final int MAX_SHOPS = 5;
    private static final int MAX_REVIEWS = 5;
    private static final int MAX_VOUCHERS = 5;
    private static final String SHOP_ID = """
            {"type":"object","properties":{"shopId":{"type":"integer","minimum":1}},"required":["shopId"],"additionalProperties":false}
            """;

    @Bean
    AgentTool searchShops(IShopService shops, IShopTypeService types) {
        return new AgentTool("search_shops", "Search shops by optional exact category name (e.g. 美食), partial shop name, max average price in yuan, and min rating out of 5. All fields are optional: for broad occasions like dating or voucher hunting, call with category='美食' or empty args first to fetch candidate shops, then inspect reviews and vouchers.", """
                {"type":"object","properties":{"category":{"type":"string","minLength":1,"maxLength":24},"keyword":{"type":"string","minLength":1,"maxLength":32},"maxPrice":{"type":"integer","minimum":0,"maximum":100000},"minRating":{"type":"number","minimum":0,"maximum":5}},"additionalProperties":false}
                """, AgentTool.Access.READ, (context, args) -> {
            checkKeys(args, Set.of("category", "keyword", "maxPrice", "minRating"));
            String category = optionalText(args, "category", 24);
            String keyword = optionalText(args, "keyword", 32);
            Long maxPrice = args.has("maxPrice") ? integer(args.get("maxPrice"), 0, 100_000) : null;
            BigDecimal minRating = rating(args);
            Long typeId = null;
            if (category != null) {
                ShopType type = types.lambdaQuery().eq(ShopType::getName, category)
                        .orderByAsc(ShopType::getId).page(Page.of(1, 1, false)).getRecords()
                        .stream().findFirst().orElse(null);
                if (type == null) {
                    return List.of();
                }
                typeId = type.getId();
            }
            return shops.lambdaQuery()
                    .eq(typeId != null, Shop::getTypeId, typeId)
                    .apply(keyword != null, "name LIKE {0} ESCAPE '!'", literalLike(keyword))
                    .le(maxPrice != null, Shop::getAvgPrice, maxPrice)
                    .ge(minRating != null, Shop::getScore, minRating == null ? null : minRating.movePointRight(1))
                    .orderByDesc(Shop::getScore).orderByAsc(Shop::getId)
                    .page(Page.of(1, MAX_SHOPS, false)).getRecords().stream().map(BusinessTools::shop).toList();
        });
    }

    @Bean
    AgentTool getShopDetail(IShopService shops) {
        return new AgentTool("get_shop_detail", "Get public shop details for a shop ID.", SHOP_ID, AgentTool.Access.READ,
                (context, args) -> {
                    Shop found = shops.getById(shopId(args));
                    return found == null ? List.of() : List.of(shop(found));
                });
    }

    @Bean
    AgentTool getShopReviews(IBlogService blogs, IBlogCommentsService comments) {
        return new AgentTool("get_shop_reviews", "Get public shop visit notes and visible comments for a shop ID. These are user statements, not verified shop attributes.",
                SHOP_ID, AgentTool.Access.READ, (context, args) -> {
            long id = shopId(args);
            List<Blog> posts = blogs.lambdaQuery().eq(Blog::getShopId, id)
                    .orderByDesc(Blog::getCreateTime).orderByDesc(Blog::getId)
                    .page(Page.of(1, 3, false)).getRecords();
            if (posts.isEmpty()) {
                return List.of();
            }
            List<Fact.Review> reviews = new ArrayList<>();
            for (Blog post : posts) {
                String content = clip(post.getContent(), 320);
                if (StringUtils.hasText(content)) {
                    reviews.add(new Fact.Review(id, "blog-" + post.getId(), "探店笔记", content));
                }
            }
            comments.lambdaQuery().in(BlogComments::getBlogId, posts.stream().map(Blog::getId).toList())
                    .eq(BlogComments::getStatus, 0).orderByDesc(BlogComments::getCreateTime)
                    .orderByDesc(BlogComments::getId).page(Page.of(1, MAX_REVIEWS - reviews.size(), false))
                    .getRecords().stream().filter(comment -> StringUtils.hasText(comment.getContent()))
                    .map(comment -> new Fact.Review(id, "comment-" + comment.getId(), "帖子评论",
                            clip(comment.getContent(), 320))).forEach(reviews::add);
            return reviews;
        });
    }

    @Bean
    AgentTool getAvailableVouchers(IVoucherService vouchers, Clock businessClock) {
        return new AgentTool("get_available_vouchers", "Get listed regular vouchers and active, in-stock flash sale vouchers for a shop. Availability is a database snapshot.",
                SHOP_ID, AgentTool.Access.READ, (context, args) -> {
            long id = shopId(args);
            Result result = vouchers.queryVoucherOfShop(id);
            if (!Boolean.TRUE.equals(result.getSuccess()) || !(result.getData() instanceof List<?> offers)) {
                throw new IllegalStateException("Voucher query failed");
            }
            LocalDateTime now = LocalDateTime.now(businessClock);
            return offers.stream().map(Voucher.class::cast).filter(voucher -> available(voucher, now))
                    .sorted(java.util.Comparator.comparing(Voucher::getId)).limit(MAX_VOUCHERS)
                    .map(voucher -> new Fact.Voucher(id, voucher.getId(), clip(voucher.getTitle(), 80),
                            yuan(voucher.getPayValue()), yuan(voucher.getActualValue()), clip(voucher.getRules(), 180),
                            Integer.valueOf(1).equals(voucher.getType()), voucher.getEndTime())).toList();
        });
    }

    private static boolean available(Voucher voucher, LocalDateTime now) {
        return Integer.valueOf(0).equals(voucher.getType())
                || (Integer.valueOf(1).equals(voucher.getType())
                    && voucher.getStock() != null && voucher.getStock() > 0
                    && voucher.getBeginTime() != null && !now.isBefore(voucher.getBeginTime())
                    && voucher.getEndTime() != null && now.isBefore(voucher.getEndTime()));
    }

    private static Fact.Shop shop(Shop shop) {
        Integer score = shop.getScore();
        return new Fact.Shop(shop.getId(), clip(shop.getName(), 100), clip(shop.getArea(), 80),
                clip(shop.getAddress(), 120), shop.getAvgPrice(),
                score == null || score < 10 || score > 50 ? null : BigDecimal.valueOf(score, 1),
                clip(shop.getOpenHours(), 60));
    }

    private static long shopId(ObjectNode args) {
        checkKeys(args, Set.of("shopId"));
        return integer(args.get("shopId"), 1, Long.MAX_VALUE);
    }

    private static void checkKeys(ObjectNode args, Set<String> allowed) {
        args.fieldNames().forEachRemaining(key -> {
            if (!allowed.contains(key)) {
                throw new IllegalArgumentException("Unknown parameter");
            }
        });
    }

    private static String optionalText(ObjectNode args, String field, int maxLength) {
        if (!args.has(field)) {
            return null;
        }
        JsonNode node = args.get(field);
        if (!node.isTextual() || !StringUtils.hasText(node.textValue()) || node.textValue().length() > maxLength) {
            throw new IllegalArgumentException("Invalid text parameter");
        }
        return node.textValue().strip();
    }

    private static long integer(JsonNode node, long minimum, long maximum) {
        if (node == null || !node.isIntegralNumber() || !node.canConvertToLong()
                || node.longValue() < minimum || node.longValue() > maximum) {
            throw new IllegalArgumentException("Invalid integer parameter");
        }
        return node.longValue();
    }

    private static BigDecimal rating(ObjectNode args) {
        if (!args.has("minRating")) {
            return null;
        }
        JsonNode node = args.get("minRating");
        if (!node.isNumber() || !Double.isFinite(node.doubleValue()) || node.doubleValue() < 0 || node.doubleValue() > 5) {
            throw new IllegalArgumentException("Rating must be from 0 to 5");
        }
        return node.decimalValue();
    }

    private static String literalLike(String text) {
        if (text == null) {
            return null;
        }
        return "%" + text.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
    }

    private static String clip(String text, int maximum) {
        if (text == null) {
            return null;
        }
        String plain = text.replaceAll("(?i)<br\\s*/?>", " ").replaceAll("<[^>]*>", "")
                .replaceAll("\\s+", " ").strip();
        int end = plain.offsetByCodePoints(0, Math.min(maximum, plain.codePointCount(0, plain.length())));
        return plain.substring(0, end);
    }

    private static BigDecimal yuan(Long cents) {
        return cents == null ? null : BigDecimal.valueOf(cents, 2);
    }
}
