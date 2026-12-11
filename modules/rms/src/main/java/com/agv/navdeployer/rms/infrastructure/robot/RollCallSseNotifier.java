package com.agv.navdeployer.rms.infrastructure.robot;

import com.agv.navdeployer.rms.domain.port.RollCallNotifier;
import com.agv.navdeployer.robot.interfaces.SimAgvSsePublisher;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

@Component
public class RollCallSseNotifier implements RollCallNotifier {

    private static final long WINK_DURATION_MS = 5000L;
    private static final String EVENT_NAME = "roll-call";

    private final SimAgvSsePublisher ssePublisher;

    public RollCallSseNotifier(SimAgvSsePublisher ssePublisher) {
        this.ssePublisher = ssePublisher;
    }

    @Override
    public void wink(long receivedAt) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("received_at", receivedAt);
        payload.put("duration_ms", WINK_DURATION_MS);
        ssePublisher.publishEvent(EVENT_NAME, payload);
    }
}
