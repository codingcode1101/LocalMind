package com.hmdp.messaging;

import com.hmdp.messaging.order.OrderTiming;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpConnectException;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitOperations;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;

@Component
public class ConfirmedPublisher {
    private static final Logger LOG = LoggerFactory.getLogger(ConfirmedPublisher.class);
    private static final Duration CONFIRM_TIMEOUT = Duration.ofSeconds(2);

    public enum State {
        PENDING, SENDING, CONFIRMED, NOT_SENT, CONFIRM_TIMEOUT, UNROUTABLE, BROKER_NACK, SEND_UNKNOWN
    }

    public record Publication(String routingKey, String eventId, Object event) {}
    private record Observation(State state, long observedAtMs, long elapsedUs, long observedNs, String timingAttempt) {}

    private final RabbitTemplate rabbit;

    private final OrderTiming timing;

    public ConfirmedPublisher(RabbitTemplate rabbit, OrderTiming timing) {
        this.rabbit = rabbit;
        this.timing = timing;
    }

    public State send(String exchange, String routingKey, String eventId, Object event) {
        var publication = new Publication(routingKey, eventId, event);
        return report(exchange, publication, await(submit(rabbit, exchange, publication)));
    }

    public List<State> sendBatch(String exchange, List<Publication> batch) {
        if (batch.isEmpty()) {
            return List.of();
        }
        List<CompletableFuture<Observation>> pending = new ArrayList<>(batch.size());
        List<Observation> resolved = new ArrayList<>(batch.size());
        try {
            rabbit.invoke(operations -> {
                for (Publication publication : batch) {
                    if (Thread.currentThread().isInterrupted()) {
                        break;
                    }
                    var attempt = submit(operations, exchange, publication);
                    pending.add(attempt);
                    Observation completed = attempt.getNow(null);
                    if (completed != null && (completed.state() == State.NOT_SENT
                            || completed.state() == State.SEND_UNKNOWN)) {
                        break;
                    }
                }
                // Keep the scoped channel open while its correlated confirms are outstanding.
                pending.forEach(attempt -> resolved.add(await(attempt)));
                return null;
            });
        } catch (AmqpException e) {
            // Connecting can fail before any message is attempted. Closing a channel can leave sends ambiguous.
            for (int index = resolved.size(); index < pending.size(); index++) {
                resolved.add(pending.get(index).getNow(observe(State.SEND_UNKNOWN, 0)));
            }
        }
        List<State> states = new ArrayList<>(batch.size());
        for (int index = 0; index < batch.size(); index++) {
            Observation outcome = index < resolved.size() ? resolved.get(index) : observe(State.NOT_SENT, 0);
            states.add(report(exchange, batch.get(index), outcome));
        }
        return states;
    }

    private CompletableFuture<Observation> submit(RabbitOperations operations, String exchange,
                                                           Publication publication) {
        long started = System.nanoTime();
        CorrelationData attempt = new CorrelationData(UUID.randomUUID().toString());
        String timingAttempt = timing.tagPublication(exchange, publication.routingKey(), attempt.getId());
        try {
            operations.convertAndSend(exchange, publication.routingKey(), publication.event(), message -> {
                message.getMessageProperties().setMessageId(publication.eventId());
                message.getMessageProperties().setDeliveryMode(MessageDeliveryMode.PERSISTENT);
                timing.writeAttempt(message.getMessageProperties(), timingAttempt);
                return message;
            }, attempt);
        } catch (AmqpConnectException e) {
            return CompletableFuture.completedFuture(observe(State.NOT_SENT, started));
        } catch (AmqpException e) {
            return CompletableFuture.completedFuture(observe(State.SEND_UNKNOWN, started));
        }
        // Time out a derived future per publication. RabbitTemplate still owns the original confirm future.
        return attempt.getFuture().thenApply(confirmation -> {
                    State state = attempt.getReturned() != null ? State.UNROUTABLE
                            : confirmation.isAck() ? State.CONFIRMED : State.BROKER_NACK;
                    return observe(state, started, timingAttempt);
                }).orTimeout(CONFIRM_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)
                .exceptionally(error -> observe(error instanceof TimeoutException
                        ? State.CONFIRM_TIMEOUT : State.SEND_UNKNOWN, started));
    }

    private static Observation await(CompletableFuture<Observation> result) {
        try {
            return result.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return observe(State.SEND_UNKNOWN, 0);
        } catch (ExecutionException e) {
            return observe(State.SEND_UNKNOWN, 0);
        }
    }

    private static Observation observe(State state, long started) {
        return observe(state, started, null);
    }

    private static Observation observe(State state, long started, String timingAttempt) {
        long observed = System.nanoTime();
        return new Observation(state, System.currentTimeMillis(), started == 0 ? -1 : (observed - started) / 1_000,
                observed, timingAttempt);
    }

    private static State report(String exchange, Publication publication, Observation outcome) {
        var log = LOG.atLevel(outcome.state() == State.CONFIRMED ? org.slf4j.event.Level.INFO : org.slf4j.event.Level.WARN)
                .addKeyValue("eventId", publication.eventId()).addKeyValue("exchange", exchange)
                .addKeyValue("routingKey", publication.routingKey()).addKeyValue("state", outcome.state())
                .addKeyValue("outcomeAtMs", outcome.observedAtMs()).addKeyValue("publishElapsedUs", outcome.elapsedUs());
        if (outcome.timingAttempt() != null) {
            log.addKeyValue("timingAttempt", outcome.timingAttempt()).addKeyValue("confirmNs", outcome.observedNs());
        }
        log.log("rabbit_publish");
        return outcome.state();
    }
}
