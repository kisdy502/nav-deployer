package com.agv.navdeployer.rms.infrastructure.config;

import com.agv.navdeployer.rms.domain.RmsTemplateStore;
import com.agv.navdeployer.rms.infrastructure.config.RmsProperties;
import com.agv.navdeployer.rms.infrastructure.log.RmsLogCollector;
import com.agv.navdeployer.rms.infrastructure.teach.RmsTeachCollector;

import com.agv.navdeployer.robot.infrastructure.NativeMapClient;

import com.agv.navdeployer.rms.application.RmsMapService;
import com.agv.navdeployer.rms.infrastructure.gateway.RmsCommandGateway;
import com.agv.navdeployer.rms.infrastructure.gateway.RmsReportGateway;
import com.agv.navdeployer.rms.infrastructure.gateway.RmsServiceGateway;
import com.agv.navdeployer.rms.infrastructure.inspection.RmsInspectionUploader;
import com.agv.navdeployer.rms.domain.RmsMapState;
import com.agv.navdeployer.rms.application.RmsTelemetryService;
import com.agv.navdeployer.rms.infrastructure.protocol.keys.RmsCommandKeys;
import com.agv.navdeployer.rms.infrastructure.protocol.keys.RmsReportKeys;
import com.agv.navdeployer.rms.infrastructure.protocol.keys.RmsServiceKeys;
import com.agv.navdeployer.rms.infrastructure.session.RmsRobotSession;
import com.agv.navdeployer.rms.application.RobotStateView;
import com.agv.navdeployer.rms.domain.RmsResultReporter;
import com.agv.navdeployer.rms.application.RmsTaskService;
import com.agv.navdeployer.task.application.MapModeTaskService;
import com.agv.navdeployer.robot.domain.SimAgvProperties;
import com.agv.navdeployer.robot.domain.SimAgvTelemetry;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

import java.util.List;

@Configuration
@EnableConfigurationProperties(RmsProperties.class)
public class RmsConfig {

    private static final Logger log = LoggerFactory.getLogger(RmsConfig.class);

    @Bean
    public RmsReportKeys rmsReportKeys(RmsProperties props) {
        RmsProperties.Robot robot = props.getRobot();
        return new RmsReportKeys(props.getZenoh().getRobotKeyPrefix(),
                robot.getRobotType(), robot.getRobotCode());
    }

    @Bean
    public RmsServiceKeys rmsServiceKeys(RmsProperties props) {
        RmsProperties.Robot robot = props.getRobot();
        return new RmsServiceKeys(props.getZenoh().getRobotKeyPrefix(),
                robot.getRobotType(), robot.getRobotCode(), props.getZenoh().getRegisterKey());
    }

    @Bean
    public RmsCommandKeys rmsCommandKeys(RmsProperties props) {
        RmsProperties.Robot robot = props.getRobot();
        return new RmsCommandKeys(props.getZenoh().getRobotKeyPrefix(),
                robot.getRobotType(), robot.getRobotCode());
    }

    @Bean
    public com.agv.navdeployer.rms.domain.RmsTemplateStore rmsTemplateStore(RmsProperties props) {
        String dir = props.getBehavior().getTemplateDir();
        java.nio.file.Path path = dir == null || dir.isBlank()
                ? null : java.nio.file.Path.of(dir.trim());
        com.agv.navdeployer.rms.domain.RmsTemplateStore store =
                new com.agv.navdeployer.rms.domain.RmsTemplateStore(path);
        log.info("rms template store ready: dir={}", path);
        return store;
    }

    @Bean
    public RmsReportGateway rmsReportGateway(RmsReportKeys keys, RobotStateView stateView,
                                             ObjectMapper mapper, RmsProperties props) {
        return new RmsReportGateway(keys, stateView, mapper, props.getReport());
    }

    @Bean
    public RmsServiceGateway rmsServiceGateway(RmsServiceKeys keys, ObjectMapper mapper) {
        return new RmsServiceGateway(keys, mapper);
    }

    @Bean
    public RmsCommandGateway rmsCommandGateway(RmsMapService mapService,
                                               RmsTelemetryService telemetryService,
                                               com.agv.navdeployer.rms.application.RmsBodyOpsService bodyOps,
                                               RmsInspectionUploader inspectionUploader,
                                               com.agv.navdeployer.rms.infrastructure.log.RmsLogCollector logCollector,
                                               com.agv.navdeployer.rms.infrastructure.teach.RmsTeachCollector teachCollector,
                                               RmsTaskService taskService,
                                               ObjectMapper mapper, RmsCommandKeys keys,
                                               RmsProperties rmsProperties) {
        return new RmsCommandGateway(taskService, mapService, telemetryService, bodyOps,
                inspectionUploader, logCollector, teachCollector,
                mapper, keys, rmsProperties.getReport().getPeriodicLogIntervalMs());
    }

