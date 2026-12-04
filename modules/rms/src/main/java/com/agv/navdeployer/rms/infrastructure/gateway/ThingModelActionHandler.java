package com.agv.navdeployer.rms.infrastructure.gateway;

import java.util.Map;
import java.util.Set;

public interface ThingModelActionHandler {

    Set<String> actionIds();

    default boolean supports(String actionId) {
        return actionIds().contains(actionId);
    }

    Object invoke(String actionId, Map<String, Object> input);
}
