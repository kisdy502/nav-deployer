package com.agv.navdeployer.rms.infrastructure.protocol.thingmodel;

public final class ThingModelErrorCodes {

    // 文档指定了取值的码：RMS 会按值判断，不能改名
    public static final String PAYLOAD_REQUIRED = "PAYLOAD_REQUIRED";
    public static final String PAYLOAD_INVALID = "PAYLOAD_INVALID";
    public static final String MESSAGE_ID_REQUIRED = "MESSAGE_ID_REQUIRED";
    public static final String MESSAGE_TIMESTAMP_INVALID = "MESSAGE_TIMESTAMP_INVALID";
    public static final String REPLY_CORRELATION_INVALID = "REPLY_CORRELATION_INVALID";
    public static final String REPLY_STATUS_INVALID = "REPLY_STATUS_INVALID";
    public static final String COMMAND_EXPIRED = "COMMAND_EXPIRED";
    public static final String PROPERTY_UNDEFINED = "PROPERTY_UNDEFINED";
    public static final String PROPERTY_NOT_WRITABLE = "PROPERTY_NOT_WRITABLE";
    public static final String PROPERTY_VALUE_INVALID = "PROPERTY_VALUE_INVALID";
    public static final String ACTION_UNDEFINED = "ACTION_UNDEFINED";
    public static final String ACTION_INPUT_INVALID = "ACTION_INPUT_INVALID";
    public static final String CAPABILITY_UNDEFINED = "CAPABILITY_UNDEFINED";
    // log.collect 拒绝码：RMS 只认这四个值，其它值会被当成回包非法
    public static final String INVALID_REQUEST = "INVALID_REQUEST";
    public static final String COLLECTION_BUSY = "COLLECTION_BUSY";
    public static final String INSUFFICIENT_DISK_SPACE = "INSUFFICIENT_DISK_SPACE";
    public static final String INTERNAL_ERROR = "INTERNAL_ERROR";
    public static final String DEVICE_HANDLER_FAILED = "DEVICE_HANDLER_FAILED";

    // 以下是本机自定义的业务码（清单见 docs/物模型协议-机器人错误码约定.md）：
    // RMS 不解析，只把 error_code / error_message 透传给前端显示，各机型可以自行定义
    public static final String NOT_FOUND = "NOT_FOUND";
    public static final String REQUEST_REJECTED = "REQUEST_REJECTED";
    public static final String MAP_NOT_FOUND = "MAP_NOT_FOUND";
    public static final String MAP_IN_USE = "MAP_IN_USE";
    public static final String MAP_URL_INVALID = "MAP_URL_INVALID";
    public static final String MAP_NAME_MISSING = "MAP_NAME_MISSING";
    public static final String MAP_NAME_INVALID = "MAP_NAME_INVALID";
    public static final String MAP_NAME_CONFLICT = "MAP_NAME_CONFLICT";
    public static final String MAP_ROBOT_MAP_CONFLICT = "MAP_ROBOT_MAP_CONFLICT";
    public static final String MAP_SESSION_LOST = "MAP_SESSION_LOST";
    public static final String MAP_STATE_NOT_ALLOWED = "MAP_STATE_NOT_ALLOWED";
    public static final String MAP_ROBOT_REJECTED = "MAP_ROBOT_REJECTED";
    public static final String MAP_ROBOT_COMMAND_FAILED = "MAP_ROBOT_COMMAND_FAILED";
    public static final String MAP_DOWNLOAD_TIMEOUT = "MAP_DOWNLOAD_TIMEOUT";
    public static final String MAP_DOWNLOAD_HTTP_ERROR = "MAP_DOWNLOAD_HTTP_ERROR";
    public static final String MAP_DOWNLOAD_TOO_LARGE = "MAP_DOWNLOAD_TOO_LARGE";
    public static final String MAP_DOWNLOAD_FAILED = "MAP_DOWNLOAD_FAILED";
    public static final String MAP_PACKAGE_INVALID = "MAP_PACKAGE_INVALID";
    public static final String MAP_IMPORT_FAILED = "MAP_IMPORT_FAILED";
    public static final String MAP_ROBOT_INSTALL_FAILED = "MAP_ROBOT_INSTALL_FAILED";
    public static final String MAP_ROBOT_EXPORT_FAILED = "MAP_ROBOT_EXPORT_FAILED";
    public static final String MAP_EXPORT_PACKAGE_FAILED = "MAP_EXPORT_PACKAGE_FAILED";
    public static final String MAP_PACKAGE_TOO_LARGE = "MAP_PACKAGE_TOO_LARGE";
    public static final String MAP_UPLOAD_FAILED = "MAP_UPLOAD_FAILED";
    public static final String MODE_TASK_SUPERSEDED = "MODE_TASK_SUPERSEDED";
    public static final String MODE_TASK_TIMEOUT = "MODE_TASK_TIMEOUT";
    public static final String RELOCATE_FAILED = "RELOCATE_FAILED";
    public static final String TEMPLATE_NOT_FOUND = "TEMPLATE_NOT_FOUND";
    public static final String TEMPLATE_ALREADY_EXISTS = "TEMPLATE_ALREADY_EXISTS";
    public static final String TEMPLATE_DOWNLOAD_FAILED = "TEMPLATE_DOWNLOAD_FAILED";
    public static final String TEMPLATE_DOWNLOAD_HTTP_ERROR = "TEMPLATE_DOWNLOAD_HTTP_ERROR";
    public static final String TEMPLATE_DOWNLOAD_TIMEOUT = "TEMPLATE_DOWNLOAD_TIMEOUT";
    public static final String TEMPLATE_DOWNLOAD_TOO_LARGE = "TEMPLATE_DOWNLOAD_TOO_LARGE";
    public static final String TEMPLATE_SAVE_FAILED = "TEMPLATE_SAVE_FAILED";
    public static final String TASK_NOT_FOUND = "TASK_NOT_FOUND";
    public static final String TASK_REJECTED = "TASK_REJECTED";
    public static final String TASK_TEMPLATE_MISSING = "TASK_TEMPLATE_MISSING";
    public static final String CONFLICT_ACTION_UNSUPPORTED = "CONFLICT_ACTION_UNSUPPORTED";
    public static final String INVALID_CONFIG = "INVALID_CONFIG";
    public static final String MODE_STATE_NOT_ALLOWED = "MODE_STATE_NOT_ALLOWED";

    private ThingModelErrorCodes() {
    }
}