    @Bean
    public com.agv.navdeployer.rms.infrastructure.log.RmsLogCollector rmsLogCollector(ObjectMapper mapper,
                                                                        RmsProperties properties) {
        return new com.agv.navdeployer.rms.infrastructure.log.RmsLogCollector(mapper, properties);
    }

    @Bean
    public com.agv.navdeployer.rms.infrastructure.teach.RmsTeachCollector rmsTeachCollector(ObjectMapper mapper,
                                                                              RmsProperties properties) {
        return new com.agv.navdeployer.rms.infrastructure.teach.RmsTeachCollector(mapper, properties);
    }

    @Bean
    public RmsInspectionUploader rmsInspectionUploader(ObjectMapper mapper,
                                                        RmsProperties properties,
                                                        com.agv.navdeployer.rms.domain.RmsTaskRegistry taskRegistry) {
        return new RmsInspectionUploader(mapper, properties, taskRegistry);
    }

    @Bean
    public RmsTelemetryService rmsTelemetryService(SimAgvTelemetry telemetry,
                                                   RmsProperties props, ObjectMapper mapper) {
        return new RmsTelemetryService(telemetry, props, mapper);
    }

    @Bean
    public RmsMapService rmsMapService(MapModeTaskService mapTaskService,
                                       SimAgvTelemetry telemetry,
                                       RmsMapState mapState,
                                       com.agv.navdeployer.map.application.MapMetaService mapMetaService,
                                       com.agv.navdeployer.map.application.MapPackageService mapPackageService,
                                       com.agv.navdeployer.robot.infrastructure.NativeMapClient nativeMaps) {
        return new RmsMapService(mapTaskService,
                telemetry, mapState, mapMetaService, mapPackageService, nativeMaps);
    }

    @Bean
    public com.agv.navdeployer.robot.infrastructure.NativeMapClient nativeMapClient(
            SimAgvProperties robot,
            @org.springframework.beans.factory.annotation.Value("${native-map.token:${NATIVE_MAP_TOKEN:}}") String nativeMapToken) {
        String baseUrl = nativeMapToken.isBlank() ? "" : robot.robotHttpUri().toString();
        return new com.agv.navdeployer.robot.infrastructure.NativeMapClient(baseUrl, nativeMapToken);
    }

    @Bean(destroyMethod = "shutdown")
    public RmsRobotSession rmsRobotSession(RmsProperties props,
                                           RobotStateView stateView,
                                           RmsReportGateway reportGateway,
                                           RmsServiceGateway serviceGateway,
                                           RmsCommandGateway commandGateway,
                                           RmsResultReporter resultReporter,
                                           ObjectMapper mapper) {
        return new RmsRobotSession(props, stateView, reportGateway, serviceGateway,
                commandGateway, resultReporter, mapper);
    }

    @Bean
    public ApplicationRunner rmsSessionBootstrap(RmsProperties props, RmsRobotSession session) {
        return args -> {
            if (!props.isEnabled()) {
                log.info("rms integration disabled, zenoh session stays idle");
                return;
            }
            if (props.isThingModelProtocol()) {
                log.info("rms protocol=thing-model, legacy zenoh session stays idle");
                return;
            }
            RmsProperties.Robot robot = props.getRobot();
            if (robot.isRobotSnConfigured()) {
                log.info("rms robot identity: robot_sn={} (from rms.robot.robot_sn / RMS_ROBOT_SN)",
                        robot.getRobotSn());
            } else {
                log.warn("rms robot_sn NOT configured, using SHARED default sn={} — all instances without "
                        + "explicit sn report to the SAME rms robot; set rms.robot.robot_sn (yml) "
                        + "or env RMS_ROBOT_SN to use a dedicated identity", robot.getRobotSn());
            }
            session.start();
        };
    }

    @Bean
    public ApplicationRunner rmsTaskHistoryReconciliation(
            com.agv.navdeployer.rms.infrastructure.repository.mapper.RmsTaskRecordMapper mapper) {
        return args -> {
            try {
                var pending = mapper.selectList(new com.baomidou.mybatisplus.core.conditions.query
                        .QueryWrapper<com.agv.navdeployer.rms.infrastructure.repository.RmsTaskRecord>()
                        .in("status", "IDLE", "RUNNING", "PAUSED"));
                for (var record : pending) {
                    String originalStatus = record.getStatus();
                    record.setStatus("FAILED");
                    record.setMessage("上位机重启，任务中断收口（原状态 " + originalStatus + "）");
                    record.setFinishedAt(java.time.LocalDateTime.now());
                    mapper.updateById(record);
                    log.warn("rms task history reconciled on restart: task_id={} -> FAILED", record.getTaskId());
                }
            } catch (Exception exception) {
                log.error("rms task history reconciliation failed (startup continues): {}",
                        exception.toString());
            }
        };
    }

