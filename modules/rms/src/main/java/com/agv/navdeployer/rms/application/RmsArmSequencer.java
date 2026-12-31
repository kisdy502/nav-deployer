package com.agv.navdeployer.rms.application;

import com.agv.navdeployer.rms.domain.RmsTask;
import com.agv.navdeployer.rms.domain.RmsTaskRegistry;
import com.agv.navdeployer.rms.domain.RmsTaskStatus;
import com.agv.navdeployer.rms.infrastructure.config.RmsProperties;
import com.agv.navdeployer.robot.domain.ArmStateMonitor;
import com.agv.navdeployer.robot.domain.SimAgvProperties;
import com.agv.navdeployer.robot.domain.SimAgvTelemetry;
import com.agv.navdeployer.robot.infrastructure.RosCommandDispatcher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;

/**
 * 机械臂作业序列（质检 / 取放线束，轨迹与位姿各自配置）：按阶段列表依次 arm_move 到位（关节位置闭环确认），可带保持；pose 为 null 表示归位。
 */
@Component
public class RmsArmSequencer {

    private static final Logger log = LoggerFactory.getLogger(RmsArmSequencer.class);
    private static final long SETTLE_MARGIN_MS = 1000L;

    private final RmsTaskRegistry registry;
    private final RmsProperties props;
    private final SimAgvTelemetry armTelemetry;
    private final ArmStateMonitor armStateMonitor;
    private final SimAgvProperties simProps;
    private final RosCommandDispatcher armDispatcher;
    private final java.util.concurrent.ScheduledExecutorService worker;

