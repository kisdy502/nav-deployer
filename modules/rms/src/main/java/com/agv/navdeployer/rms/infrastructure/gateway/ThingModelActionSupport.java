package com.agv.navdeployer.rms.infrastructure.gateway;

import com.agv.navdeployer.rms.infrastructure.protocol.dto.command.BodyReply;
import com.agv.navdeployer.rms.infrastructure.protocol.thingmodel.ThingModelErrorCodes;
import com.agv.navdeployer.rms.infrastructure.protocol.thingmodel.ThingModelProtocolException;

import java.util.Map;

final class ThingModelActionSupport {

    private ThingModelActionSupport() {
    }

    static ThingModelProtocolException rejected(String code, String message) {
        return ThingModelProtocolException.rejected(code, message);
    }

    static ThingModelProtocolException failed(String code, String message, Throwable cause) {
        return ThingModelProtocolException.failed(code, message, cause);
    }

    static void requireSuccess(String actionId, BodyReply reply) {
        if (reply.status() == 0) {
            return;
        }
        String message = reply.msg() == null || reply.msg().isBlank()
                ? actionId + " failed: status=" + reply.status() : reply.msg();
        if (reply.status() >= 500) {
            throw ThingModelProtocolException.failed(ThingModelErrorCodes.DEVICE_HANDLER_FAILED, message, null);
        }
        throw ThingModelProtocolException.rejected(reply.status() == 404 ? ThingModelErrorCodes.NOT_FOUND : ThingModelErrorCodes.REQUEST_REJECTED, message);
    }

    static String text(Map<String, Object> input, String key) {
        Object value = input.get(key);
        String text = value == null ? null : String.valueOf(value).trim();
        return text == null || text.isEmpty() ? null : text;
    }

    static double number(Map<String, Object> input, String key) {
        return ((Number) input.get(key)).doubleValue();
    }

    static String truncate(String value, int maxLength) {
        if (value == null) {
            return null;
        }
        return value.length() > maxLength ? value.substring(0, maxLength) : value;
    }
}
