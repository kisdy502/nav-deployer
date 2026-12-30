package com.agv.navdeployer.rms.inspection;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

public final class RmsInspectionResultFactory {

    private static final String LENGTH = "HarnessMeasurment";
    private static final String OUTER_COVERING = "OuterCoveringDetection";
    private static final String MIS_ASSEMBLY = "MisAssemblyDetection";
    private static final String QR = "QrDetection";

    private record Segment(String id, String name, double low, double high) {
    }

    private static final List<Segment> SEGMENTS = List.of(
            new Segment("SEG_001", "line_1 M001", 132.0, 134.0),
            new Segment("SEG_002", "line_1 M002", 90.0, 92.0),
            new Segment("SEG_003", "line_1 M003", 152.0, 155.0),
            new Segment("SEG_004", "line_1 M004", 60.0, 63.0),
            new Segment("SEG_005", "line_1 M005", 231.0, 238.0),
            new Segment("SEG_006", "line_1 M006", 208.0, 215.0),
            new Segment("SEG_007", "line_1 M007", 48.0, 50.0),
            new Segment("SEG_008", "line_1 M008", 48.0, 50.0),
            new Segment("SEG_009", "line_1 M009", 25.0, 35.0));

    private record Locator(String name, String id, double[] bbox) {
    }

    private static final List<Locator> LOCATORS = List.of(
            new Locator("locator_1", "o_001", new double[]{700.2, 615.9, 575.4, 581.6}),
            new Locator("locator_2", "o_002", new double[]{855.0, 390.1, 162.0, 225.0}),
            new Locator("locator_3", "o_003", new double[]{667.3, 516.2, 305.4, 223.2}),
            new Locator("locator_4", "o_004", new double[]{717.4, 618.1, 36.8, 73.3}));

    private RmsInspectionResultFactory() {
    }

    public static Map<String, Object> create(String taskId,
                                              String configuredResult,
                                              Map<String, Object> parameters) {
        boolean ok = !"NG".equalsIgnoreCase(configuredResult);
        Random random = new Random((taskId == null ? "" : taskId).hashCode());
        String barcode = parameterText(parameters, "wireharness_barcode", "");
        String harnessType = parameterText(parameters, "wireharness_type", "SIM-WIRE-HARNESS");
        String robotCode = parameterText(parameters, "robot_code", null);
        String safeTaskId = taskId == null || taskId.isBlank() ? "inspection" : taskId;

        List<Locator> locators = new ArrayList<>(LOCATORS);
        Collections.shuffle(locators, random);
        List<Segment> segments = new ArrayList<>(SEGMENTS);
        Collections.shuffle(segments, random);
        int lengthCount = 3 + random.nextInt(2);

        List<Map<String, Object>> leftItems = new ArrayList<>();
        for (Locator locator : locators.subList(0, 2)) {
            leftItems.add(misAssembly(locator, random));
        }
        leftItems.add(outerCovering(ok, random));

        List<Map<String, Object>> rightItems = new ArrayList<>();
        int blockedIndex = random.nextInt(lengthCount + 1);
        for (Segment segment : segments.subList(0, lengthCount)) {
            rightItems.add(length(segment, ok, blockedIndex-- == 0, random));
        }
        rightItems.add(misAssembly(locators.get(2), random));
        rightItems.add(qr(ok, harnessType, random));
        rightItems.add(outerCovering(ok, random));

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("inspection_result", ok ? "OK" : "NG");
        report.put("points", List.of(
                point(1, "left_3D", robotCode, safeTaskId + "_left_3D.jpg", leftItems, random),
                point(2, "right_3D", robotCode, safeTaskId + "_right_3D.jpg", rightItems, random)));
        report.put("task_id", safeTaskId);
        report.put("wireharness_barcode", barcode);
        report.put("wireharness_type", harnessType);
        return report;
    }

