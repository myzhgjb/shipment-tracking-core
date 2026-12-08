package com.myzhgjb.shipment.domain;

import com.myzhgjb.shipment.statemachine.ShipmentState;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 运单聚合根。
 *
 * <p>它承载一条跨境长任务的完整上下文：轨迹节点、通知记录、异常原因、ETA 预测。
 * 三个关键设计：</p>
 * <ol>
 *   <li><b>去重</b>：每条轨迹带 dedupKey，同一节点重复推送不会进时间线；</li>
 *   <li><b>通知幂等</b>：每个统一状态只通知一次，客户不会被同一条消息刷屏；</li>
 *   <li><b>ETA</b>：剩余天数 = 各段标准耗时 × 承运商时效系数，随状态推进递减。</li>
 * </ol>
 */
public class Shipment {

    /** 各段的基准耗时（天），用于 ETA 预测 */
    private static final Map<ShipmentState, Double> SEGMENT_DAYS = Map.of(
            ShipmentState.CREATED, 4.0,
            ShipmentState.PICKED_UP, 3.0,
            ShipmentState.IN_TRANSIT, 2.0,
            ShipmentState.CUSTOMS, 1.5,
            ShipmentState.OUT_FOR_DELIVERY, 0.5,
            ShipmentState.DELIVERED, 0.0,
            ShipmentState.EXCEPTION, 3.0);

    /** 一条客户通知 */
    public static class Notification {
        private final String state;
        private final String channel;
        private final String idempotencyKey;
        private final Instant at;

        public Notification(String state, String channel, String idempotencyKey, Instant at) {
            this.state = state;
            this.channel = channel;
            this.idempotencyKey = idempotencyKey;
            this.at = at;
        }

        public String getState() { return state; }
        public String getChannel() { return channel; }
        public String getIdempotencyKey() { return idempotencyKey; }
        public Instant getAt() { return at; }

