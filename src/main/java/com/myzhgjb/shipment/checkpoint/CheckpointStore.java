package com.myzhgjb.shipment.checkpoint;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * 检查点存储：append-only JSONL，语义对标 LangGraph 的 AsyncPostgresSaver。
 *
 * <p>三条硬要求：</p>
 * <ul>
 *   <li><b>同步落盘</b>：append 返回时数据已经在文件里，不是先塞内存队列。</li>
 *   <li><b>可恢复</b>：loadLatest 拿到最后一条完好检查点，直接从那里续跑。</li>
 *   <li><b>抗损坏</b>：进程被 kill -9 时可能写出半行 JSON，读取时逐行解析，
 *       坏行丢弃并回退到上一条，绝不让一行脏数据拖垮整条 run。</li>
 * </ul>
 */
@Component
public class CheckpointStore {

    private final Path baseDir;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Object writeLock = new Object();

    public CheckpointStore(@Value("${agent.data-dir:./data}") String dataDir) {
        this.baseDir = Path.of(dataDir, "checkpoints");
        try {
            Files.createDirectories(baseDir);
        } catch (IOException e) {
            throw new IllegalStateException("无法创建检查点目录: " + baseDir.toAbsolutePath(), e);
        }
    }

    private Path fileOf(String runId) {
        return baseDir.resolve(runId + ".jsonl");
    }

    /**
     * 追加一条检查点。序列化失败直接抛异常——宁可这一步失败，
     * 也不能"以为写成功了"继续往下跑。
     */
    public Checkpoint append(String runId, long seq, String step, String state, Object payload) {
        try {
            String json = mapper.writeValueAsString(payload);
            Checkpoint cp = new Checkpoint(runId, seq, step, state, json,
                    java.time.Instant.now().toString());
            String line = mapper.writeValueAsString(cp) + System.lineSeparator();
            synchronized (writeLock) {
                Files.writeString(fileOf(runId), line, StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            }
            return cp;
        } catch (IOException e) {
            throw new IllegalStateException("检查点写入失败，已中止流程: " + e.getMessage(), e);
        }
    }

    /** 读取全部完好检查点（跳过损坏行） */
    public List<Checkpoint> loadAll(String runId) {
        Path file = fileOf(runId);
        List<Checkpoint> result = new ArrayList<>();
        if (!Files.exists(file)) {
            return result;
        }
        try {
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            for (String line : lines) {
                if (line.isBlank()) {
                    continue;
                }
                try {
                    result.add(mapper.readValue(line, Checkpoint.class));
                } catch (Exception ignore) {
                    // 单行损坏（典型是崩溃时写了半行），跳过继续
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("检查点读取失败: " + file, e);
        }
        result.sort(Comparator.comparingLong(Checkpoint::seq));
        return result;
    }

    public Optional<Checkpoint> loadLatest(String runId) {
        List<Checkpoint> all = loadAll(runId);
        return all.isEmpty() ? Optional.empty() : Optional.of(all.get(all.size() - 1));
    }

    /** 找出磁盘上所有 run，供启动时扫描未完结任务 */
    public List<String> listRuns() {
        List<String> runs = new ArrayList<>();
        if (!Files.exists(baseDir)) {
            return runs;
        }
        try (Stream<Path> stream = Files.list(baseDir)) {
            stream.filter(p -> p.toString().endsWith(".jsonl"))
                    .forEach(p -> runs.add(p.getFileName().toString().replace(".jsonl", "")));
        } catch (IOException e) {
            throw new IllegalStateException("扫描检查点目录失败", e);
        }
        return runs;
    }

    /**
     * 检测断链：正常情况 seq 应为 1,2,3...，中间缺号说明有检查点没写成功。
     * 返回第一个缺口位置，0 表示连续无缺口。
     */
    public long firstGap(String runId) {
        List<Checkpoint> all = loadAll(runId);
        long expect = 1;
        for (Checkpoint cp : all) {
            if (cp.seq() != expect) {
                return expect;
            }
            expect++;
        }
        return 0;
    }

    public int count(String runId) {
        return loadAll(runId).size();
    }

    /** 演示用：清空某个 run 的历史 */
    public void clear(String runId) {
        try {
            Files.deleteIfExists(fileOf(runId));
        } catch (IOException e) {
            throw new IllegalStateException("清理检查点失败", e);
        }
    }

    public Path getBaseDir() {
        return baseDir;
    }
}
