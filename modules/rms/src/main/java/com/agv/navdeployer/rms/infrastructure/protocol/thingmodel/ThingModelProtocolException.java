package com.agv.navdeployer.rms.infrastructure.protocol.thingmodel;

public class ThingModelProtocolException extends RuntimeException {

    private final int status;
    private final String errorCode;

    public ThingModelProtocolException(int status, String errorCode, String message) {
        super(message);
        this.status = status;
        this.errorCode = errorCode;
    }

    public static ThingModelProtocolException rejected(String errorCode, String message) {
        return new ThingModelProtocolException(2, errorCode, message);
    }

    public static ThingModelProtocolException failed(String errorCode, String message, Throwable cause) {
        return new ThingModelProtocolException(1, errorCode, message == null ? cause.toString() : message);
    }

    public int status() {
        return status;
    }

    public String errorCode() {
        return errorCode;
    }
}
