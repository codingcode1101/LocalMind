package com.hmdp.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmdp.dto.Result;
import com.hmdp.entity.SeckillVoucher;
import com.hmdp.entity.VoucherOrder;
import com.hmdp.mapper.VoucherOrderMapper;
import com.hmdp.messaging.order.OrderEvent;
import com.hmdp.messaging.order.OrderJournal;
import com.hmdp.messaging.order.OrderReservationStore;
import com.hmdp.messaging.order.OrderStatus;
import com.hmdp.service.ISeckillVoucherService;
import com.hmdp.service.IVoucherOrderService;
import com.hmdp.utils.RedisIdWorker;
import com.hmdp.utils.UserHolder;
import java.time.Clock;
import java.time.LocalDateTime;
import org.springframework.stereotype.Service;

@Service
public class VoucherOrderServiceImpl extends ServiceImpl<VoucherOrderMapper, VoucherOrder> implements IVoucherOrderService {
    private final ISeckillVoucherService stock;
    private final RedisIdWorker ids;
    private final OrderReservationStore reservations;
    private final OrderJournal journal;
    private final Clock clock;

    public VoucherOrderServiceImpl(ISeckillVoucherService stock, RedisIdWorker ids,
                                   OrderReservationStore reservations, OrderJournal journal, Clock clock) {
        this.stock = stock;
        this.ids = ids;
        this.reservations = reservations;
        this.journal = journal;
        this.clock = clock;
    }

    @Override
    public Result seckillVoucher(Long voucherId) {
        var user = UserHolder.getUser();
        if (user == null || user.getId() == null) {
            return Result.fail("请先登录");
        }
        SeckillVoucher voucher = stock.getById(voucherId);
        LocalDateTime now = LocalDateTime.now(clock);
        if (voucher == null || voucher.getBeginTime() == null || voucher.getEndTime() == null
                || now.isBefore(voucher.getBeginTime()) || !now.isBefore(voucher.getEndTime())) {
            return Result.fail("秒杀活动当前不可用");
        }
        long orderId = ids.nextId("order");
        return switch (reservations.reserve(new OrderEvent(orderId, user.getId(), voucherId))) {
            case ACCEPTED -> Result.ok(orderId);
            case OUT_OF_STOCK -> Result.fail("库存不足");
            case DUPLICATE -> Result.fail("不能重复下单");
            case UNAVAILABLE -> Result.fail("下单服务暂不可用");
        };
    }

    @Override
    public OrderStatus orderStatus(long orderId) {
        var user = UserHolder.getUser();
        if (user == null || user.getId() == null || orderId <= 0) {
            return null;
        }
        long userId = user.getId();
        String id = Long.toString(orderId);
        var entry = journal.find(orderId);
        if (entry != null) {
            return entry.event().userId() == userId
                    ? new OrderStatus(id, entry.state(), null, entry.reason()) : null;
        }
        var reservation = reservations.find(orderId);
        if (reservation != null) {
            return reservation.event().userId() == userId
                    ? new OrderStatus(id, OrderJournal.State.valueOf(reservation.state()), reservation.publishState(), null)
                    : null;
        }
        VoucherOrder legacy = getById(orderId);
        return legacy != null && legacy.getUserId() == userId
                ? new OrderStatus(id, OrderJournal.State.SUCCESS, null, null) : null;
    }
}
