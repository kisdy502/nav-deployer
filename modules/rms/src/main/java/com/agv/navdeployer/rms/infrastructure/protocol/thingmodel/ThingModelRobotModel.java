package com.agv.navdeployer.rms.infrastructure.protocol.thingmodel;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zioneer.robotmanager.common.thingmodel.model.ActionDefinition;
import com.zioneer.robotmanager.common.thingmodel.model.EventDefinition;
import com.zioneer.robotmanager.common.thingmodel.model.PropertyAccess;
import com.zioneer.robotmanager.common.thingmodel.model.PropertyDefinition;
import com.zioneer.robotmanager.common.thingmodel.model.ThingModel;
import com.zioneer.robotmanager.common.thingmodel.validation.ThingModelValidator;
import com.zioneer.robotmanager.common.thingmodel.validation.ValidationResult;
import com.zioneer.robotmanager.connectivity.codec.RobotProtocolObjectMapper;
import com.zioneer.robotmanager.connectivity.codec.ThingModelJsonCodec;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.ResourcePatternResolver;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class ThingModelRobotModel {

    private final ThingModel model;
    private final Map<String, PropertyDefinition> properties;
    private final Map<String, EventDefinition> events;
    private final Map<String, ActionDefinition> actions;

    private ThingModelRobotModel(ThingModel model) {
        this.model = model;
        this.properties = index(model.getProperties(), PropertyDefinition::getId);
        this.events = index(model.getEvents(), EventDefinition::getId);
        this.actions = index(model.getActions(), ActionDefinition::getId);
    }

    public static ThingModelRobotModel load(ResourcePatternResolver resolver, String location, ObjectMapper template) {
        Resource resource;
        try {
            Resource[] resources = resolver.getResources(location);
            if (resources.length == 0) {
                throw new IllegalStateException("thing model resource not found: " + location);
            }
            resource = resources[0];
        } catch (IOException exception) {
            throw new IllegalStateException("thing model resource not readable: " + location, exception);
        }
        String json;
        try {
            json = new String(resource.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException exception) {
            throw new IllegalStateException("thing model resource not readable: " + location, exception);
        }
        ThingModel parsed = new ThingModelJsonCodec(RobotProtocolObjectMapper.copyOf(template)).decode(json);
        ValidationResult validation = ThingModelValidator.validate(parsed);
        if (!validation.isValid()) {
            StringBuilder issues = new StringBuilder();
            validation.getIssues().forEach(issue ->
                    issues.append(issue.path()).append(' ').append(issue.code()).append(": ").append(issue.message()).append("; "));
            throw new IllegalStateException("local thing model is invalid: " + issues);
        }
        return new ThingModelRobotModel(parsed);
    }

    private static <T> Map<String, T> index(List<T> elements, java.util.function.Function<T, String> idExtractor) {
        if (elements == null || elements.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, T> result = new LinkedHashMap<>();
        for (T element : elements) {
            if (element != null && idExtractor.apply(element) != null) {
                result.putIfAbsent(idExtractor.apply(element), element);
            }
        }
        return Collections.unmodifiableMap(result);
    }

    public ThingModel model() {
        return model;
    }

    public String modelVersion() {
        return model.getModelVersion();
    }

    public PropertyDefinition property(String propertyId) {
        return properties.get(propertyId);
    }

    public EventDefinition event(String eventId) {
        return events.get(eventId);
    }

    public ActionDefinition action(String actionId) {
        return actions.get(actionId);
    }

    public boolean isWritable(String propertyId) {
        PropertyDefinition definition = properties.get(propertyId);
        return definition != null && definition.getAccess() == PropertyAccess.READ_WRITE;
    }

    public ValidationResult validatePropertyValue(String propertyId, Object value) {
        PropertyDefinition definition = properties.get(propertyId);
        if (definition == null) {
            return error("$.payload." + propertyId, "PROPERTY_UNDEFINED", "property is not defined: " + propertyId);
        }
        return definition.getDataType().validateValue(value, "$.payload." + propertyId);
    }

    public ValidationResult validateEventOutput(String eventId, Object data) {
        EventDefinition definition = events.get(eventId);
        if (definition == null) {
            return error("$.payload.event_id", "EVENT_UNDEFINED", "event is not defined: " + eventId);
        }
        return definition.getOutput().validateValue(data, "$.payload.data");
    }

    public ValidationResult validateActionInput(String actionId, Object input) {
        ActionDefinition definition = actions.get(actionId);
        if (definition == null) {
            return error("$.payload.action_id", "ACTION_UNDEFINED", "action is not defined: " + actionId);
        }
        return definition.getInput().validateValue(input, "$.payload.input");
    }

    public ValidationResult validateActionOutput(String actionId, Object output) {
        ActionDefinition definition = actions.get(actionId);
        if (definition == null) {
            return error("$.payload", "ACTION_UNDEFINED", "action is not defined: " + actionId);
        }
        return definition.getOutput().validateValue(output, "$.payload");
    }

    public static String describe(ValidationResult result) {
        StringBuilder text = new StringBuilder();
        result.getIssues().forEach(issue ->
                text.append(issue.path()).append(' ').append(issue.code()).append(": ").append(issue.message()).append("; "));
        return text.toString().trim();
    }

    private static ValidationResult error(String path, String code, String message) {
        ValidationResult result = new ValidationResult();
        result.addError(path, code, message);
        return result;
    }
}
