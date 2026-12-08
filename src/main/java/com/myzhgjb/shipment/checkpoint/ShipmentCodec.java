package com.myzhgjb.shipment.checkpoint;

import com.myzhgjb.shipment.domain.Carrier;
import com.myzhgjb.shipment.domain.Shipment;
import com.myzhgjb.shipment.domain.TrackEvent;
import com.myzhgjb.shipment.statemachine.ShipmentState;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * 检查点快照与领域对象之间的编解码。
 *
 * <p>恢复时轨迹与通知记录必须一起还原，否则会重复推送同一条轨迹、
 * 重复给客户发同一节点的通知。</p>
 */
public final class ShipmentCodec {

    private ShipmentCodec() {
    }

    @SuppressWarnings("unchecked")
    public static Shipment decode(Map<String, Object> v) {
        Shipment s = new Shipment(
                (String) v.get("id"),
                (String) v.get("trackingNo"),
                Carrier.of((String) v.get("carrier")),
                (String) v.get("origin"),
                (String) v.get("destination"));

        String state = (String) v.get("state");
        if (state != null) {
            s.restoreState(ShipmentState.valueOf(state));
        }
        s.setRunId((String) v.get("runId"));
        s.setLastCompletedStep((String) v.get("lastCompletedStep"));
        s.setExceptionReason((String) v.get("exceptionReason"));
        s.setPreviousState((String) v.get("previousState"));
        s.setPendingApprovalId((String) v.get("pendingApprovalId"));
        s.setResolutionPlan((String) v.get("resolutionPlan"));
        Instant lastUpdate = instantOf(v.get("lastUpdateAt"));
        if (lastUpdate != null) {
            s.setLastUpdateAt(lastUpdate);
        }
        s.setEtaAt(instantOf(v.get("etaAt")));
        s.setDeliveredAt(instantOf(v.get("deliveredAt")));

        List<Map<String, Object>> events = (List<Map<String, Object>>) v.get("events");
        if (events != null) {
            for (Map<String, Object> ev : events) {
                s.getEvents().add(new TrackEvent(
                        (String) ev.get("carrierCode"),
                        (String) ev.get("rawCode"),
                        (String) ev.get("unifiedState"),
                        (String) ev.get("location"),
                        instantOf(ev.get("at")),
                        (String) ev.get("dedupKey")));
            }
        }
        List<Map<String, Object>> notifications = (List<Map<String, Object>>) v.get("notifications");
        if (notifications != null) {
            for (Map<String, Object> nv : notifications) {
                s.getNotifications().add(new Shipment.Notification(
                        (String) nv.get("state"),
                        (String) nv.get("channel"),
                        (String) nv.get("idempotencyKey"),
                        instantOf(nv.get("at"))));
            }
        }
        return s;
    }

    private static Instant instantOf(Object o) {
        if (o == null) {
            return null;
        }
        try {
            return Instant.parse(o.toString());
        } catch (RuntimeException e) {
            return null;
        }
    }
}