    private static Map<String, Object> length(Segment segment, boolean ok, boolean allowBlocked, Random random) {
        int outcome = ok ? 0 : random.nextInt(10);
        boolean blocked = allowBlocked && outcome >= 8;
        boolean ng = outcome >= 4;
        Object measured;
        if (blocked) {
            measured = "";
        } else {
            double span = segment.high() - segment.low();
            double value = ng
                    ? (random.nextBoolean() ? segment.low() - span * (1 + random.nextDouble() * 10)
                    : segment.high() + span * (1 + random.nextDouble() * 5))
                    : segment.low() + random.nextDouble() * span;
            measured = round(value);
        }
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("type", LENGTH);
        item.put("result", ng ? "NG" : "OK");
        item.put("error_reason", !ng ? "" : blocked ? "E5006 路径不通" : "E5001 长度超出公差范围");
        item.put("seg_id", segment.id());
        item.put("seg_name", segment.name());
        item.put("result_details", List.of(
                detail("measured_length_mm", measured),
                detail("error_threshold_mm", List.of(segment.low(), segment.high()))));
        return item;
    }

    private static Map<String, Object> misAssembly(Locator locator, Random random) {
        List<Double> bbox = new ArrayList<>(4);
        for (double value : locator.bbox()) {
            bbox.add(round(value * (0.97 + random.nextDouble() * 0.06)));
        }
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("type", MIS_ASSEMBLY);
        item.put("result", "OK");
        item.put("error_reason", "");
        item.put("detec_name", locator.name());
        item.put("detec_id", locator.id());
        item.put("bbox", bbox);
        return item;
    }

    private static Map<String, Object> outerCovering(boolean ok, Random random) {
        boolean ng = !ok && random.nextInt(10) < 6;
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("type", OUTER_COVERING);
        item.put("result", ng ? "NG" : "OK");
        item.put("error_reason", ng ? "外覆物异常～" : "");
        item.put("detec_name", "无");
        item.put("detec_id", "-1");
        item.put("bbox", List.of());
        return item;
    }

    private static Map<String, Object> qr(boolean ok, String harnessType, Random random) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("type", QR);
        item.put("result", ok ? "OK" : "NG");
        item.put("error_reason", ok ? "" : "QR/DM code not decoded");
        item.put("result_details", List.of(detail("QR", ok ? qrCode(harnessType, random) : "")));
        return item;
    }

    private static String qrCode(String harnessType, Random random) {
        String prefix = harnessType.replace("-", "").replaceAll("\\s+", "");
        return prefix + "-" + (100000 + random.nextInt(900000));
    }

    private static Map<String, Object> point(int pointId,
                                             String cameraId,
                                             String robotCode,
                                             String imageName,
                                             List<Map<String, Object>> items,
                                             Random random) {
        boolean ng = items.stream().anyMatch(item -> "NG".equals(item.get("result")));
        String result = ng ? "NG" : "OK";
        String errorReason = ng
                ? items.stream().filter(item -> "NG".equals(item.get("result")))
                .map(item -> String.valueOf(item.get("error_reason"))).findFirst().orElse("")
                : "";
        double totalLength = 0;
        boolean hasLength = false;
        for (Map<String, Object> item : items) {
            for (Map<String, Object> entry : detailsOf(item)) {
                if ("measured_length_mm".equals(entry.get("key")) && entry.get("value") instanceof Number number) {
                    totalLength += number.doubleValue();
                    hasLength = true;
                }
            }
        }
        Map<String, Object> point = new LinkedHashMap<>();
        point.put("camera_id", cameraId);
        point.put("camera_type", "3D");
        point.put("defect_description", null);
        point.put("defect_type", null);
        point.put("duration", round(1.8 + random.nextDouble() * 2.5 + items.size() * 0.35));
        point.put("ended_at", null);
        point.put("error_reason", errorReason);
        point.put("image_id", pointId - 1);
        point.put("image_name", imageName);
        point.put("items", items);
        point.put("media_type", "image");
        point.put("point_code", String.valueOf(pointId));
        point.put("point_id", pointId);
        point.put("point_status", result);
        point.put("result", result);
        point.put("robot_code", robotCode);
        point.put("started_at", null);
        point.put("total_length", hasLength ? round(totalLength) : null);
        return point;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> detailsOf(Map<String, Object> item) {
        return item.get("result_details") instanceof List<?> details ? (List<Map<String, Object>>) details : List.of();
    }

    private static Map<String, Object> detail(String key, Object value) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("key", key);
        detail.put("value", value);
        return detail;
    }

    private static double round(double value) {
        return Math.round(value * 10) / 10.0;
    }

    private static String parameterText(Map<String, Object> parameters, String key, String defaultValue) {
        Object value = parameters == null ? null : parameters.get(key);
        if (value == null || String.valueOf(value).isBlank()) {
            return defaultValue;
        }
        return String.valueOf(value).trim();
    }
}
