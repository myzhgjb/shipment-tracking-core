package com.myzhgjb.shipment.approval;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 人工审批门禁。
 *
 * <p>审批不是"弹个框问一下"，而是流程的真实暂停点：
 * 请求审批时冻结上下文、状态置 AWAITING_APPROVAL 并落检查点，
 * 只有 approve 才真正执行止损动作，reject 则把动作标记为跳过。</p>
 */
@Service
public class ApprovalGate {

    private final Duration escalateAfter;
    private final Path storePath;
    private final ObjectMapper mapper = new ObjectMapper();

    private final Map<String, PendingApproval> approvals = new ConcurrentHashMap<>();

    public ApprovalGate(@Value("${agent.approval-escalate-minutes:15}") long escalateMinutes,
                        @Value("${agent.data-dir:./data}") String dataDir) {
        this.escalateAfter = Duration.ofMinutes(escalateMinutes > 0 ? escalateMinutes : 15);
        this.storePath = Path.of(dataDir, "approvals", "approvals.json");
    }

    @PostConstruct
    public void load() {
        if (!Files.exists(storePath)) {
            return;
        }
        try {
            List<Map<String, Object>> list = mapper.readValue(storePath.toFile(),
                    new TypeReference<List<Map<String, Object>>>() {
                    });
            for (Map<String, Object> m : list) {
                PendingApproval a = new PendingApproval(
                        str(m.get("approvalId")), str(m.get("subjectId")),
                        str(m.get("action")), str(m.get("summary")),
                        str(m.get("requiredRole")), toLong(m.get("amountCents")),
                        toInt(m.get("checkpointSeq")));
                String decision = str(m.get("decision"));
                a.restore(PendingApproval.Decision.valueOf(decision == null ? "PENDING" : decision),
                        str(m.get("operator")), str(m.get("comment")), toInstant(m.get("decidedAt")));
                approvals.put(a.getApprovalId(), a);
            }
        } catch (IOException e) {
            System.err.println("[审批] 历史加载失败: " + e.getMessage());
        }
    }

    public PendingApproval request(String subjectId, String action, String summary,
                                   String requiredRole, long amountCents, int checkpointSeq) {
        String id = "AP-" + java.util.UUID.randomUUID().toString().substring(0, 8);
        PendingApproval approval = new PendingApproval(id, subjectId, action, summary,
                requiredRole, amountCents, checkpointSeq);
        approvals.put(id, approval);
        persist();
        return approval;
    }

    public PendingApproval get(String approvalId) {
        PendingApproval a = approvals.get(approvalId);
        if (a == null) {
            throw new IllegalArgumentException("审批不存在: " + approvalId);
        }
        return a;
    }

    public PendingApproval approve(String approvalId, String operator, String comment) {
        PendingApproval a = get(approvalId);
        a.decide(PendingApproval.Decision.APPROVED, operator, comment);
        persist();
        return a;
    }

    public PendingApproval reject(String approvalId, String operator, String comment) {
        PendingApproval a = get(approvalId);
        a.decide(PendingApproval.Decision.REJECTED, operator, comment);
        persist();
        return a;
    }

    public List<PendingApproval> listPending() {
        return approvals.values().stream()
                .filter(PendingApproval::isPending)
                .sorted(java.util.Comparator.comparing(PendingApproval::getCreatedAt).reversed())
                .toList();
    }

    public List<PendingApproval> listAll() {
        return approvals.values().stream()
                .sorted(java.util.Comparator.comparing(PendingApproval::getCreatedAt).reversed())
                .toList();
    }

    public List<PendingApproval> listBySubject(String subjectId) {
        return approvals.values().stream()
                .filter(a -> a.getSubjectId().equals(subjectId))
                .sorted(java.util.Comparator.comparing(PendingApproval::getCreatedAt))
                .toList();
    }

    /** 超时未处理的审批视为需要升级提醒（只标记，不自动放行） */
    public boolean needsEscalation(PendingApproval a) {
        return a.isPending() && Duration.between(a.getCreatedAt(), Instant.now()).compareTo(escalateAfter) > 0;
    }

    public List<Map<String, Object>> viewPending() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (PendingApproval a : listPending()) {
            Map<String, Object> v = new LinkedHashMap<>(a.toView());
            v.put("escalated", needsEscalation(a));
            list.add(v);
        }
        return list;
    }

    private void persist() {
        try {
            Files.createDirectories(storePath.getParent());
            List<Map<String, Object>> list = new ArrayList<>();
            for (PendingApproval a : approvals.values()) {
                list.add(a.toView());
            }
            mapper.writerWithDefaultPrettyPrinter().writeValue(storePath.toFile(), list);
        } catch (IOException e) {
            throw new IllegalStateException("审批队列持久化失败", e);
        }
    }

    /** 演示重置：清空审批队列与落盘文件，避免旧单据的待办残留 */
    public void reset() {
        approvals.clear();
        try {
            Files.deleteIfExists(storePath);
        } catch (IOException ignore) {
            // 重置失败不影响主流程
        }
    }

    private static String str(Object o) {
        return o == null ? null : o.toString();
    }

    private static long toLong(Object o) {
        return o == null ? 0L : ((Number) o).longValue();
    }

    private static int toInt(Object o) {
        return o == null ? 0 : ((Number) o).intValue();
    }

    private static Instant toInstant(Object o) {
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