    public RmsArmSequencer(RmsTaskRegistry registry,
                           RmsProperties props,
                           SimAgvTelemetry armTelemetry,
                           ArmStateMonitor armStateMonitor,
                           SimAgvProperties simProps,
                           RosCommandDispatcher armDispatcher) {
        this.registry = registry;
        this.props = props;
        this.armTelemetry = armTelemetry;
        this.armStateMonitor = armStateMonitor;
        this.simProps = simProps;
        this.armDispatcher = armDispatcher;
        this.worker = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "rms-arm-seq");
            thread.setDaemon(true);
            return thread;
        });
    }

    boolean armMovementAllowed() {
        return armStateMonitor == null || armStateMonitor.movementAllowed();
    }

    String armState() {
        return armStateMonitor == null ? null : armStateMonitor.state().name();
    }

    public void simulateInspection(RmsTask task, BiConsumer<RmsTask, String> fail,
                                   java.util.function.Consumer<RmsTask> complete) {
        runSequence(task, "inspection", "质检位姿", List.of(
                new Phase("deploy(展开质检位)", simProps.getArmInspectPose(),
                        Math.max(0L, props.getBehavior().getInspectionDurationMs())),
                new Phase("retract(收拢归位)", null, 0L)),
                List.of(new Phase("recover(收拢归位)", null, 0L)), fail, complete);
    }

    public void simulateFetchCable(RmsTask task, BiConsumer<RmsTask, String> fail,
                                   java.util.function.Consumer<RmsTask> complete) {
        double panRad = simProps.getArmFetchCableRotateRad();
        runSequence(task, "fetch_cable", "取放线束位姿", List.of(
                new Phase("rotate(底座转向取放位 " + Math.toDegrees(panRad) + "°)", homeWithPan(panRad), 0L),
                new Phase("reach(前伸抓取)", withPan(simProps.getArmFetchCablePose(), panRad),
                        Math.max(0L, props.getBehavior().getFetchCableDurationMs())),
                new Phase("retract(收回)", homeWithPan(panRad), 0L),
                new Phase("rotate(底座回位 " + Math.toDegrees(-panRad) + "°)", null, 0L)),
                List.of(new Phase("recover(收回)", homeWithPan(panRad), 0L),
                        new Phase("recover(底座回位)", null, 0L)), fail, complete);
    }

    private record Phase(String label, double[] pose, long holdMs) {
    }

    private void runSequence(RmsTask task, String sequence, String poseLabel, List<Phase> phases,
                             List<Phase> recovery,
                             BiConsumer<RmsTask, String> fail,
                             java.util.function.Consumer<RmsTask> complete) {
        long holdMs = phases.stream().mapToLong(Phase::holdMs).max().orElse(0L);
        boolean armAvailable = armDispatcher != null && armTelemetry != null
                && armTelemetry.getJointStates() != null;
        log.info("rms task {} simulated {} start: armSequence={} phases={} hold={}ms",
                task.taskId(), sequence, armAvailable, phases.size(), holdMs);
        worker.execute(() -> {
            if (armAvailable && runPhaseSequence(task, phases, recovery, poseLabel, fail, complete)) {
                return;
            }
            if (armAvailable) {
                return;
            }
            if (!dwell(task, holdMs)) {
                return;
            }
            complete.accept(task);
        });
    }

    private boolean runPhaseSequence(RmsTask task, List<Phase> phases, List<Phase> recovery, String poseLabel,
                                     BiConsumer<RmsTask, String> fail,
                                     java.util.function.Consumer<RmsTask> complete) {
        List<String> names = ArmStateMonitor.armJointNamesSorted(armTelemetry.getJointStates());
        double[] home = roleTargets(names, homePose());
        if (names.isEmpty() || home == null) {
            fail.accept(task, poseLabel + "配置与关节角色不匹配（names=" + names.size() + "）");
            return true;
        }
        List<double[]> targets = new ArrayList<>();
        for (Phase phase : phases) {
            double[] target = roleTargets(names, phase.pose() == null ? homePose() : phase.pose());
            if (target == null) {
                fail.accept(task, poseLabel + "配置与关节角色不匹配（names=" + names.size() + "）");
                return true;
            }
            targets.add(target);
        }
        for (int index = 0; index < phases.size(); index++) {
            Phase phase = phases.get(index);
            log.info("rms task {} phase {}/{}: {}", task.taskId(), index + 1, phases.size(), phase.label());
            boolean ok = armPhase(task, names, phase.label(), targets.get(index), true, fail)
                    && dwell(task, phase.holdMs());
            if (!ok) {
                if (paused(task)) {
                    return false;
                }
                recoverHome(task, names, recovery);
                return true;
            }
        }
        complete.accept(task);
        return true;
    }

    // 失败/取消发生在序列中途时臂会停在半路：按原路反向收回归位，只记日志不再改任务状态
    private void recoverHome(RmsTask task, List<String> names, List<Phase> recovery) {
        log.warn("rms task {} arm sequence aborted, recovering to home in {} step(s)", task.taskId(), recovery.size());
        for (Phase step : recovery) {
            double[] target = roleTargets(names, step.pose() == null ? homePose() : step.pose());
            if (target == null) {
                log.error("rms task {} arm recovery {} skipped: pose config mismatch", task.taskId(), step.label());
                return;
            }
            armPhase(task, names, step.label(), target, false, (ignored, message) ->
                    log.error("rms task {} arm recovery failed, arm may be left deployed: {}",
                            task.taskId(), message));
        }
    }

    private boolean paused(RmsTask task) {
        return registry.find(task.taskId()).map(current -> current.status() == RmsTaskStatus.PAUSED).orElse(false);
    }

    private double[] homePose() {
        return armStateMonitor == null ? simProps.getArmHomeLeft() : armStateMonitor.homePose();
    }

    private double[] homeWithPan(double panRad) {
        return withPan(homePose(), panRad);
    }

    private static double[] withPan(double[] pose, double panRad) {
        if (pose == null || pose.length < 6) {
            return new double[0];
        }
        double[] rotated = pose.clone();
        rotated[0] = panRad;
        return rotated;
    }

    private static double[] roleTargets(List<String> names, double[] rolePose) {
        if (rolePose == null || rolePose.length < 6) {
            return null;
        }
        double[] targets = new double[names.size()];
        for (int i = 0; i < names.size(); i++) {
            int role = ArmStateMonitor.roleIndexOf(names.get(i));
            if (role < 0) {
                return null;
            }
            targets[i] = rolePose[role];
        }
        return targets;
    }

    private boolean armPhase(RmsTask task, List<String> names, String label, double[] targets,
                             boolean abortOnTaskExit, BiConsumer<RmsTask, String> fail) {
        double phaseSec = Math.max(0.5, props.getBehavior().getArmPhaseSec());
        long issuedAt = System.currentTimeMillis();
        try {
            RosCommandDispatcher.ArmMoveResult result = armDispatcher.armMove("left", targets, phaseSec).join();
            if (result == null || !result.success()) {
                fail.accept(task, "arm " + label + " 被拒绝: " + (result == null ? "null" : result.message()));
                return false;
            }
        } catch (Exception exception) {
            fail.accept(task, "arm " + label + " 下发失败: " + exception.getMessage());
            return false;
        }
        // 到位等待必须按墙钟给足余量，否则仿真侧还在走就被判超时（AGV_NODE_FAILED 到位超时）。
        long deadline = issuedAt + Math.max(
                (long) (phaseSec * 1000) + 8000,
                props.getBehavior().getArmPhaseWallClockTimeoutMs());
        while (System.currentTimeMillis() < deadline) {
            if (!wait(task, 200, abortOnTaskExit)) {
                return false;
            }
            if (reached(names, targets)) {
                log.info("rms task {} arm {} reached", task.taskId(), label);
                // 到位判定落在容差内就成立，往往早于仿真侧插值结束；下一条 arm_move 必须等本段时长走完再发，
                // 否则会撞上仍在执行的运动，服务回包超时后整段序列被中断
                long settleMs = issuedAt + (long) (phaseSec * 1000) + SETTLE_MARGIN_MS - System.currentTimeMillis();
                return wait(task, settleMs, abortOnTaskExit);
            }
        }
        fail.accept(task, "arm " + label + " 到位超时（可能被限位截断）");
        return false;
    }

    private boolean reached(List<String> names, double[] targets) {
        SimAgvTelemetry.JointSnapshot joints = armTelemetry.getJointStates();
        if (joints == null) {
            return false;
        }
        for (int i = 0; i < names.size(); i++) {
            double actual = ArmStateMonitor.positionOf(joints, names.get(i));
            if (Math.abs(actual - targets[i]) > simProps.getArmHomeToleranceRad()) {
                return false;
            }
        }
        return true;
    }

    private boolean wait(RmsTask task, long ms, boolean abortOnTaskExit) {
        if (ms <= 0) {
            return true;
        }
        return abortOnTaskExit ? dwell(task, ms) : sleep(ms);
    }

    private boolean sleep(long ms) {
        long deadline = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < deadline) {
            try {
                java.util.concurrent.TimeUnit.MILLISECONDS.sleep(
                        Math.min(200, Math.max(1, deadline - System.currentTimeMillis())));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return true;
    }

    private boolean dwell(RmsTask task, long ms) {
        long deadline = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < deadline) {
            try {
                java.util.concurrent.TimeUnit.MILLISECONDS.sleep(
                        Math.min(200, Math.max(1, deadline - System.currentTimeMillis())));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return false;
            }
            RmsTask current = registry.find(task.taskId()).orElse(null);
            if (current == null || current.status() != RmsTaskStatus.RUNNING) {
                return false;
            }
        }
        return true;
    }
}