        public Map<String, Object> toView() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("state", state);
            m.put("stateLabel", ShipmentState.valueOf(state).label());
            m.put("channel", channel);
            m.put("idempotencyKey", idempotencyKey);
            m.put("at", at.toString());
            return m;
        }
    }

    private final String id;
    private final String trackingNo;
    private final Carrier carrier;
    private final String origin;
    private final String destination;
    private final Instant createdAt = Instant.now();

    private ShipmentState state = ShipmentState.CREATED;
    private Instant updatedAt = Instant.now();

    private String runId;
    private String lastCompletedStep;
    private String exceptionReason;
    private String previousState;
    private String pendingApprovalId;
    private String resolutionPlan;

    private Instant lastUpdateAt = Instant.now();
    private Instant etaAt;
    private Instant deliveredAt;

    private final List<TrackEvent> events = new ArrayList<>();
    private final List<Notification> notifications = new ArrayList<>();

    public Shipment(String id, String trackingNo, Carrier carrier, String origin, String destination) {
        this.id = id;
        this.trackingNo = trackingNo;
        this.carrier = carrier;
        this.origin = origin;
        this.destination = destination;
        recomputeEta();
    }

    public String getId() { return id; }
    public String getTrackingNo() { return trackingNo; }
    public Carrier getCarrier() { return carrier; }
    public String getOrigin() { return origin; }
    public String getDestination() { return destination; }
    public Instant getCreatedAt() { return createdAt; }
    public ShipmentState getState() { return state; }
    public Instant getUpdatedAt() { return updatedAt; }
    public String getRunId() { return runId; }
    public void setRunId(String runId) { this.runId = runId; }
    public String getLastCompletedStep() { return lastCompletedStep; }
    public void setLastCompletedStep(String step) { this.lastCompletedStep = step; }
    public String getExceptionReason() { return exceptionReason; }
    public void setExceptionReason(String reason) { this.exceptionReason = reason; }
    public String getPreviousState() { return previousState; }
    public void setPreviousState(String s) { this.previousState = s; }
    public String getPendingApprovalId() { return pendingApprovalId; }
    public void setPendingApprovalId(String id) { this.pendingApprovalId = id; }
    public String getResolutionPlan() { return resolutionPlan; }
    public void setResolutionPlan(String plan) { this.resolutionPlan = plan; }
    public Instant getLastUpdateAt() { return lastUpdateAt; }
    public void setLastUpdateAt(Instant at) { this.lastUpdateAt = at; }
    public Instant getEtaAt() { return etaAt; }
    public void setEtaAt(Instant at) { this.etaAt = at; }
    public Instant getDeliveredAt() { return deliveredAt; }
    public void setDeliveredAt(Instant at) { this.deliveredAt = at; }
    public List<TrackEvent> getEvents() { return events; }
    public List<Notification> getNotifications() { return notifications; }

    public void moveTo(ShipmentState next) {
        this.state = this.state.requireTransitionTo(next);
        this.updatedAt = Instant.now();
    }

    public void restoreState(ShipmentState restored) {
        this.state = restored;
        this.updatedAt = Instant.now();
    }

    public boolean hasDedupKey(String key) {
        return events.stream().anyMatch(e -> e.getDedupKey().equals(key));
    }

    public void addEvent(TrackEvent event) {
        events.add(event);
        this.lastUpdateAt = event.getAt();
        if (event.getAt().isAfter(updatedAt)) {
            this.updatedAt = event.getAt();
        }
    }

    /**
     * 同一状态只通知一次。返回 true 表示本次真的发了通知。
     */
    public boolean notifyOnce(String channel) {
        String key = "notify:" + id + ":" + state.name();
        boolean exists = notifications.stream().anyMatch(n -> n.getIdempotencyKey().equals(key));
        if (exists) {
            return false;
        }
        notifications.add(new Notification(state.name(), channel, key, Instant.now()));
        return true;
    }

    public boolean notifiedFor(ShipmentState s) {
        String key = "notify:" + id + ":" + s.name();
        return notifications.stream().anyMatch(n -> n.getIdempotencyKey().equals(key));
    }

    /** 剩余天数 = 当前段的基准耗时 × 承运商系数 */
    public double remainingDays() {
        double base = SEGMENT_DAYS.getOrDefault(state, 2.0);
        return Math.round(base * carrier.timeFactor() * 10) / 10.0;
    }

    /** ETA = 最近更新时间 + 剩余天数 */
    public void recomputeEta() {
        if (state == ShipmentState.DELIVERED) {
            this.etaAt = deliveredAt == null ? Instant.now() : deliveredAt;
            return;
        }
        long seconds = (long) (remainingDays() * 24 * 3600);
        this.etaAt = lastUpdateAt.plusSeconds(seconds);
    }

    public Long hoursSinceUpdate(Instant now) {
        return Duration.between(lastUpdateAt, now).toHours();
    }

    public Map<String, Object> toView() {
        Instant now = Instant.now();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("trackingNo", trackingNo);
        m.put("carrier", carrier.name());
        m.put("carrierLabel", carrier.label());
        m.put("timeFactor", carrier.timeFactor());
        m.put("origin", origin);
        m.put("destination", destination);
        m.put("state", state.name());
        m.put("stateLabel", state.label());
        m.put("createdAt", createdAt.toString());
        m.put("updatedAt", updatedAt.toString());
        m.put("runId", runId);
        m.put("lastCompletedStep", lastCompletedStep);
        m.put("exceptionReason", exceptionReason);
        m.put("previousState", previousState);
        m.put("pendingApprovalId", pendingApprovalId);
        m.put("resolutionPlan", resolutionPlan);
        m.put("lastUpdateAt", lastUpdateAt.toString());
        m.put("etaAt", etaAt == null ? null : etaAt.toString());
        m.put("deliveredAt", deliveredAt == null ? null : deliveredAt.toString());
        m.put("remainingDays", remainingDays());
        m.put("hoursSinceUpdate", hoursSinceUpdate(now));
        m.put("eventCount", events.size());
        m.put("notifications", notifications.stream().map(Notification::toView).toList());
        m.put("notificationCount", notifications.size());
        m.put("events", events.stream().map(TrackEvent::toView).toList());

        // 路由条：正常链路的 6 个节点 + 是否已到达
        List<Map<String, Object>> nodes = new ArrayList<>();
        int currentRank = state.rank();
        if (currentRank < 0 && previousState != null) {
            // 异常态没有正常链路序号，用"异常前状态"表示已经走到哪一段
            try {
                currentRank = ShipmentState.valueOf(previousState).rank();
            } catch (IllegalArgumentException ignore) {
                currentRank = -1;
            }
        }
        for (ShipmentState s : List.of(ShipmentState.CREATED, ShipmentState.PICKED_UP,
                ShipmentState.IN_TRANSIT, ShipmentState.CUSTOMS,
                ShipmentState.OUT_FOR_DELIVERY, ShipmentState.DELIVERED)) {
            Map<String, Object> node = new LinkedHashMap<>();
            node.put("state", s.name());
            node.put("label", s.label());
            node.put("reached", currentRank >= s.rank());
            node.put("current", state == s);
            node.put("exceptional", false);
            nodes.add(node);
        }
        if (state == ShipmentState.EXCEPTION) {
            Map<String, Object> node = new LinkedHashMap<>();
            node.put("state", ShipmentState.EXCEPTION.name());
            node.put("label", ShipmentState.EXCEPTION.label());
            node.put("reached", true);
            node.put("current", true);
            node.put("exceptional", true);
            nodes.add(node);
        }
        m.put("routeNodes", nodes);
        return m;
    }
}
