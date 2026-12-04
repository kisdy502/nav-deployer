package com.agv.navdeployer.rms.infrastructure.protocol.thingmodel;

import com.zioneer.robotmanager.common.thingmodel.message.RobotProtocolRoutes;

public final class ThingModelRoutes {

    public static final String INIT = "init";
    public static final String AUTH = RobotProtocolRoutes.AUTH;
    public static final String SYS_HEARTBEAT = RobotProtocolRoutes.SYS_HEARTBEAT;
    public static final String PROPERTY_REPORT = RobotProtocolRoutes.PROPERTY_REPORT;
    public static final String PROPERTY_GET = RobotProtocolRoutes.PROPERTY_GET;
    public static final String PROPERTY_SET = RobotProtocolRoutes.PROPERTY_SET;
    public static final String EVENT_REPORT = RobotProtocolRoutes.EVENT_REPORT;
    public static final String EVENT_REPORT_REPLY = RobotProtocolRoutes.EVENT_REPORT_REPLY;
    public static final String ACTION_INVOKE = RobotProtocolRoutes.ACTION_INVOKE;
    public static final String CAPABILITY_REPORT = RobotProtocolRoutes.CAPABILITY_REPORT;
    public static final String CAPABILITY_REPORT_REPLY = RobotProtocolRoutes.CAPABILITY_REPORT_REPLY;
    public static final String CAPABILITY_GET = RobotProtocolRoutes.CAPABILITY_GET;
    public static final String CAPABILITY_INVOKE = RobotProtocolRoutes.CAPABILITY_INVOKE;

    public static final String EVENT_TASK_RESULT = "task.result";
    public static final String EVENT_LOG_COLLECT_RESULT = "log.collect.result";
    public static final String EVENT_RESULT_FILES_UPLOADED = "task.result_files.uploaded";
    public static final String EVENT_TEACH_CAPTURE_RESULT = "teach.capture.result";

    private ThingModelRoutes() {
    }

    public static String key(String robotTypeNo, String robotSn, String suffix) {
        return robotTypeNo + "/" + robotSn + "/" + suffix;
    }
}
