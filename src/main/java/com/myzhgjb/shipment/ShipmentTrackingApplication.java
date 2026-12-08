package com.myzhgjb.shipment;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 跨境物流跟踪工作台入口。
 *
 * <p>多承运商轨迹归一化 + 长周期：不同承运商的原始状态码映射到统一状态，
 * 同一节点重复推送不重复记录，48 小时无更新自动转异常，客户通知按节点幂等。</p>
 */
@SpringBootApplication
public class ShipmentTrackingApplication {

    public static void main(String[] args) {
        SpringApplication.run(ShipmentTrackingApplication.class, args);
    }
}
