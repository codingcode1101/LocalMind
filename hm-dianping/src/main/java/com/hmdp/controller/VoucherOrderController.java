package com.hmdp.controller;

import com.hmdp.dto.Result;
import com.hmdp.service.IVoucherOrderService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/voucher-order")
public class VoucherOrderController {
    private final IVoucherOrderService orders;

    public VoucherOrderController(IVoucherOrderService orders) {
        this.orders = orders;
    }

    @PostMapping("/seckill/{id}")
    public Result seckillVoucher(@PathVariable("id") Long voucherId) {
        return orders.seckillVoucher(voucherId);
    }

    @GetMapping("/{id}/status")
    public ResponseEntity<Result> status(@PathVariable("id") long orderId) {
        var status = orders.orderStatus(orderId);
        return status == null ? ResponseEntity.status(404).body(Result.fail("订单不存在"))
                : ResponseEntity.ok(Result.ok(status));
    }
}
