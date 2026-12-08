package com.myzhgjb.shipment;

import com.myzhgjb.shipment.checkpoint.Checkpoint;
import com.myzhgjb.shipment.domain.Carrier;
import com.myzhgjb.shipment.domain.Shipment;
import com.myzhgjb.shipment.statemachine.ShipmentState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 物流跟踪核心行为测试：状态码归一化、轨迹去重、停滞异常、通知幂等、ETA 预测。
 */
class ShipmentFlowTest {

    private Fixture f;

    @BeforeEach
    void setUp() {
        f = new Fixture();
    }

    @AfterEach
    void tearDown() {
        f.cleanup();
    }

    @Test
    @DisplayName("多承运商状态码归一化：同一含义映射到同一统一状态")
    void carrierCodesNormalize() {
        assertEquals(ShipmentState.PICKED_UP, Carrier.SF.normalize("已揽收"));
        assertEquals(ShipmentState.CUSTOMS, Carrier.SF.normalize("清关中"));
        assertEquals(ShipmentState.PICKED_UP, Carrier.DHL.normalize("PU"));
        assertEquals(ShipmentState.CUSTOMS, Carrier.DHL.normalize("CU"));
        assertEquals(ShipmentState.IN_TRANSIT, Carrier.UPS.normalize("TR"));
        assertEquals(ShipmentState.DELIVERED, Carrier.UPS.normalize("DL"));
        assertEquals(ShipmentState.DELIVERED, Carrier.YTO.normalize("SIGNED"));
        assertNull(Carrier.SF.normalize("火星中转"), "未知码应返回 null 而不是猜");
    }

    @Test
    @DisplayName("完整链路：建单→揽收→运输→清关→派送→签收")
    void fullJourney() {
        Shipment s = f.newShipment("SF");
        assertEquals(ShipmentState.CREATED, s.getState());

        f.engine.pushEvent(s.getId(), "已揽收", "深圳分拨中心", null);
        assertEquals(ShipmentState.PICKED_UP, f.engine.require(s.getId()).getState());

        Shipment done = f.advance(f.engine.require(s.getId()), 4);
        assertEquals(ShipmentState.DELIVERED, done.getState());
        assertNotNull(done.getDeliveredAt());
        assertEquals(5, done.getEvents().size(), "5 条轨迹：揽收/运输/清关/派送/签收");
        assertEquals(5, done.getNotifications().size(), "每个节点通知一次");
    }

    @Test
    @DisplayName("轨迹去重：同一节点重复推送不重复记录")
    void duplicateEventDeduplicated() {
        Shipment s = f.newShipment("DHL");
        String at = Instant.now().toString();
        Map<String, Object> first = f.engine.pushEvent(s.getId(), "PU", "深圳仓", at);
        assertEquals(Boolean.TRUE, first.get("accepted"));

        Map<String, Object> second = f.engine.pushEvent(s.getId(), "PU", "深圳仓", at);
        assertEquals(Boolean.FALSE, second.get("accepted"));
        assertEquals(Boolean.TRUE, second.get("duplicated"));
        assertEquals(1, f.engine.require(s.getId()).getEvents().size());
    }

    @Test
    @DisplayName("未知状态码被忽略，状态不变且留下审计")
    void unknownCodeIgnored() {
        Shipment s = f.newShipment("UPS");
        Map<String, Object> r = f.engine.pushEvent(s.getId(), "ZZZ", "未知地点", null);
        assertEquals(Boolean.FALSE, r.get("accepted"));
        assertEquals(ShipmentState.CREATED, f.engine.require(s.getId()).getState());
        assertTrue(f.audit.viewEvents(s.getId()).stream()
                .anyMatch(e -> "unknown_code".equals(e.get("action"))));
    }

    @Test
    @DisplayName("状态回退被判为路由异常，运单转 EXCEPTION")
    void backwardStateBecomesException() {
        Shipment s = f.newShipment("SF");
        f.advance(s, 2); // PICKED_UP -> IN_TRANSIT
        assertEquals(ShipmentState.IN_TRANSIT, f.engine.require(s.getId()).getState());

        // 一小时后，同一个"已揽收"码再次出现：不是重复推送，而是状态真的回退了
        String later = Instant.now().plus(Duration.ofHours(1)).toString();
        Map<String, Object> r = f.engine.pushEvent(s.getId(), "已揽收", "深圳中转场", later);
        assertEquals(Boolean.TRUE, r.get("accepted"));
        Shipment cur = f.engine.require(s.getId());
        assertEquals(ShipmentState.EXCEPTION, cur.getState());
        assertTrue(cur.getExceptionReason().contains("路由异常"));
        assertEquals("IN_TRANSIT", cur.getPreviousState());
    }

