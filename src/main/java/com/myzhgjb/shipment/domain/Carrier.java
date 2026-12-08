package com.myzhgjb.shipment.domain;

import com.myzhgjb.shipment.statemachine.ShipmentState;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 承运商与状态码映射表。
 *
 * <p>这是"多承运商归一化"的核心：每家承运商的原始状态码完全不同
 * （顺丰说"已揽收"、DHL 说 "PU"、UPS 说 "OR"），
 * 归一化之后上层流程只认 7 个统一状态，接入新承运商只需加一张映射表。</p>
 *
 * <p>timeFactor 是时效系数：1.0 为基准，越小越快。用于 ETA 预测。</p>
 */
public enum Carrier {

    SF("顺丰国际", 0.9, Map.of(
            "已揽收", "PICKED_UP",
            "运输中", "IN_TRANSIT",
            "清关中", "CUSTOMS",
            "派送中", "OUT_FOR_DELIVERY",
            "已签收", "DELIVERED",
            "异常", "EXCEPTION")),

    DHL("DHL Express", 1.0, Map.of(
            "PU", "PICKED_UP",
            "IT", "IN_TRANSIT",
            "AF", "IN_TRANSIT",
            "CU", "CUSTOMS",
            "OD", "OUT_FOR_DELIVERY",
            "OK", "DELIVERED",
            "EX", "EXCEPTION")),

    UPS("UPS", 1.1, Map.of(
            "OR", "CREATED",
            "PU", "PICKED_UP",
            "TR", "IN_TRANSIT",
            "CC", "CUSTOMS",
            "OF", "OUT_FOR_DELIVERY",
            "DL", "DELIVERED",
            "RS", "EXCEPTION")),

    YTO("圆通国际", 1.25, Map.of(
            "GOT", "PICKED_UP",
            "TRANSIT", "IN_TRANSIT",
            "CUSTOMS", "CUSTOMS",
            "DELIVERING", "OUT_FOR_DELIVERY",
            "SIGNED", "DELIVERED",
            "PROBLEM", "EXCEPTION"));

    private final String label;
    private final double timeFactor;
    private final Map<String, String> codeMap;

    Carrier(String label, double timeFactor, Map<String, String> codeMap) {
        this.label = label;
        this.timeFactor = timeFactor;
        this.codeMap = codeMap;
    }

    public String label() { return label; }
    public double timeFactor() { return timeFactor; }
    public Map<String, String> codeMap() { return codeMap; }

    /**
     * 原始状态码 → 统一状态。未知码返回 null（上层会忽略并留审计），
     * 而不是猜一个——猜错比不处理更危险。
     */
    public ShipmentState normalize(String rawCode) {
        if (rawCode == null) {
            return null;
        }
        String unified = codeMap.get(rawCode.trim());
        if (unified == null) {
            // 允许直接传统一状态名（便于接口调试）
            try {
                return ShipmentState.valueOf(rawCode.trim().toUpperCase());
            } catch (IllegalArgumentException e) {
                return null;
            }
        }
        return ShipmentState.valueOf(unified);
    }

    public static Carrier of(String code) {
        if (code == null || code.isBlank()) {
            return SF;
        }
        try {
            return valueOf(code.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            return SF;
        }
    }

    public Map<String, Object> toView() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", name());
        m.put("label", label);
        m.put("timeFactor", timeFactor);
        m.put("codeCount", codeMap.size());
        return m;
    }
}
