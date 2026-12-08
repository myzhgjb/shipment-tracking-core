package com.myzhgjb.shipment;

import com.myzhgjb.shipment.approval.ApprovalGate;
import com.myzhgjb.shipment.audit.AuditService;
import com.myzhgjb.shipment.checkpoint.Checkpoint;
import com.myzhgjb.shipment.checkpoint.CheckpointStore;
import com.myzhgjb.shipment.domain.Shipment;
import com.myzhgjb.shipment.engine.ShipmentEngine;
import com.myzhgjb.shipment.idempotency.IdempotencyService;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 测试夹具：手工装配组件，不启动 Spring 容器，保证 mvn test 秒级完成。
 */
public class Fixture {

    public final String dataDir;
    public final CheckpointStore store;
    public final IdempotencyService idem;
    public final ApprovalGate gate;
    public final AuditService audit;
    public final ShipmentEngine engine;

    public Fixture() {
        this.dataDir = "target/test-data/" + UUID.randomUUID();
        this.store = new CheckpointStore(dataDir);
        this.idem = new IdempotencyService(dataDir);
        this.gate = new ApprovalGate(60, dataDir);
        this.audit = new AuditService(dataDir);
        this.engine = new ShipmentEngine(store, idem, gate, audit);
    }

    public Shipment newShipment(String carrier) {
        return engine.create("TN20261208001", carrier, "中国深圳", "美国洛杉矶");
    }

    /** 推进 n 程 */
    public Shipment advance(Shipment s, int times) {
        for (int i = 0; i < times; i++) {
            engine.simulateAdvance(s.getId(), null);
        }
        return engine.require(s.getId());
    }

    public List<Checkpoint> checkpoints(String id) {
        return store.loadAll("RUN-" + id);
    }

    public Path dataPath() {
        return Path.of(dataDir);
    }

    public void cleanup() {
        try {
            if (Files.exists(dataPath())) {
                try (var walk = Files.walk(dataPath())) {
                    walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                        try {
                            Files.deleteIfExists(p);
                        } catch (Exception ignore) {
                        }
                    });
                }
            }
        } catch (Exception ignore) {
        }
    }
}
