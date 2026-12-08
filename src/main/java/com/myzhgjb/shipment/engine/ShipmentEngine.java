package com.myzhgjb.shipment.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.myzhgjb.shipment.approval.ApprovalGate;
import com.myzhgjb.shipment.approval.PendingApproval;
import com.myzhgjb.shipment.audit.AuditService;
import com.myzhgjb.shipment.checkpoint.Checkpoint;
import com.myzhgjb.shipment.checkpoint.CheckpointStore;
import com.myzhgjb.shipment.checkpoint.ShipmentCodec;
import com.myzhgjb.shipment.domain.Carrier;
import com.myzhgjb.shipment.domain.Shipment;
import com.myzhgjb.shipment.domain.TrackEvent;
import com.myzhgjb.shipment.idempotency.IdempotencyService;
import com.myzhgjb.shipment.statemachine.ShipmentState;
import jakarta.annotation.PostConstruct;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 物流跟踪引擎。
 *
 * <p>一条跨境运单会跑好几天，中间要处理四类问题：</p>
 * <ol>
 *   <li><b>状态码不一致</b>：不同承运商说不同的话，先归一化到 7 个统一状态；</li>
 *   <li><b>重复推送</b>：承运商重试导致同一节点多次上报，按 dedupKey 去重；</li>
 *   <li><b>长周期停滞</b>：48 小时没更新自动转异常，而不是等客户来问；</li>
 *   <li><b>通知风暴</b>：同一节点只通知一次，避免客户被刷屏。</li>
 * </ol>
 */
@Service
public class ShipmentEngine {

    /** 超时判定阈值：48 小时无更新 */
    public static final Duration STALE_THRESHOLD = Duration.ofHours(48);

    private final Map<String, Shipment> shipments = new ConcurrentHashMap<>();

    private final CheckpointStore checkpointStore;
    private final IdempotencyService idempotency;
    private final ApprovalGate approvalGate;
    private final AuditService audit;
    private final ObjectMapper mapper = new ObjectMapper();

    public ShipmentEngine(CheckpointStore checkpointStore,
                          IdempotencyService idempotency,
                          ApprovalGate approvalGate,
                          AuditService audit) {
        this.checkpointStore = checkpointStore;
        this.idempotency = idempotency;
        this.approvalGate = approvalGate;
        this.audit = audit;
    }

    @PostConstruct
    public void recoverUnfinished() {
        for (String runId : checkpointStore.listRuns()) {
            Optional<Checkpoint> last = checkpointStore.loadLatest(runId);
            if (last.isEmpty()) {
                continue;
            }
            try {
                @SuppressWarnings("unchecked")
                Map<String, Object> payload = mapper.readValue(last.get().payload(), Map.class);
                Shipment s = ShipmentCodec.decode(payload);
                if (!s.getState().isTerminal()) {
                    shipments.putIfAbsent(s.getId(), s);
                }
            } catch (Exception e) {
                System.err.println("[恢复] 检查点解析失败 run=" + runId + " : " + e.getMessage());
            }
        }
    }

    // ---------------------------------------------------------------- 建单与轨迹

    public Shipment create(String trackingNo, String carrierCode, String origin, String destination) {
        String id = "SHP-" + System.currentTimeMillis() % 1_000_000
                + "-" + (int) (Math.random() * 900 + 100);
        Shipment s = new Shipment(id,
                trackingNo == null || trackingNo.isBlank() ? "TN" + (System.currentTimeMillis() % 100000000) : trackingNo,
                Carrier.of(carrierCode),
                origin == null || origin.isBlank() ? "中国深圳" : origin,
                destination == null || destination.isBlank() ? "美国洛杉矶" : destination);
        s.setRunId("RUN-" + id);
        shipments.put(id, s);
        checkpoint(s, "created");
        audit.record(id, "create", "物流系统", "create",
                "创建运单 " + s.getTrackingNo() + "（" + s.getCarrier().label() + "）"
                        + s.getOrigin() + " → " + s.getDestination(), 0, "ok");
        return s;
    }

