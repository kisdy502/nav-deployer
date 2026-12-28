package com.agv.navdeployer.robot.infrastructure;

import com.agv.navdeployer.robot.infrastructure.RosbridgeHandler;
import com.agv.navdeployer.robot.infrastructure.RosbridgeMessageAssembler;
import com.agv.navdeployer.robot.infrastructure.RosbridgeMessageLog;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.java_websocket.client.WebSocketClient;
import org.java_websocket.handshake.ServerHandshake;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

public final class RosbridgeClient {

    private static final Logger log = LoggerFactory.getLogger(RosbridgeClient.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    // 握手超时：弱网 RTT~130ms 下正常握手 <2s；超时说明 TCP 被 accept 但 101 未回（rosbridge 卡死形态）
    private static final int CONNECT_TIMEOUT_SECONDS = 10;

    private final String url;
    private final List<RosbridgeHandler> handlers = new CopyOnWriteArrayList<>();
    private final long reconnectDelayMs;
    private final RosbridgeMessageAssembler assembler = new RosbridgeMessageAssembler();
    private final Map<String, Subscription> subscriptions = new ConcurrentHashMap<>();
    private final Map<String, Advertisement> advertisements = new ConcurrentHashMap<>();
    private final AtomicReference<InnerClient> active = new AtomicReference<>();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicLong subscriptionSequence = new AtomicLong();
    private final java.util.concurrent.ConcurrentLinkedQueue<JsonNode> pendingOps =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
    private final ScheduledExecutorService reconnectScheduler =
            Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "rosbridge-reconnect");
                thread.setDaemon(true);
                return thread;
            });
    private volatile ScheduledFuture<?> pendingReconnect;

    public RosbridgeClient(String url, long reconnectDelayMs, RosbridgeHandler... handlers) {
        if (url == null || url.isBlank()) {
            throw new IllegalArgumentException("rosbridge ws url must not be blank");
        }
        this.url = url;
        this.reconnectDelayMs = Math.max(500L, reconnectDelayMs);
        for (RosbridgeHandler handler : handlers) {
            if (handler != null) {
                this.handlers.add(handler);
            }
        }
    }

    public void addHandler(RosbridgeHandler handler) {
        if (handler != null) {
            handlers.add(handler);
        }
    }

    public void connect() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        open();
    }

    public void subscribe(String topic, int throttleMs) {
        subscribe(topic, null, throttleMs, 0);
    }

    public void subscribe(String topic, int throttleMs, int fragmentSize) {
        subscribe(topic, null, throttleMs, fragmentSize);
    }

    public void subscribe(String topic, String type, int throttleMs, int fragmentSize) {
        subscribe(topic, type, throttleMs, fragmentSize, false);
    }

    public void subscribe(String topic, String type, int throttleMs, int fragmentSize, boolean transientLocal) {
        Subscription subscription = new Subscription(topic, type, throttleMs, fragmentSize, transientLocal);
        subscriptions.put(topic, subscription);
        if (isConnected()) {
            sendSubscribe(subscription);
        }
    }

    public void advertise(String topic, String type) {
        advertisements.put(topic, new Advertisement(topic, type));
        if (isConnected()) {
            sendAdvertise(advertisements.get(topic));
        }
    }

    public void unsubscribe(String topic) {
        subscriptions.remove(topic);
        InnerClient client = active.get();
        if (client != null && client.isOpen()) {
            ObjectNode operation = MAPPER.createObjectNode();
            operation.put("op", "unsubscribe");
            operation.put("topic", topic);
            send(operation);
        }
    }

    public void send(JsonNode operation) {
        InnerClient client = active.get();
        if (client == null || !client.isOpen()) {
            pendingOps.add(operation);
            log.debug("rosbridge not open, buffer operation: {}", operation);
            return;
        }
        RosbridgeMessageLog.outbound(operation);
        client.send(operation.toString());
    }

    public void close() {
        running.set(false);
        reconnectScheduler.shutdownNow();
        InnerClient client = active.getAndSet(null);
        if (client != null) {
            try {
                client.closeBlocking();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    public boolean isConnected() {
        InnerClient client = active.get();
        return client != null && client.isOpen();
    }

    private void open() {
        closeStale(active.getAndSet(null));
        pendingReconnect = null;
        InnerClient client = new InnerClient(URI.create(url));
        active.set(client);
        boolean connected;
        try {
            connected = client.connectBlocking(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            running.set(false);
            closeStale(client);
            return;
        } catch (RuntimeException exception) {
            log.warn("rosbridge connect failed: {}", exception.getMessage());
            scheduleReconnect();
            return;
        }
        if (!connected && !client.isClosed()) {
            // onClose 还没来（连接挂死而非失败）：主动关死链触发 onClose 重连；
            // 若因竞态 onClose 与这里双重排程，由 pendingReconnect 去重
            closeStale(client);
            scheduleReconnect();
        }
    }

    // 重连前必须显式关旧连接：弱网下 TCP 死链要 15~30 分钟才被服务端回收，僵尸连接堆积会拖死 rosbridge
    private void closeStale(InnerClient stale) {
        if (stale == null) {
            return;
        }
        try {
            stale.close();
        } catch (RuntimeException exception) {
            log.debug("stale rosbridge client close failed: {}", exception.getMessage());
        }
    }

    private void onInnerOpen(InnerClient sender) {
        if (active.get() != sender) {
            sender.close();
            return;
        }
        log.info("rosbridge connected: {}", url);
        new ArrayList<>(advertisements.values()).forEach(this::sendAdvertise);
        new ArrayList<>(subscriptions.values()).forEach(this::sendSubscribe);
        flushPendingOps();
        handlers.forEach(RosbridgeHandler::onConnected);
    }

    private void onInnerClose(InnerClient sender, int statusCode, String reason) {
        if (active.get() != sender) {
            log.info("stale rosbridge connection closed: code={}, reason={}", statusCode, reason);
            return;
        }
        log.info("rosbridge disconnected: code={}, reason={}", statusCode, reason);
        handlers.forEach(handler -> handler.onDisconnected(statusCode, reason == null ? "" : reason));
        scheduleReconnect();
    }

    private void flushPendingOps() {
        JsonNode buffered;
        while ((buffered = pendingOps.poll()) != null) {
            send(buffered);
        }
    }

    private void onInnerMessage(String raw) {
        try {
            JsonNode message = assembler.add(raw);
            if (message != null) {
                RosbridgeMessageLog.inbound(message, raw.length());
                for (RosbridgeHandler handler : handlers) {
                    try {
                        handler.onMessage(message);
                    } catch (Exception handlerException) {
                        log.warn("handler {} failed on message: {}", handler.getClass().getSimpleName(),
                                handlerException.getMessage());
                    }
                }
            }
        } catch (Exception exception) {
            log.warn("failed to process rosbridge message: {}", exception.getMessage());
            handlers.forEach(handler -> handler.onError(exception));
        }
    }

    private void scheduleReconnect() {
        if (!running.get()) {
            return;
        }
        // 已有待执行的重连任务则不重复排（超时主动 close 与 onClose 的竞态会双触发）
        if (pendingReconnect != null && !pendingReconnect.isDone()) {
            return;
        }
        pendingReconnect = reconnectScheduler.schedule(this::open, reconnectDelayMs, TimeUnit.MILLISECONDS);
    }

    private void sendSubscribe(Subscription subscription) {
        ObjectNode operation = MAPPER.createObjectNode();
        operation.put("op", "subscribe");
        operation.put("id", "sub-" + subscription.topic() + "-" + subscriptionSequence.incrementAndGet());
        operation.put("topic", subscription.topic());
        if (subscription.type() != null && !subscription.type().isBlank()) {
            operation.put("type", subscription.type());
        }
        if (subscription.throttleMs() > 0) {
            operation.put("throttle_rate", subscription.throttleMs());
        }
        operation.put("queue_length", 1);
        if (subscription.fragmentSize() > 0) {
            operation.put("fragment_size", subscription.fragmentSize());
        }
        if (subscription.transientLocal()) {
            ObjectNode qos = operation.putObject("qos");
            qos.put("durability", "transient_local");
            qos.put("reliability", "reliable");
        }
        send(operation);
    }

    private void sendAdvertise(Advertisement advertisement) {
        ObjectNode operation = MAPPER.createObjectNode();
        operation.put("op", "advertise");
        operation.put("id", "adv-" + advertisement.topic());
        operation.put("topic", advertisement.topic());
        operation.put("type", advertisement.type());
        send(operation);
    }

    private final class InnerClient extends WebSocketClient {

        private InnerClient(URI serverUri) {
            super(serverUri);
        }

        @Override
        public void onOpen(ServerHandshake handshake) {
            RosbridgeClient.this.onInnerOpen(this);
        }

        @Override
        public void onMessage(String message) {
            RosbridgeClient.this.onInnerMessage(message);
        }

        @Override
        public void onMessage(ByteBuffer bytes) {
            // rosbridge JSON 模式下不会出现二进制帧（CBOR 模式未启用）
            log.debug("ignore binary frame, {} bytes", bytes.remaining());
        }

        @Override
        public void onClose(int statusCode, String reason, boolean remote) {
            RosbridgeClient.this.onInnerClose(this, statusCode, reason);
        }

        @Override
        public void onError(Exception exception) {
            if (exception != null) {
                log.warn("rosbridge transport error: {}", exception.getMessage());
                handlers.forEach(handler -> handler.onError(exception));
            }
        }
    }

    private record Subscription(String topic, String type, int throttleMs, int fragmentSize,
                                 boolean transientLocal) {
    }

    private record Advertisement(String topic, String type) {
    }
}
