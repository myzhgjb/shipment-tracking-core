package com.myzhgjb.shipment.audit;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 审计与可观测。
 *
 * <p>每步记录：谁、对哪张运单、在哪个步骤、做了什么、耗时、结果。
 * 落盘为 JSONL，重启后能重新加载——物流追溯时第一时间要的就是这条链路。</p>
 */
@Service
public class AuditService {

    public record AuditEvent(String id, String shipmentId, String step, String actor,
                             String action, String detail, long durationMs,
                             String result, String at) {
    }

    private final Path auditPath;
    private final ObjectMapper mapper = new ObjectMapper();
    private final AtomicLong counter = new AtomicLong(1);

    private final List<AuditEvent> events = new CopyOnWriteArrayList<>();

    public AuditService(@Value("${agent.data-dir:./data}") String dataDir) {
        this.auditPath = Path.of(dataDir, "audit", "events.jsonl");
        try {
            Files.createDirectories(auditPath.getParent());
            loadHistory();
        } catch (IOException e) {
            throw new IllegalStateException("审计目录创建失败", e);
        }
    }

    /** 重启后把历史审计读回内存，否则排查问题时只能翻文件 */
    @SuppressWarnings("unchecked")
    private void loadHistory() throws IOException {
        if (!Files.exists(auditPath)) {
            return;
        }
        for (String line : Files.readAllLines(auditPath, StandardCharsets.UTF_8)) {
            if (line.isBlank()) {
                continue;
            }
            try {
                Map<String, Object> m = mapper.readValue(line, Map.class);
                events.add(new AuditEvent(
                        (String) m.get("id"), (String) m.get("shipmentId"),
                        (String) m.get("step"), (String) m.get("actor"),
                        (String) m.get("action"), (String) m.get("detail"),
                        m.get("durationMs") == null ? 0 : ((Number) m.get("durationMs")).longValue(),
                        (String) m.get("result"), (String) m.get("at")));
            } catch (Exception ignore) {
                // 崩溃可能留下半行，跳过即可
            }
        }
        counter.set(events.size() + 1L);
    }

    public AuditEvent record(String shipmentId, String step, String actor,
                             String action, String detail, long durationMs, String result) {
        AuditEvent e = new AuditEvent("EV-" + counter.getAndIncrement(), shipmentId, step, actor,
                action, detail, durationMs, result, java.time.Instant.now().toString());
        events.add(e);
        append(e);
        return e;
    }

    private void append(AuditEvent e) {
        try {
            Files.writeString(auditPath, mapper.writeValueAsString(e) + System.lineSeparator(),
                    StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException ex) {
            // 审计写失败不应阻断主流程，但要留在内存里可查
            System.err.println("[审计] 落盘失败: " + ex.getMessage());
        }
    }

    public List<Map<String, Object>> viewEvents(String shipmentId) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (AuditEvent e : events) {
            if (shipmentId == null || shipmentId.equals(e.shipmentId())) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", e.id());
                m.put("shipmentId", e.shipmentId());
                m.put("step", e.step());
                m.put("actor", e.actor());
                m.put("action", e.action());
                m.put("detail", e.detail());
                m.put("durationMs", e.durationMs());
                m.put("result", e.result());
                m.put("at", e.at());
                list.add(m);
            }
        }
        return list;
    }

    public int size() {
        return events.size();
    }

    public void reset() {
        events.clear();
        try {
            Files.deleteIfExists(auditPath);
        } catch (IOException ignore) {
            // 演示重置失败不影响主流程
        }
        counter.set(1);
    }
}