    /**
     * 推送一条承运商轨迹。
     *
     * <p>四步处理：归一化 → 去重 → 状态流转/异常判定 → 通知 + 落检查点。
     * 任何一步不通过都会给出明确原因，而不是静默丢弃。</p>
     */
    public Map<String, Object> pushEvent(String id, String rawCode, String location, String atText) {
        Shipment s = require(id);
        synchronized (s) {
            Map<String, Object> m = new LinkedHashMap<>();
            ShipmentState target = s.getCarrier().normalize(rawCode);
            if (target == null) {
                audit.record(id, "track", "承运商", "unknown_code",
                        "未知状态码 " + rawCode + "，已忽略（不猜测）", 0, "ignored");
                m.put("accepted", false);
                m.put("message", "未知状态码 " + rawCode + "，已忽略");
                m.put("shipment", s.toView());
                return m;
            }
            if (s.getState() == ShipmentState.DELIVERED) {
                m.put("accepted", false);
                m.put("message", "运单已签收，后续轨迹不再处理");
                m.put("shipment", s.toView());
                return m;
            }

            Instant at = parseInstant(atText, Instant.now());
            String dedupKey = s.getCarrier().name() + "|" + target.name() + "|"
                    + at.truncatedTo(java.time.temporal.ChronoUnit.MINUTES) + "|" + (location == null ? "" : location);
            if (s.hasDedupKey(dedupKey)) {
                audit.record(id, "track", "承运商", "duplicate_event",
                        "节点 " + target.label() + " @ " + location + " 重复推送，已去重", 0, "skipped");
                m.put("accepted", false);
                m.put("duplicated", true);
                m.put("message", "同一节点重复推送，已去重");
                m.put("shipment", s.toView());
                return m;
            }

            ShipmentState before = s.getState();
            boolean backward = target != ShipmentState.EXCEPTION
                    && before != ShipmentState.EXCEPTION
                    && target.rank() >= 0 && target.rank() < before.rank();

            s.addEvent(new TrackEvent(s.getCarrier().name(), rawCode, target.name(),
                    location == null ? "" : location, at, dedupKey));

            // 先算出这一步的检查点名，落盘统一放到"状态+通知"都完成之后，
            // 否则恢复时会丢掉最后一条通知记录（检查点快照必须自洽）。
            String step;
            if (backward) {
                enterException(s, "路由异常：状态从 " + before.label() + " 回退到 " + target.label());
                step = "exception_route";
                audit.record(id, "track", "承运商", "route_anomaly",
                        "状态回退 " + before.label() + " → " + target.label() + "，已转异常", 0, "exception");
            } else if (target == ShipmentState.EXCEPTION) {
                enterException(s, "承运商上报异常码 " + rawCode);
                step = "exception_carrier";
                audit.record(id, "track", "承运商", "carrier_exception",
                        "承运商上报异常码 " + rawCode, 0, "exception");
            } else if (before != target) {
                s.moveTo(target);
                if (target == ShipmentState.DELIVERED) {
                    s.setDeliveredAt(at);
                }
                if (before == ShipmentState.EXCEPTION) {
                    s.setResolutionPlan("异常恢复，继续运输");
                }
                step = "event_" + target.name();
                audit.record(id, "track", "承运商", "advance",
                        before.label() + " → " + target.label() + " @ " + location, 0, "ok");
            } else {
                step = "event_same_state";
                audit.record(id, "track", "承运商", "same_state",
                        "状态未变化（" + target.label() + "），仅记录轨迹 @ " + location, 0, "ok");
            }

            s.setLastUpdateAt(at);
            s.recomputeEta();
            boolean notified = notifyLedger(s, "短信+APP");
            if (notified) {
                audit.record(id, "notify", "通知服务", "notify",
                        "已向客户推送「" + s.getState().label() + "」节点通知", 0, "ok");
            }
            checkpoint(s, step);

            m.put("accepted", true);
            m.put("notified", notified);
            m.put("state", s.getState().name());
            m.put("shipment", s.toView());
            return m;
        }
    }

