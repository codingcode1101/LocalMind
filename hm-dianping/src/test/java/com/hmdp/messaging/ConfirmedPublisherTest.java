package com.hmdp.messaging;

import com.hmdp.messaging.ConfirmedPublisher.Publication;
import com.hmdp.messaging.ConfirmedPublisher.State;
import com.hmdp.messaging.order.OrderTiming;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessagePostProcessor;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.connection.CorrelationData.Confirm;
import org.springframework.amqp.rabbit.core.RabbitOperations.OperationsCallback;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ConfirmedPublisherTest {
    @Test
    void missingConfirmationIsReportedAsUnknownDelivery() {
        RabbitTemplate silentBroker = mock(RabbitTemplate.class);
        var publisher = new ConfirmedPublisher(silentBroker, new OrderTiming(false));

        assertThat(publisher.send("orders", "order.seckill", "order:1", "fixture"))
                .isEqualTo(State.CONFIRM_TIMEOUT);
    }

    @Test
    void submitsEntireBatchBeforeWaitingAndRetainsIndividualResults() {
        RabbitTemplate rabbit = mock(RabbitTemplate.class);
        when(rabbit.invoke(any(OperationsCallback.class))).thenAnswer(invocation -> {
            OperationsCallback<?> operation = invocation.getArgument(0);
            return operation.doInRabbit(rabbit);
        });
        List<CorrelationData> captured = new ArrayList<>();
        doAnswer(invocation -> {
            captured.add(invocation.getArgument(4));
            if (captured.size() == 4) {
                captured.get(2).getFuture().complete(new Confirm(false, "fixture nack"));
                captured.get(1).setReturned(new ReturnedMessage(new Message(new byte[0]), 312, "NO_ROUTE", "orders", "other"));
                captured.get(1).getFuture().complete(new Confirm(true, null));
                captured.get(0).getFuture().complete(new Confirm(true, null));
            }
            return null;
        }).when(rabbit).convertAndSend(anyString(), anyString(), any(), any(MessagePostProcessor.class),
                any(CorrelationData.class));

        var publisher = new ConfirmedPublisher(rabbit, new OrderTiming(false));
        var states = publisher.sendBatch("orders", List.of(
                new Publication("order.seckill", "first", "fixture"),
                new Publication("other", "second", "fixture"),
                new Publication("order.seckill", "third", "fixture"),
                new Publication("order.seckill", "silent", "fixture")));

        assertThat(states).containsExactly(State.CONFIRMED, State.UNROUTABLE, State.BROKER_NACK, State.CONFIRM_TIMEOUT);
        assertThat(captured).extracting(CorrelationData::getId).doesNotHaveDuplicates();
        assertThat(captured.get(3).getFuture().complete(new Confirm(true, null))).isTrue();
        assertThat(states.get(3)).isEqualTo(State.CONFIRM_TIMEOUT);
    }
}
