package com.myzhgjb.shipment.checkpoint;

/**
 * 一条检查点。长任务的每一步都写一条，形成可回放的历史。
 *
 * @param runId   一次流程运行的标识（本项目中 = RUN- + 运单号）
 * @param seq     递增序号，同时用于检测乱序与丢帧
 * @param step    步骤名（created / picked_up / customs ...）
 * @param state   该步骤完成后的业务状态
 * @param payload 完整上下文快照（JSON），恢复时反序列化回 Shipment
 * @param createdAt 写入时间
 */
public record Checkpoint(
        String runId,
        long seq,
        String step,
        String state,
        String payload,
        String createdAt
) {
}