    /**
     * 客户通知走幂等账本：同一个「运单 + 节点」只真实发送一次。
     *
     * <p>和 {@link Shipment#notifyOnce} 的区别：notifyOnce 只在内存里去重，
     * 进程被强杀后内存没了就可能再发一次；账本是落盘的，
     * 崩在"已发送、未记账"之间时会先用对账函数确认，而不是直接重发。</p>
     */
    private boolean notifyLedger(Shipment s, String channel) {
        String key = idempotency.key("notify:" + s.getId() + ":" + s.getState().name(), s.getTrackingNo());
        return idempotency.execute(key,
                () -> s.notifyOnce(channel),
                Object::toString,
                Boolean::parseBoolean,
                () -> s.notifiedFor(s.getState()) ? Boolean.FALSE : null);
    }

    private void enterException(Shipment s, String reason) {
        if (s.getState() != ShipmentState.EXCEPTION) {
            s.setPreviousState(s.getState().name());
            s.moveTo(ShipmentState.EXCEPTION);
        }
        s.setExceptionReason(reason);
    }

    /**
     * 推进一程：按当前状态挑一个该承运商的原始码推一条轨迹。
     * 演示用，等价于承运商真的推了一条。
     */
    public Map<String, Object> simulateAdvance(String id, String location) {
        Shipment s = require(id);
        ShipmentState next = switch (s.getState()) {
            case CREATED -> ShipmentState.PICKED_UP;
            case PICKED_UP -> ShipmentState.IN_TRANSIT;
            case IN_TRANSIT -> ShipmentState.CUSTOMS;
            case CUSTOMS -> ShipmentState.OUT_FOR_DELIVERY;
            case OUT_FOR_DELIVERY -> ShipmentState.DELIVERED;
            default -> null;
        };
        if (next == null) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("accepted", false);
            m.put("message", "当前状态 " + s.getState().label() + " 无法继续推进");
            m.put("shipment", s.toView());
            return m;
        }
        String raw = s.getCarrier().codeMap().entrySet().stream()
                .filter(e -> e.getValue().equals(next.name()))
                .map(Map.Entry::getKey)
                .findFirst()
                .orElse(next.name());
        String loc = location == null || location.isBlank() ? defaultLocation(next) : location;
        return pushEvent(id, raw, loc, Instant.now().toString());
    }

    private String defaultLocation(ShipmentState state) {
        return switch (state) {
            case PICKED_UP -> "深圳分拨中心";
            case IN_TRANSIT -> "香港中转站";
            case CUSTOMS -> "洛杉矶清关中心";
            case OUT_FOR_DELIVERY -> "洛杉矶末端网点";
            case DELIVERED -> "收件人地址";
            default -> "未知";
        };
    }

    /**
     * 停滞扫描：超过 48 小时无更新的在途运单自动转异常并通知客户。
     * 时间由调用方传入，测试里可以直接构造"两天后"。
     */
    public Map<String, Object> detectStale(Instant now) {
        int count = 0;
        List<String> ids = new ArrayList<>();
        for (Shipment s : shipments.values()) {
            synchronized (s) {
                if (s.getState() == ShipmentState.DELIVERED || s.getState() == ShipmentState.EXCEPTION) {
                    continue;
                }
                long hours = s.hoursSinceUpdate(now);
                if (hours < STALE_THRESHOLD.toHours()) {
                    continue;
                }
                enterException(s, "超过 48 小时无轨迹更新（已 " + hours + " 小时）");
                notifyLedger(s, "短信+APP");
                checkpoint(s, "exception_stale");
                audit.record(s.getId(), "monitor", "监控任务", "stale_exception",
                        "已 " + hours + " 小时无更新，自动转异常并通知客户", 0, "exception");
                count++;
                ids.add(s.getId());
            }
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("now", now.toString());
        m.put("marked", count);
        m.put("shipmentIds", ids);
        return m;
    }

    // ---------------------------------------------------------------- 异常处理（审批门禁）

    /**
     * 提交异常处理方案。方案涉及改派/退回等成本动作，必须主管确认。
     */
    public Map<String, Object> requestResolution(String id, String plan, String operator) {
        Shipment s = require(id);
        synchronized (s) {
            if (s.getState() != ShipmentState.EXCEPTION) {
                throw new IllegalStateException("当前状态 " + s.getState().label() + " 不是异常，无需处理");
            }
            if (s.getPendingApprovalId() != null) {
                throw new IllegalStateException("已有待审批的处理方案: " + s.getPendingApprovalId());
            }
            PendingApproval ap = approvalGate.request(id, "resolve:" + plan,
                    "运单 " + s.getTrackingNo() + " 异常处理方案：" + plan
                            + "（异常原因：" + s.getExceptionReason() + "）",
                    "物流主管", 0, checkpointStore.count(s.getRunId()) + 1);
            s.setPendingApprovalId(ap.getApprovalId());
            s.setResolutionPlan(plan);
            checkpoint(s, "resolution_pending");
            audit.record(id, "exception", operator, "request_resolution",
                    "提交处理方案：" + plan + "（" + ap.getApprovalId() + "）", 0, "pending");
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("shipment", s.toView());
            m.put("approval", ap.toView());
            return m;
        }
    }

    public Map<String, Object> approveResolution(String approvalId, String operator, String comment) {
        PendingApproval ap = approvalGate.get(approvalId);
        if (!ap.isPending()) {
            throw new IllegalStateException("该审批已处理，不能重复决策");
        }
        Shipment s = loadOrGet(ap.getSubjectId());
        synchronized (s) {
            approvalGate.approve(approvalId, operator, comment);
            s.setPendingApprovalId(null);
            ShipmentState back = ShipmentState.OUT_FOR_DELIVERY;
            if (s.getPreviousState() != null) {
                try {
                    back = ShipmentState.valueOf(s.getPreviousState());
                } catch (IllegalArgumentException ignore) {
                    // 回退目标非法就按派送中处理
                }
            }
            s.moveTo(back);
            s.setExceptionReason(null);
            s.setResolutionPlan(s.getResolutionPlan() + "（已批准，恢复" + back.label() + "）");
            s.recomputeEta();
            checkpoint(s, "exception_resolved");
            audit.record(s.getId(), "exception", operator, "approve_resolution",
                    "处理方案已批准，运单恢复 " + back.label(), 0, "ok");
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("shipment", s.toView());
            m.put("approval", ap.toView());
            return m;
        }
    }

    public Map<String, Object> rejectResolution(String approvalId, String operator, String comment) {
        PendingApproval ap = approvalGate.get(approvalId);
        if (!ap.isPending()) {
            throw new IllegalStateException("该审批已处理，不能重复决策");
        }
        Shipment s = loadOrGet(ap.getSubjectId());
        synchronized (s) {
            approvalGate.reject(approvalId, operator, comment);
            s.setPendingApprovalId(null);
            checkpoint(s, "resolution_rejected");
            audit.record(s.getId(), "exception", operator, "reject_resolution",
                    "处理方案被驳回：" + (comment == null ? "" : comment), 0, "rejected");
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("shipment", s.toView());
            return m;
        }
    }

    // ---------------------------------------------------------------- 崩溃与恢复

    public Map<String, Object> simulateCrash(String id) {
        Shipment s = require(id);
        int seq = checkpointStore.count(s.getRunId());
        shipments.remove(id);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("crashed", true);
        m.put("checkpointSeq", seq);
        m.put("memoryPurged", true);
        return m;
    }

    public Shipment resume(String id) {
        Shipment s = shipments.get(id);
        if (s == null) {
            s = loadFromDisk(id);
            shipments.put(id, s);
            audit.record(id, "recover", "system", "load_checkpoint",
                    "内存上下文丢失，已从检查点重建（第 " + checkpointStore.count(s.getRunId()) + " 条）", 0, "ok");
        }
        return s;
    }

    private Shipment loadFromDisk(String id) {
        String runId = "RUN-" + id;
        Optional<Checkpoint> last = checkpointStore.loadLatest(runId);
        if (last.isEmpty()) {
            throw new IllegalArgumentException("找不到该运单的检查点: " + id);
        }
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> payload = mapper.readValue(last.get().payload(), Map.class);
            return ShipmentCodec.decode(payload);
        } catch (Exception e) {
            throw new IllegalStateException("检查点解析失败: " + e.getMessage(), e);
        }
    }

    private Shipment loadOrGet(String id) {
        Shipment s = shipments.get(id);
        if (s == null) {
            s = loadFromDisk(id);
            shipments.put(id, s);
        }
        return s;
    }

    // ---------------------------------------------------------------- 查询

    public Shipment require(String id) {
        Shipment s = shipments.get(id);
        if (s == null) {
            throw new IllegalArgumentException("运单不存在: " + id);
        }
        return s;
    }

    public List<Shipment> list() {
        return shipments.values().stream()
                .sorted(Comparator.comparing(Shipment::getCreatedAt).reversed())
                .toList();
    }

    public List<Map<String, Object>> listViews() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (Shipment s : list()) {
            list.add(s.toView());
        }
        return list;
    }

    public List<Map<String, Object>> checkpointsOf(String id) {
        return checkpointStore.loadAll("RUN-" + id).stream()
                .map(cp -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("seq", cp.seq());
                    m.put("step", cp.step());
                    m.put("state", cp.state());
                    m.put("createdAt", cp.createdAt());
                    return m;
                }).toList();
    }

    /** 承运商对比：件数、异常数、签收数、时效系数 */
    public List<Map<String, Object>> carrierStats() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (Carrier c : Carrier.values()) {
            List<Shipment> ofCarrier = shipments.values().stream()
                    .filter(s -> s.getCarrier() == c).toList();
            long exceptions = ofCarrier.stream()
                    .filter(s -> s.getState() == ShipmentState.EXCEPTION).count();
            long delivered = ofCarrier.stream()
                    .filter(s -> s.getState() == ShipmentState.DELIVERED).count();
            double avgRemaining = ofCarrier.stream()
                    .filter(s -> s.getState() != ShipmentState.DELIVERED)
                    .mapToDouble(Shipment::remainingDays).average().orElse(0);

            Map<String, Object> m = new LinkedHashMap<>(c.toView());
            m.put("shipments", ofCarrier.size());
            m.put("exceptions", exceptions);
            m.put("delivered", delivered);
            m.put("avgRemainingDays", Math.round(avgRemaining * 10) / 10.0);
            list.add(m);
        }
        return list;
    }

    public Map<String, Object> dashboard() {
        List<Shipment> all = list();
        long inTransit = all.stream()
                .filter(s -> s.getState() != ShipmentState.DELIVERED
                        && s.getState() != ShipmentState.EXCEPTION).count();
        long exceptions = all.stream().filter(s -> s.getState() == ShipmentState.EXCEPTION).count();
        LocalDate today = LocalDate.now(ZoneId.systemDefault());
        long deliveredToday = all.stream()
                .filter(s -> s.getDeliveredAt() != null)
                .filter(s -> s.getDeliveredAt().atZone(ZoneId.systemDefault()).toLocalDate().equals(today))
                .count();
        double avgRemaining = all.stream()
                .filter(s -> s.getState() != ShipmentState.DELIVERED)
                .mapToDouble(Shipment::remainingDays).average().orElse(0);
        long notifications = all.stream().mapToLong(s -> s.getNotifications().size()).sum();

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("totalShipments", all.size());
        m.put("inTransit", inTransit);
        m.put("exceptions", exceptions);
        m.put("deliveredToday", deliveredToday);
        m.put("avgRemainingDays", Math.round(avgRemaining * 10) / 10.0);
        m.put("notifications", notifications);
        m.put("pendingApprovals", approvalGate.listPending().size());
        m.put("checkpointRuns", checkpointStore.listRuns().size());
        m.put("ledgerDone", idempotency.doneCount());
        m.put("events", audit.viewEvents(null));
        return m;
    }

    public void resetAll() {
        for (Shipment s : shipments.values()) {
            checkpointStore.clear(s.getRunId());
        }
        shipments.clear();
        approvalGate.reset();
        idempotency.reset();
        audit.reset();
    }

    private void checkpoint(Shipment s, String step) {
        s.setLastCompletedStep(step);
        long seq = checkpointStore.count(s.getRunId()) + 1;
        checkpointStore.append(s.getRunId(), seq, step, s.getState().name(), s.toView());
    }

    private static Instant parseInstant(String text, Instant fallback) {
        if (text == null || text.isBlank()) {
            return fallback;
        }
        try {
            return Instant.parse(text.trim());
        } catch (RuntimeException e) {
            try {
                return java.time.LocalDateTime.parse(text.trim().replace(' ', 'T'),
                        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm"))
                        .atZone(ZoneId.systemDefault()).toInstant();
            } catch (RuntimeException ignore) {
                return fallback;
            }
        }
    }
}
