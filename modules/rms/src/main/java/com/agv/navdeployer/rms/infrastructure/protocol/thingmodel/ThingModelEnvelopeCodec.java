package com.agv.navdeployer.rms.infrastructure.protocol.thingmodel;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zioneer.robotmanager.common.thingmodel.message.RobotMessageEnvelope;
import com.zioneer.robotmanager.connectivity.codec.RobotProtocolJsonCodec;
import com.zioneer.robotmanager.connectivity.codec.RobotProtocolObjectMapper;

import java.util.Map;
import java.util.UUID;

public final class ThingModelEnvelopeCodec {

    public static final int STATUS_SUCCESS = 0;
    public static final int STATUS_FAILED = 1;
    public static final int STATUS_REJECTED = 2;

    private static final TypeReference<RobotMessageEnvelope<Object>> ENVELOPE = new TypeReference<>() {
    };

    private final RobotProtocolJsonCodec protocolCodec;
    private final ObjectMapper strictMapper;

    public ThingModelEnvelopeCodec(ObjectMapper template) {
        this.protocolCodec = new RobotProtocolJsonCodec(RobotProtocolObjectMapper.copyOf(template));
        this.strictMapper = template.copy()
                .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true)
                .configure(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION, true);
    }

    public String newMessageId() {
        return UUID.randomUUID().toString();
    }

    public String encode(Object value) {
        return new String(protocolCodec.encode(value), java.nio.charset.StandardCharsets.UTF_8);
    }

    public RobotMessageEnvelope<Object> decodeEnvelope(String json) {
        try {
            RobotMessageEnvelope<Object> envelope = strictMapper.readValue(json, ENVELOPE);
            if (envelope == null) {
                throw ThingModelProtocolException.rejected(ThingModelErrorCodes.PAYLOAD_INVALID, "envelope must be a JSON object");
            }
            return envelope;
        } catch (ThingModelProtocolException exception) {
            throw exception;
        } catch (Exception exception) {
            throw ThingModelProtocolException.rejected(ThingModelErrorCodes.PAYLOAD_INVALID,
                    "malformed envelope json: " + exception.getMessage());
        }
    }

    public RobotMessageEnvelope<Object> decodeRequest(String json) {
        RobotMessageEnvelope<Object> envelope = decodeEnvelope(json);
        if (envelope.getMessageId() == null || envelope.getMessageId().isBlank()) {
            throw ThingModelProtocolException.rejected(ThingModelErrorCodes.MESSAGE_ID_REQUIRED, "message_id must not be blank");
        }
        if (envelope.getTimestamp() <= 0) {
            throw ThingModelProtocolException.rejected(ThingModelErrorCodes.MESSAGE_TIMESTAMP_INVALID, "timestamp must be greater than 0");
        }
        if (envelope.getPayload() == null) {
            throw ThingModelProtocolException.rejected(ThingModelErrorCodes.PAYLOAD_REQUIRED, "payload must not be null");
        }
        return envelope;
    }

    public RobotMessageEnvelope<Object> decodeReply(String json, String correlationId) {
        RobotMessageEnvelope<Object> envelope = decodeEnvelope(json);
        if (!correlationId.equals(envelope.getCorrelationId())) {
            throw ThingModelProtocolException.rejected(ThingModelErrorCodes.REPLY_CORRELATION_INVALID,
                    "reply correlation_id does not match request message_id");
        }
        Integer status = envelope.getStatus();
        if (status == null || status < STATUS_SUCCESS || status > STATUS_REJECTED) {
            throw ThingModelProtocolException.rejected(ThingModelErrorCodes.REPLY_STATUS_INVALID, "reply status must be 0, 1 or 2");
        }
        return envelope;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> objectPayload(RobotMessageEnvelope<Object> envelope) {
        if (!(envelope.getPayload() instanceof Map<?, ?>)) {
            throw ThingModelProtocolException.rejected(ThingModelErrorCodes.PAYLOAD_INVALID, "payload must be a JSON object");
        }
        return (Map<String, Object>) envelope.getPayload();
    }

    public String report(String messageId, Object payload) {
        return report(messageId, System.currentTimeMillis(), payload);
    }

    public String report(String messageId, long timestamp, Object payload) {
        return encode(new RobotMessageEnvelope<>(messageId, timestamp, null, null,
                null, null, null, payload));
    }

    public String request(String messageId, Object payload, Long ttlMs) {
        return encode(new RobotMessageEnvelope<>(messageId, System.currentTimeMillis(), ttlMs, null,
                null, null, null, payload));
    }

    public String successReply(String correlationId, Object payload) {
        return encode(new RobotMessageEnvelope<>(newMessageId(), System.currentTimeMillis(), null, correlationId,
                STATUS_SUCCESS, null, null, payload));
    }

    public String errorReply(String correlationId, int status, String errorCode, String errorMessage) {
        return encode(new RobotMessageEnvelope<>(newMessageId(), System.currentTimeMillis(), null, correlationId,
                status, errorCode, errorMessage, Map.of()));
    }

    public <T> T convert(Object value, Class<T> type) {
        return strictMapper.convertValue(value, type);
    }
}
