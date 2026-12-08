package com.myzhgjb.inventory.adjudication;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 人工裁决台账（append-only，落 adjudications.json）。
 *
 * <p>裁决结果本身也写在任务检查点里，这里再单独存一份的原因：
 * 财务复盘要按"谁在什么时候对哪条差异做了什么决定"直接检索，
 * 而不必反序列化整条任务快照。两份数据同源，互相可核对。</p>
 */
@Service
public class AdjudicationLog {

    public record Entry(String taskId, String diffId, String action, String operator,
                        String note, String at) {
    }

    private final Path storePath;
    private final ObjectMapper mapper = new ObjectMapper();
    private final List<Entry> entries = new CopyOnWriteArrayList<>();

    public AdjudicationLog(@Value("${app.data-dir:./data}") String dataDir) {
        this.storePath = Path.of(dataDir, "adjudications", "decisions.json");
        load();
    }

    public void load() {
        if (!Files.exists(storePath)) {
            return;
        }
        try {
            List<Map<String, Object>> list = mapper.readValue(storePath.toFile(),
                    new TypeReference<List<Map<String, Object>>>() {
                    });
            for (Map<String, Object> m : list) {
                entries.add(new Entry(str(m.get("taskId")), str(m.get("diffId")),
                        str(m.get("action")), str(m.get("operator")),
                        str(m.get("note")), str(m.get("at"))));
            }
        } catch (IOException e) {
            System.err.println("[裁决] 历史加载失败: " + e.getMessage());
        }
    }

    public Entry append(String taskId, String diffId, String action, String operator, String note) {
        Entry e = new Entry(taskId, diffId, action, operator, note, java.time.Instant.now().toString());
        entries.add(e);
        persist();
        return e;
    }

    public List<Map<String, Object>> view(String taskId) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (Entry e : entries) {
            if (taskId != null && !taskId.equals(e.taskId())) {
                continue;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("taskId", e.taskId());
            m.put("diffId", e.diffId());
            m.put("action", e.action());
            m.put("operator", e.operator());
            m.put("note", e.note());
            m.put("at", e.at());
            list.add(m);
        }
        return list;
    }

    public int size() {
        return entries.size();
    }

    public boolean has(String taskId, String diffId, String action) {
        return entries.stream().anyMatch(e -> e.taskId().equals(taskId)
                && e.diffId().equals(diffId) && e.action().equals(action));
    }

    public void clear() {
        entries.clear();
        try {
            Files.deleteIfExists(storePath);
        } catch (IOException ignore) {
            // 演示重置忽略
        }
    }

    private void persist() {
        try {
            Files.createDirectories(storePath.getParent());
            List<Map<String, Object>> list = new ArrayList<>();
            for (Entry e : entries) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("taskId", e.taskId());
                m.put("diffId", e.diffId());
                m.put("action", e.action());
                m.put("operator", e.operator());
                m.put("note", e.note());
                m.put("at", e.at());
                list.add(m);
            }
            mapper.writerWithDefaultPrettyPrinter().writeValue(storePath.toFile(), list);
        } catch (IOException e) {
            throw new IllegalStateException("裁决台账写入失败", e);
        }
    }

    private static String str(Object o) {
        return o == null ? null : o.toString();
    }
}
