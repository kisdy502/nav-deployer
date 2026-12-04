package com.agv.navdeployer.rms.infrastructure.protocol.thingmodel;

import com.zioneer.robotmanager.common.thingmodel.message.RobotMessageEnvelope;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

public final class ThingModelReplyAwaiter {

    private static final Logger log = LoggerFactory.getLogger(ThingModelReplyAwaiter.class);

    private final Map<String, CompletableFuture<RobotMessageEnvelope<Object>>> pending = new ConcurrentHashMap<>();

    public CompletableFuture<RobotMessageEnvelope<Object>> register(String correlationId) {
        CompletableFuture<RobotMessageEnvelope<Object>> future = new CompletableFuture<>();
        CompletableFuture<RobotMessageEnvelope<Object>> existing = pending.putIfAbsent(correlationId, future);
        return existing != null ? existing : future;
    }

    public void accept(String json, ThingModelEnvelopeCodec codec) {
        RobotMessageEnvelope<Object> envelope;
        try {
            envelope = codec.decodeEnvelope(json);
        } catch (RuntimeException exception) {
            log.warn("thing model ack ignored, undecodable reply: {}", exception.getMessage());
            return;
        }
        CompletableFuture<RobotMessageEnvelope<Object>> future = envelope.getCorrelationId() == null
                ? null : pending.remove(envelope.getCorrelationId());
        if (future == null) {
            // ACK 可能属于已超时放弃的上报；按协议只记录可诊断日志
            log.debug("thing model ack without pending report, correlation_id={}", envelope.getCorrelationId());
            return;
        }
        future.complete(envelope);
    }

    public boolean cancel(String correlationId) {
        CompletableFuture<RobotMessageEnvelope<Object>> future = pending.remove(correlationId);
        if (future != null) {
            future.cancel(false);
        }
        return future != null;
    }

    public int pendingCount() {
        return pending.size();
    }
}