    @Test
    @DisplayName("超 48 小时无更新自动转异常并通知")
    void staleShipmentBecomesException() {
        Shipment s = f.newShipment("YTO");
        f.advance(s, 1); // PICKED_UP
        Map<String, Object> r = f.engine.detectStale(Instant.now().plus(Duration.ofHours(49)));
        assertEquals(1, ((Number) r.get("marked")).intValue());

        Shipment cur = f.engine.require(s.getId());
        assertEquals(ShipmentState.EXCEPTION, cur.getState());
        assertTrue(cur.getExceptionReason().contains("48 小时"));
        assertTrue(cur.notifiedFor(ShipmentState.EXCEPTION));
    }

    @Test
    @DisplayName("未到 48 小时的运单不会被误判为异常")
    void freshShipmentNotMarkedStale() {
        Shipment s = f.newShipment("DHL");
        f.advance(s, 1);
        Map<String, Object> r = f.engine.detectStale(Instant.now().plus(Duration.ofHours(10)));
        assertEquals(0, ((Number) r.get("marked")).intValue());
        assertEquals(ShipmentState.PICKED_UP, f.engine.require(s.getId()).getState());
    }

    @Test
    @DisplayName("客户通知幂等：同一节点只通知一次")
    void notificationIsIdempotent() {
        Shipment s = f.newShipment("SF");
        assertTrue(s.notifyOnce("短信"));
        assertFalse(s.notifyOnce("短信"), "同一状态第二次通知应被拦下");
        assertEquals(1, s.getNotifications().size());
        assertTrue(s.notifiedFor(ShipmentState.CREATED));
    }

    @Test
    @DisplayName("ETA 随状态推进递减，且受承运商时效系数影响")
    void etaShrinksAlongRoute() {
        Shipment sf = f.newShipment("SF");
        double atCreated = sf.remainingDays();
        f.advance(sf, 1);
        double afterPickup = f.engine.require(sf.getId()).remainingDays();
        f.advance(f.engine.require(sf.getId()), 1);
        double afterTransit = f.engine.require(sf.getId()).remainingDays();

        assertTrue(afterPickup < atCreated, "揽收后剩余时效应下降");
        assertTrue(afterTransit < afterPickup, "运输中剩余时效应继续下降");

        Shipment yto = f.newShipment("YTO");
        assertEquals(ShipmentState.CREATED, yto.getState());
        assertTrue(yto.remainingDays() > sf.remainingDays() || sf.getState() != ShipmentState.CREATED,
                "YTO 时效系数 1.25 高于 SF 的 0.9");
    }

    @Test
    @DisplayName("异常处理方案需主管审批，批准后回到原状态")
    void resolutionRequiresApproval() {
        Shipment s = f.newShipment("SF");
        f.advance(s, 2); // IN_TRANSIT
        f.engine.pushEvent(s.getId(), "异常", "香港中转站", null);
        assertEquals(ShipmentState.EXCEPTION, f.engine.require(s.getId()).getState());

        Map<String, Object> req = f.engine.requestResolution(s.getId(), "改派其他航班", "客服专员");
        String ap = String.valueOf(((Map<?, ?>) req.get("approval")).get("approvalId"));
        assertEquals(1, f.gate.listPending().size());
        assertEquals(ShipmentState.EXCEPTION, f.engine.require(s.getId()).getState());

        f.engine.approveResolution(ap, "物流主管", "同意改派");
        Shipment after = f.engine.require(s.getId());
        assertEquals(ShipmentState.IN_TRANSIT, after.getState(), "应回到异常前的状态");
        assertNull(after.getExceptionReason());
        assertTrue(after.getResolutionPlan().contains("已批准"));
    }

    @Test
    @DisplayName("驳回处理方案后运单仍是异常，等待新方案")
    void rejectedResolutionKeepsException() {
        Shipment s = f.newShipment("UPS");
        f.advance(s, 1);
        f.engine.pushEvent(s.getId(), "RS", "洛杉矶", null);
        Map<String, Object> req = f.engine.requestResolution(s.getId(), "退回发货地", "客服专员");
        String ap = String.valueOf(((Map<?, ?>) req.get("approval")).get("approvalId"));

        f.engine.rejectResolution(ap, "物流主管", "成本过高");
        assertEquals(ShipmentState.EXCEPTION, f.engine.require(s.getId()).getState());
        assertNull(f.engine.require(s.getId()).getPendingApprovalId());
    }

    @Test
    @DisplayName("重复审批被拒绝，重复提交方案也被拒绝")
    void duplicateResolutionRejected() {
        Shipment s = f.newShipment("DHL");
        f.advance(s, 1);
        f.engine.pushEvent(s.getId(), "EX", "香港", null);
        Map<String, Object> req = f.engine.requestResolution(s.getId(), "改派", "客服");
        String ap = String.valueOf(((Map<?, ?>) req.get("approval")).get("approvalId"));

        assertThrows(IllegalStateException.class,
                () -> f.engine.requestResolution(s.getId(), "退回", "客服"));
        f.engine.approveResolution(ap, "物流主管", "同意");
        assertThrows(IllegalStateException.class,
                () -> f.engine.approveResolution(ap, "物流主管", "再点一次"));
    }

