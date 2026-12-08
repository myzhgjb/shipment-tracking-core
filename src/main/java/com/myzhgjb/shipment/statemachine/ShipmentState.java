package com.myzhgjb.shipment.statemachine;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 运单状态机（统一状态）。
 *
 * <p>跨境物流的状态是"跳着走"的：承运商可能第一次推送就是"运输中"，
 * 中间节点不一定都能收到。所以这里允许向前跳跃，但**绝不允许后退**——
 * 从"运输中"回到"已揽收"说明路由或数据出了问题，必须转异常而不是默默接受。</p>
 *
 * <p>EXCEPTION 是唯一可以从任何状态进入、也可以回到任何正常状态的节点。</p>
 */
public enum ShipmentState {

    CREATED,
    PICKED_UP,
    IN_TRANSIT,
    CUSTOMS,
    OUT_FOR_DELIVERY,
    DELIVERED,
    EXCEPTION;

    /** 正常链路顺序，用于判断前进/后退 */
    private static final List<ShipmentState> ORDER = List.of(
            CREATED, PICKED_UP, IN_TRANSIT, CUSTOMS, OUT_FOR_DELIVERY, DELIVERED);

    private static final Map<ShipmentState, Set<ShipmentState>> ALLOWED = new EnumMap<>(ShipmentState.class);

    static {
        ALLOWED.put(CREATED, EnumSet.of(PICKED_UP, IN_TRANSIT, CUSTOMS, EXCEPTION));
        ALLOWED.put(PICKED_UP, EnumSet.of(IN_TRANSIT, CUSTOMS, OUT_FOR_DELIVERY, EXCEPTION));
        ALLOWED.put(IN_TRANSIT, EnumSet.of(CUSTOMS, OUT_FOR_DELIVERY, DELIVERED, EXCEPTION));
        ALLOWED.put(CUSTOMS, EnumSet.of(IN_TRANSIT, OUT_FOR_DELIVERY, DELIVERED, EXCEPTION));
        ALLOWED.put(OUT_FOR_DELIVERY, EnumSet.of(DELIVERED, EXCEPTION));
        ALLOWED.put(DELIVERED, EnumSet.noneOf(ShipmentState.class));
        ALLOWED.put(EXCEPTION, EnumSet.of(PICKED_UP, IN_TRANSIT, CUSTOMS, OUT_FOR_DELIVERY, DELIVERED));
    }

    public boolean canTransitionTo(ShipmentState next) {
        return ALLOWED.getOrDefault(this, Set.of()).contains(next);
    }

    public Set<ShipmentState> allowedNext() {
        return ALLOWED.getOrDefault(this, Set.of());
    }

    public boolean isTerminal() {
        return this == DELIVERED;
    }

    /** 正常链路上的序号；EXCEPTION 返回 -1 */
    public int rank() {
        int i = ORDER.indexOf(this);
        return i < 0 ? -1 : i;
    }

    public ShipmentState requireTransitionTo(ShipmentState next) {
        if (!canTransitionTo(next)) {
            throw new IllegalStateException(
                    "非法状态流转: " + this + " -> " + next + "，允许的下一个状态: " + allowedNext());
        }
        return next;
    }

    public String label() {
        return switch (this) {
            case CREATED -> "已建单";
            case PICKED_UP -> "已揽收";
            case IN_TRANSIT -> "运输中";
            case CUSTOMS -> "清关中";
            case OUT_FOR_DELIVERY -> "派送中";
            case DELIVERED -> "已签收";
            case EXCEPTION -> "异常";
        };
    }
}
