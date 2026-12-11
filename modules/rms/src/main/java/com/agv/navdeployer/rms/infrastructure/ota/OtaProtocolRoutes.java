package com.agv.navdeployer.rms.infrastructure.ota;

public final class OtaProtocolRoutes {

    public static final String ACTION = "ota/action";
    public static final String ACTION_REPORT = "ota/action/report";
    public static final String ACTION_REPORT_REPLY = "ota/action/report/reply";
    public static final String TASK_GET = "ota/task/get";
    public static final String PACKAGE_DOWNLOAD_URL = "ota/package/download-url";
    public static final String MANIFEST_REPORT = "ota/manifest/report";
    public static final String MANIFEST_REPORT_REPLY = "ota/manifest/report/reply";
    public static final String MANIFEST_GET = "ota/manifest/get";

    private OtaProtocolRoutes() {
    }

    public static String key(String robotType, String robotSn, String suffix) {
        return robotType + "/" + robotSn + "/" + suffix;
    }
}
