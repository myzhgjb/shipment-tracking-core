package com.myzhgjb.shipment.idempotency;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 幂等账本：保证同一个止损动作无论被点多少次，真实副作用只发生一次。
 *
 * <p>故障处理里最危险的窗口是「脚本已经跑了、本地还没记账」。
 * 单靠 try/catch 拦不住——进程是被 kill -9 的，根本没机会进 catch。
 * 所以顺序是：</p>
 * <ol>
 *   <li>执行前把 key 以 RUNNING 状态落盘；</li>
 *   <li>执行动作；</li>
 *   <li>把结果以 DONE 落盘。</li>
 * </ol>
 * <p>崩在 2、3 之间时，重启看到 RUNNING 不会当成"没做过"直接重跑，
 * 而是先对账（由调用方提供对账函数）确认外部是否已经生效。</p>
 */
@Service
public class IdempotencyService {

    public enum Status { RUNNING, DONE, FAILED }

    public record Entry(String key, String status, String result, String updatedAt) {
        public Entry withStatus(Status s, String res) {
            return new Entry(key, s.name(), res, java.time.Instant.now().toString());
        }
    }

    private final Path ledgerPath;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, Entry> ledger = new ConcurrentHashMap<>();

    public IdempotencyService(@Value("${agent.data-dir:./data}") String dataDir) {
        this.ledgerPath = Path.of(dataDir, "idempotency", "ledger.json");
        try {
            Files.createDirectories(ledgerPath.getParent());
            if (Files.exists(ledgerPath)) {
                Map<String, Entry> loaded = mapper.readValue(ledgerPath.toFile(),
                        new TypeReference<LinkedHashMap<String, Entry>>() {
                        });
                ledger.putAll(loaded);
            }
        } catch (IOException e) {
            throw new IllegalStateException("幂等账本加载失败", e);
        }
    }

    /**
     * 生成稳定幂等键：业务键 + 内容摘要。
     * 内容参与哈希，意味着"同样的业务键但参数变了"会得到不同 key，不会被误判成重复。
     */
    public String key(String businessKey, String contentFingerprint) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest((businessKey + "|" + contentFingerprint)
                    .getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.substring(0, 24);
        } catch (Exception e) {
            throw new IllegalStateException("幂等键生成失败", e);
        }
    }

    /**
     * 幂等执行。
     *
     * @param key         幂等键
     * @param action      真正产生副作用的动作
     * @param serialize   结果序列化（落盘用）
     * @param deserialize 结果反序列化（命中缓存时返回）
     * @param reconcile   崩溃后对账：返回非 null 表示外部其实已执行，直接采用该结果
     */
    public synchronized <T> T execute(String key,
                                      Supplier<T> action,
                                      Function<T, String> serialize,
                                      Function<String, T> deserialize,
                                      Supplier<T> reconcile) {
        Entry existing = ledger.get(key);
        if (existing != null) {
            if (Status.DONE.name().equals(existing.status())) {
                // 命中已完成记录：直接返回历史结果，不重复执行
                return deserialize.apply(existing.result());
            }
            if (Status.RUNNING.name().equals(existing.status())) {
                // 半提交状态：先对账，外部已生效就认账，否则重新执行
                T reconciled = reconcile == null ? null : reconcile.get();
                if (reconciled != null) {
                    ledger.put(key, existing.withStatus(Status.DONE, serialize.apply(reconciled)));
                    persist();
                    return reconciled;
                }
            }
        }

        ledger.put(key, new Entry(key, Status.RUNNING.name(), null,
                java.time.Instant.now().toString()));
        persist();

        T result = action.get();

        ledger.put(key, new Entry(key, Status.DONE.name(), serialize.apply(result),
                java.time.Instant.now().toString()));
        persist();
        return result;
    }

    /** 不带对账的简化版本 */
    public synchronized <T> T execute(String key,
                                      Supplier<T> action,
                                      Function<T, String> serialize,
                                      Function<String, T> deserialize) {
        return execute(key, action, serialize, deserialize, null);
    }

    public Entry get(String key) {
        return ledger.get(key);
    }

    public boolean isDone(String key) {
        Entry e = ledger.get(key);
        return e != null && Status.DONE.name().equals(e.status());
    }

    public Map<String, Entry> snapshot() {
        return Map.copyOf(ledger);
    }

    public int doneCount() {
        return (int) ledger.values().stream().filter(e -> Status.DONE.name().equals(e.status())).count();
    }

    /** 演示重置：清空账本与落盘文件 */
    public synchronized void reset() {
        ledger.clear();
        try {
            Files.deleteIfExists(ledgerPath);
        } catch (IOException ignore) {
            // 重置失败不影响主流程
        }
    }

    private void persist() {
        try {
            Files.createDirectories(ledgerPath.getParent());
            mapper.writerWithDefaultPrettyPrinter().writeValue(ledgerPath.toFile(), ledger);
        } catch (IOException e) {
            throw new IllegalStateException("幂等账本写入失败，已中止外部动作", e);
        }
    }
}
