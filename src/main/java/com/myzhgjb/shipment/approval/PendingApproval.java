package com.myzhgjb.shipment.approval;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 一条待审批记录。
 *
 * <p>对应真实项目里 LangGraph 的 interrupt：流程在敏感动作前停下来，
 * 把上下文和检查点位置打包存起来，释放执行线程。人工确认后再 resume。</p>
 *
 * <p>止损动作（回滚、切流）都是不可逆操作，必须有人签字。</p>
 */
public class PendingApproval {

    public enum Decision { PENDING, APPROVED, REJECTED }

    private final String approvalId;
    private final String subjectId;
    private final String action;
    private final String summary;
    private final String requiredRole;
    private final long amountCents;
    private final int checkpointSeq;
    private final Instant createdAt = Instant.now();

    private Decision decision = Decision.PENDING;
    private String operator;
    private String comment;
    private Instant decidedAt;

    public PendingApproval(String approvalId, String subjectId, String action, String summary,
                           String requiredRole, long amountCents, int checkpointSeq) {
        this.approvalId = approvalId;
        this.subjectId = subjectId;
        this.action = action;
        this.summary = summary;
        this.requiredRole = requiredRole;
        this.amountCents = amountCents;
        this.checkpointSeq = checkpointSeq;
    }

    public String getApprovalId() { return approvalId; }
    public String getSubjectId() { return subjectId; }
    public String getAction() { return action; }
    public String getSummary() { return summary; }
    public String getRequiredRole() { return requiredRole; }
    public long getAmountCents() { return amountCents; }
    public int getCheckpointSeq() { return checkpointSeq; }
    public Instant getCreatedAt() { return createdAt; }
    public Decision getDecision() { return decision; }
    public String getOperator() { return operator; }
    public String getComment() { return comment; }
    public Instant getDecidedAt() { return decidedAt; }

    public void decide(Decision d, String operator, String comment) {
        if (decision != Decision.PENDING) {
            throw new IllegalStateException("该审批已处理，不能重复决策: " + approvalId);
        }
        this.decision = d;
        this.operator = operator;
        this.comment = comment;
        this.decidedAt = Instant.now();
    }

    /**
     * 从磁盘恢复审批记录。
     * 审批队列必须持久化，否则重启后会出现"动作卡在待审批、审批记录却没了"的死局。
     */
    public void restore(Decision decision, String operator, String comment, Instant decidedAt) {
        this.decision = decision;
        this.operator = operator;
        this.comment = comment;
        this.decidedAt = decidedAt;
    }

    public boolean isPending() {
        return decision == Decision.PENDING;
    }

    public Map<String, Object> toView() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("approvalId", approvalId);
        m.put("subjectId", subjectId);
        m.put("action", action);
        m.put("summary", summary);
        m.put("requiredRole", requiredRole);
        m.put("amountCents", amountCents);
        m.put("checkpointSeq", checkpointSeq);
        m.put("createdAt", createdAt.toString());
        m.put("decision", decision.name());
        m.put("operator", operator);
        m.put("comment", comment);
        m.put("decidedAt", decidedAt == null ? null : decidedAt.toString());
        return m;
    }
}