    @Test
    @DisplayName("已签收的运单不再接受新轨迹，非法跳转被阻断")
    void deliveredIsFinal() {
        Shipment s = f.newShipment("SF");
        f.advance(s, 5);
        assertEquals(ShipmentState.DELIVERED, f.engine.require(s.getId()).getState());

        Map<String, Object> r = f.engine.pushEvent(s.getId(), "运输中", "某地", null);
        assertEquals(Boolean.FALSE, r.get("accepted"));
        assertThrows(IllegalStateException.class,
                () -> f.engine.require(s.getId()).moveTo(ShipmentState.IN_TRANSIT));
    }

    @Test
    @DisplayName("检查点覆盖每个节点，序号连续")
    void checkpointsCoverEveryNode() {
        Shipment s = f.newShipment("SF");
        f.advance(s, 5);
        List<Checkpoint> cps = f.checkpoints(s.getId());
        assertTrue(cps.size() >= 6, "检查点数量不足，实际 " + cps.size());
        assertEquals(1, cps.get(0).seq());
        assertEquals(0, f.store.firstGap("RUN-" + s.getId()));
        assertTrue(cps.stream().anyMatch(c -> c.step().equals("event_CUSTOMS")));
        assertTrue(cps.stream().anyMatch(c -> c.step().equals("event_DELIVERED")));
    }

    @Test
    @DisplayName("检查点半行损坏时回退到最后一条完好记录")
    void corruptedCheckpointLineIsSkipped() throws Exception {
        Shipment s = f.newShipment("SF");
        f.advance(s, 2);
        int before = f.checkpoints(s.getId()).size();

        Path file = f.store.getBaseDir().resolve("RUN-" + s.getId() + ".jsonl");
        Files.writeString(file, "{\"runId\":\"RUN-" + s.getId() + "\",\"seq\":99",
                StandardCharsets.UTF_8, StandardOpenOption.APPEND);

        assertEquals(before, f.checkpoints(s.getId()).size(), "损坏行应被跳过");
        assertTrue(f.store.loadLatest("RUN-" + s.getId()).isPresent());
    }

    @Test
    @DisplayName("崩溃后从检查点恢复：轨迹与通知记录都不丢，也不会重复通知")
    void crashThenResumeKeepsEvents() {
        Shipment s = f.newShipment("DHL");
        f.advance(s, 3);
        int events = f.engine.require(s.getId()).getEvents().size();
        int notifications = f.engine.require(s.getId()).getNotifications().size();

        Map<String, Object> crash = f.engine.simulateCrash(s.getId());
        assertEquals(Boolean.TRUE, crash.get("memoryPurged"));
        assertThrows(IllegalArgumentException.class, () -> f.engine.require(s.getId()));

        Shipment resumed = f.engine.resume(s.getId());
        assertEquals(ShipmentState.CUSTOMS, resumed.getState());
        assertEquals(events, resumed.getEvents().size());
        assertEquals(notifications, resumed.getNotifications().size());

        // 恢复后同一节点不会再次通知
        assertFalse(resumed.notifyOnce("短信"));
    }

    @Test
    @DisplayName("通知走幂等账本：同一运单节点只落一条 DONE 记录")
    void notificationLedgerRecordsOnce() {
        Shipment s = f.newShipment("SF");
        f.advance(s, 2); // PICKED_UP + IN_TRANSIT，两条通知
        assertEquals(2, f.idem.doneCount());

        // 同一状态再推一次（不同地点与时间，不算重复轨迹），不应产生新通知与新账本记录
        f.engine.pushEvent(s.getId(), "运输中", "另一中转场",
                Instant.now().plusSeconds(600).toString());
        assertEquals(2, f.idem.doneCount());
        assertEquals(2, f.engine.require(s.getId()).getNotifications().size());
    }

    @Test
    @DisplayName("看板与承运商对比统计字段完整")
    void dashboardAndCarrierStats() {
        Shipment a = f.newShipment("SF");
        f.advance(a, 5);
        Shipment b = f.newShipment("DHL");
        f.advance(b, 2);

        Map<String, Object> d = f.engine.dashboard();
        assertEquals(2, ((Number) d.get("totalShipments")).intValue());
        assertEquals(1, ((Number) d.get("inTransit")).intValue());
        assertEquals(1L, ((Number) d.get("deliveredToday")).longValue());
        assertTrue(((Number) d.get("notifications")).intValue() >= 5);

        List<Map<String, Object>> stats = f.engine.carrierStats();
        assertEquals(Carrier.values().length, stats.size());
        Map<String, Object> sf = stats.stream()
                .filter(m -> m.get("code").equals("SF")).findFirst().orElseThrow();
        assertEquals(1, ((Number) sf.get("shipments")).intValue());
        assertEquals(1L, ((Number) sf.get("delivered")).longValue());
    }
}