    @Bean
    @ConditionalOnProperty(prefix = "rms", name = "protocol", havingValue = "thing-model")
    public com.agv.navdeployer.rms.infrastructure.protocol.thingmodel.ThingModelEnvelopeCodec thingModelEnvelopeCodec(
            ObjectMapper mapper) {
        return new com.agv.navdeployer.rms.infrastructure.protocol.thingmodel.ThingModelEnvelopeCodec(mapper);
    }

    @Bean
    @ConditionalOnProperty(prefix = "rms", name = "protocol", havingValue = "thing-model")
    public com.agv.navdeployer.rms.infrastructure.protocol.thingmodel.ThingModelReplyAwaiter thingModelReplyAwaiter() {
        return new com.agv.navdeployer.rms.infrastructure.protocol.thingmodel.ThingModelReplyAwaiter();
    }

    @Bean
    @ConditionalOnProperty(prefix = "rms", name = "protocol", havingValue = "thing-model")
    public com.agv.navdeployer.rms.infrastructure.protocol.thingmodel.ThingModelClock thingModelClock() {
        return new com.agv.navdeployer.rms.infrastructure.protocol.thingmodel.ThingModelClock();
    }

    @Bean
    @ConditionalOnProperty(prefix = "rms", name = "protocol", havingValue = "thing-model")
    public com.agv.navdeployer.rms.infrastructure.protocol.thingmodel.ThingModelRobotModel thingModelRobotModel(
            RmsProperties props, ObjectMapper mapper) {
        com.agv.navdeployer.rms.infrastructure.protocol.thingmodel.ThingModelRobotModel model =
                com.agv.navdeployer.rms.infrastructure.protocol.thingmodel.ThingModelRobotModel.load(
                        new org.springframework.core.io.support.PathMatchingResourcePatternResolver(),
                        props.getThingModel().getModelLocation(), mapper);
        log.info("thing model loaded: model_version={} properties={} events={} actions={}",
                model.modelVersion(),
                model.model().getProperties() == null ? 0 : model.model().getProperties().size(),
                model.model().getEvents() == null ? 0 : model.model().getEvents().size(),
                model.model().getActions() == null ? 0 : model.model().getActions().size());
        return model;
    }

    @Bean
    @ConditionalOnProperty(prefix = "rms", name = "protocol", havingValue = "thing-model")
    public com.agv.navdeployer.rms.infrastructure.gateway.ThingModelReportGateway thingModelReportGateway(
            com.agv.navdeployer.rms.infrastructure.protocol.thingmodel.ThingModelEnvelopeCodec codec,
            com.agv.navdeployer.rms.infrastructure.protocol.thingmodel.ThingModelReplyAwaiter awaiter,
            com.agv.navdeployer.rms.infrastructure.protocol.thingmodel.ThingModelRobotModel model,
            RmsProperties props,
            com.agv.navdeployer.rms.infrastructure.protocol.thingmodel.ThingModelClock clock) {
        return new com.agv.navdeployer.rms.infrastructure.gateway.ThingModelReportGateway(codec, awaiter, model, props, clock);
    }

    @Bean(destroyMethod = "shutdown")
    @ConditionalOnProperty(prefix = "rms", name = "protocol", havingValue = "thing-model")
    public com.agv.navdeployer.rms.infrastructure.session.ThingModelEventPublisher thingModelEventPublisher(
            com.agv.navdeployer.rms.infrastructure.gateway.ThingModelReportGateway reportGateway,
            RmsProperties props) {
        return new com.agv.navdeployer.rms.infrastructure.session.ThingModelEventPublisher(reportGateway, props);
    }

    @Bean
    @ConditionalOnProperty(prefix = "rms", name = "protocol", havingValue = "thing-model")
    public com.agv.navdeployer.rms.infrastructure.gateway.ThingModelMapActions thingModelMapActions(RmsMapService mapService) {
        return new com.agv.navdeployer.rms.infrastructure.gateway.ThingModelMapActions(mapService);
    }

    @Bean
    @ConditionalOnProperty(prefix = "rms", name = "protocol", havingValue = "thing-model")
    public com.agv.navdeployer.rms.infrastructure.gateway.ThingModelTemplateActions thingModelTemplateActions(
            RmsTaskService taskService) {
        return new com.agv.navdeployer.rms.infrastructure.gateway.ThingModelTemplateActions(taskService);
    }

