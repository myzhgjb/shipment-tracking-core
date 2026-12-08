package com.myzhgjb.shipment.api;

import com.myzhgjb.shipment.approval.ApprovalGate;
import com.myzhgjb.shipment.domain.Shipment;
import com.myzhgjb.shipment.engine.ShipmentEngine;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 物流跟踪工作台 REST 接口。
 */
@RestController
@RequestMapping("/api")
public class ShipmentController {

    private final ShipmentEngine engine;
    private final ApprovalGate approvalGate;

    public ShipmentController(ShipmentEngine engine, ApprovalGate approvalGate) {
        this.engine = engine;
        this.approvalGate = approvalGate;
    }

    @GetMapping("/dashboard")
    public Map<String, Object> dashboard() {
        return engine.dashboard();
    }

    @GetMapping("/shipments")
    public List<Map<String, Object>> shipments() {
        return engine.listViews();
    }

    @GetMapping("/shipments/{id}")
    public Map<String, Object> shipment(@PathVariable String id) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("shipment", engine.require(id).toView());
        m.put("checkpoints", engine.checkpointsOf(id));
        m.put("approvals", approvalGate.listBySubject(id).stream()
                .map(a -> {
                    Map<String, Object> v = new LinkedHashMap<>(a.toView());
                    v.put("escalated", approvalGate.needsEscalation(a));
                    return v;
                }).toList());
        return m;
    }

    public record CreateRequest(String trackingNo, String carrier, String origin, String destination) {
    }

    @PostMapping("/shipments")
    public Map<String, Object> create(@RequestBody CreateRequest req) {
        Shipment s = engine.create(req.trackingNo(), req.carrier(), req.origin(), req.destination());
        return Map.of("shipment", s.toView());
    }

    public record EventRequest(String rawCode, String location, String at) {
    }

    /** 推送承运商轨迹（原始状态码由后端归一化） */
    @PostMapping("/shipments/{id}/events")
    public Map<String, Object> pushEvent(@PathVariable String id, @RequestBody EventRequest req) {
        return engine.pushEvent(id, req.rawCode(), req.location(), req.at());
    }

    /** 推进一程（演示用：等价于承运商推了一条下阶段轨迹） */
    @PostMapping("/shipments/{id}/advance")
    public Map<String, Object> advance(@PathVariable String id,
                                       @RequestParam(required = false) String location) {
        return engine.simulateAdvance(id, location);
    }

    /** 停滞扫描：默认按当前时间，offsetHours 可模拟"两天后" */
    @PostMapping("/detect-stale")
    public Map<String, Object> detectStale(@RequestParam(defaultValue = "0") long offsetHours) {
        return engine.detectStale(Instant.now().plusSeconds(offsetHours * 3600));
    }

    public record ResolutionRequest(String plan, String operator) {
    }

    @PostMapping("/shipments/{id}/resolution")
    public Map<String, Object> requestResolution(@PathVariable String id,
                                                 @RequestBody ResolutionRequest req) {
        String operator = req.operator() == null || req.operator().isBlank() ? "客服专员" : req.operator();
        return engine.requestResolution(id, req.plan() == null ? "改派" : req.plan(), operator);
    }

    public record DecisionRequest(String operator, String comment) {
    }

    @PostMapping("/approvals/{id}/approve")
    public Map<String, Object> approve(@PathVariable String id,
                                       @RequestBody(required = false) DecisionRequest req) {
        String operator = req == null || req.operator() == null ? "物流主管" : req.operator();
        return engine.approveResolution(id, operator, req == null ? "同意" : req.comment());
    }

    @PostMapping("/approvals/{id}/reject")
    public Map<String, Object> reject(@PathVariable String id,
                                      @RequestBody(required = false) DecisionRequest req) {
        String operator = req == null || req.operator() == null ? "物流主管" : req.operator();
        return engine.rejectResolution(id, operator, req == null ? "方案成本过高" : req.comment());
    }

    @PostMapping("/shipments/{id}/crash")
    public Map<String, Object> crash(@PathVariable String id) {
        return engine.simulateCrash(id);
    }

    @PostMapping("/shipments/{id}/resume")
    public Map<String, Object> resume(@PathVariable String id) {
        return Map.of("shipment", engine.resume(id).toView());
    }

    @GetMapping("/carriers")
    public List<Map<String, Object>> carriers() {
        return engine.carrierStats();
    }

    @GetMapping("/approvals")
    public List<Map<String, Object>> approvals() {
        return approvalGate.viewPending();
    }

    @PostMapping("/reset")
    public Map<String, Object> reset() {
        engine.resetAll();
        return Map.of("ok", true, "message", "演示数据已重置");
    }

    @ExceptionHandler
    public ResponseEntity<Map<String, Object>> handle(Exception e) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", e.getClass().getSimpleName());
        body.put("message", e.getMessage());
        return ResponseEntity.badRequest().body(body);
    }
}
