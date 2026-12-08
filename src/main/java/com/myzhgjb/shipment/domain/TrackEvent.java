package com.myzhgjb.shipment.domain;

import com.myzhgjb.shipment.statemachine.ShipmentState;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 一条轨迹节点。
 *
 * <p>dedupKey = 承运商 + 统一状态 + 时间（分钟精度）+ 地点。
 * 承运商侧经常重复推送同一个节点（重试、补发），用这个键做去重，
 * 保证时间线上不会出现两条一模一样的记录。</p>
 */
public class TrackEvent {

    private final String carrierCode;
    private final String rawCode;
    private final String unifiedState;
    private final String location;
    private final Instant at;
    private final String dedupKey;

    public TrackEvent(String carrierCode, String rawCode, String unifiedState,
                      String location, Instant at, String dedupKey) {
        this.carrierCode = carrierCode;
        this.rawCode = rawCode;
        this.unifiedState = unifiedState;
        this.location = location;
        this.at = at;
        this.dedupKey = dedupKey;
    }

    public String getCarrierCode() { return carrierCode; }
    public String getRawCode() { return rawCode; }
    public String getUnifiedState() { return unifiedState; }
    public String getLocation() { return location; }
    public Instant getAt() { return at; }
    public String getDedupKey() { return dedupKey; }

    public ShipmentState state() {
        return ShipmentState.valueOf(unifiedState);
    }

    public Map<String, Object> toView() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("carrierCode", carrierCode);
        m.put("rawCode", rawCode);
        m.put("unifiedState", unifiedState);
        m.put("stateLabel", state().label());
        m.put("location", location);
        m.put("at", at.toString());
        m.put("dedupKey", dedupKey);
        return m;
    }
}