    @Bean
    @ConditionalOnProperty(prefix = "rms", name = "protocol", havingValue = "thing-model")
    public com.agv.navdeployer.rms.infrastructure.gateway.ThingModelOpsActions thingModelOpsActions(
            RmsInspectionUploader inspectionUploader,
            com.agv.navdeployer.rms.infrastructure.log.RmsLogCollector logCollector,
            com.agv.navdeployer.rms.infrastructure.teach.RmsTeachCollector teachCollector,
            RmsTelemetryService telemetryService,
            com.agv.navdeployer.rms.application.RmsBodyOpsService bodyOps,
            com.agv.navdeployer.rms.domain.RmsTaskRegistry taskRegistry,
            com.agv.navdeployer.rms.infrastructure.session.ThingModelEventPublisher eventPublisher,
            ObjectMapper mapper) {
        return new com.agv.navdeployer.rms.infrastructure.gateway.ThingModelOpsActions(
                inspectionUploader, logCollector, teachCollector, telemetryService, bodyOps,
                taskRegistry, eventPublisher, mapper);
    }

    @Bean(destroyMethod = "shutdown")
    @ConditionalOnProperty(prefix = "rms", name = "protocol", havingValue = "thing-model")
    public com.agv.navdeployer.rms.infrastructure.gateway.ThingModelCommandGateway thingModelCommandGateway(
            RmsTaskService taskService,
            com.agv.navdeployer.rms.application.RmsBodyOpsService bodyOps,
            com.agv.navdeployer.rms.infrastructure.gateway.ThingModelMapActions mapActions,
            com.agv.navdeployer.rms.infrastructure.gateway.ThingModelTemplateActions templateActions,
            com.agv.navdeployer.rms.infrastructure.gateway.ThingModelOpsActions opsActions,
            com.agv.navdeployer.rms.application.ThingModelRobotState robotState,
            com.agv.navdeployer.rms.infrastructure.protocol.thingmodel.ThingModelRobotModel model,
            com.agv.navdeployer.rms.infrastructure.protocol.thingmodel.ThingModelEnvelopeCodec codec,
            com.agv.navdeployer.rms.infrastructure.protocol.thingmodel.ThingModelClock clock,
            RmsProperties props) {
        return new com.agv.navdeployer.rms.infrastructure.gateway.ThingModelCommandGateway(
                taskService, bodyOps, List.of(mapActions, templateActions, opsActions),
                robotState, model, codec, clock, props, props.getReport().getPeriodicLogIntervalMs());
    }

    @Bean(destroyMethod = "shutdown")
    @ConditionalOnProperty(prefix = "rms", name = "protocol", havingValue = "thing-model")
    public com.agv.navdeployer.rms.infrastructure.session.ThingModelRobotSession thingModelRobotSession(
            RmsProperties props,
            com.agv.navdeployer.rms.infrastructure.gateway.ThingModelReportGateway reportGateway,
            com.agv.navdeployer.rms.infrastructure.gateway.ThingModelCommandGateway commandGateway,
            com.agv.navdeployer.rms.application.ThingModelRobotState robotState,
            RmsResultReporter resultReporter,
            com.agv.navdeployer.rms.infrastructure.protocol.thingmodel.ThingModelEnvelopeCodec codec,
            com.agv.navdeployer.rms.infrastructure.session.ThingModelEventPublisher eventPublisher) {
        return new com.agv.navdeployer.rms.infrastructure.session.ThingModelRobotSession(
                props, reportGateway, commandGateway, robotState, resultReporter, codec, eventPublisher);
    }

    @Bean
    @ConditionalOnProperty(prefix = "rms", name = "protocol", havingValue = "thing-model")
    public ApplicationRunner thingModelSessionBootstrap(RmsProperties props,
                                                       com.agv.navdeployer.rms.infrastructure.session.ThingModelRobotSession session) {
        return args -> {
            if (!props.isEnabled()) {
                log.info("rms integration disabled, thing model session stays idle");
                return;
            }
            log.info("rms thing model identity: robot_type={} robot_sn={} model_version={}",
                    props.getRobot().getRobotType(), props.getRobot().getRobotSn(),
                    props.getThingModel().getModelVersion());
            session.start();
        };
    }

    @Bean(destroyMethod = "shutdown")
    public com.agv.navdeployer.rms.infrastructure.ota.OtaSimulatorSession otaSimulatorSession(
            RmsProperties props, ObjectMapper mapper) {
        return new com.agv.navdeployer.rms.infrastructure.ota.OtaSimulatorSession(props, mapper);
    }

    @Bean
    public ApplicationRunner otaSimulatorBootstrap(
            RmsProperties props,
            com.agv.navdeployer.rms.infrastructure.ota.OtaSimulatorSession session) {
        return args -> {
            if (!props.isEnabled() || !props.getOta().isEnabled()) {
                log.info("ota simulator disabled (rms.enabled={} rms.ota.enabled={})",
                        props.isEnabled(), props.getOta().isEnabled());
                return;
            }
            session.start();
        };
    }
}
