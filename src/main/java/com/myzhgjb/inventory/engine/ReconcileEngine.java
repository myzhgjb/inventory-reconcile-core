package com.myzhgjb.inventory.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.myzhgjb.inventory.adjudication.AdjudicationLog;
import com.myzhgjb.inventory.audit.AuditService;
import com.myzhgjb.inventory.checkpoint.Checkpoint;
import com.myzhgjb.inventory.checkpoint.CheckpointStore;
import com.myzhgjb.inventory.domain.ReconcileTask;
import com.myzhgjb.inventory.idempotency.IdempotencyService;
import com.myzhgjb.inventory.statemachine.ReconcileState;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 库存三源对账引擎。
 *
 * <p>链路：采集（系统账/实物账/渠道账）→ 差异识别 → 自动核销 → 人工裁决 → 关账。</p>
 *
 * <p>差异分级规则（可配置阈值）：</p>
 * <ul>
 *   <li>数量差 ≤ 2 件：<b>可忽略</b>，自动平账；</li>
 *   <li>数量差 3~19 件：<b>待确认</b>，转人工；</li>
 *   <li>数量差 ≥ 20 件 / 单号缺失 / 重复扣减：<b>致命</b>，必须人工裁决。</li>
 * </ul>
 */
@Service
public class ReconcileEngine {

    public static final List<String> SOURCES = List.of("SYSTEM", "PHYSICAL", "CHANNEL");
    public static final String SYSTEM = "SYSTEM";
    public static final String PHYSICAL = "PHYSICAL";
    public static final String CHANNEL = "CHANNEL";

    /** 演示用的基础商品账：system / physical / channel 三份数量，physical 为 -1 表示实物账缺记录 */
    private record Sku(String code, String name, int system, int physical, int channel) {
    }

    private static final List<Sku> SEED = List.of(
            new Sku("SKU-1001", "无线蓝牙耳机", 1200, 1200, 1200),
            new Sku("SKU-1002", "机械键盘", 640, 638, 640),
            new Sku("SKU-1003", "移动电源", 880, 905, 880),
            new Sku("SKU-1004", "27 寸显示器", 320, -1, 320),
            new Sku("SKU-1005", "摄像头", 500, 500, 500),
            new Sku("SKU-1006", "显示器支架", 1500, 1497, 1500)
    );

    private final Map<String, ReconcileTask> tasks = new ConcurrentHashMap<>();
    private final CheckpointStore checkpointStore;
    private final IdempotencyService idempotency;
    private final AuditService audit;
    private final AdjudicationLog adjudication;
    private final int autoThreshold;
    private final int collectDelayMs;
    private final ObjectMapper mapper = new ObjectMapper();
    private final AtomicInteger seq = new AtomicInteger(1);

    public ReconcileEngine(CheckpointStore checkpointStore,
                           IdempotencyService idempotency,
                           AuditService audit,
                           AdjudicationLog adjudication,
                           @Value("${app.auto-writeoff-threshold:2}") int autoThreshold,
                           @Value("${app.collect-delay-ms:250}") int collectDelayMs) {
        this.checkpointStore = checkpointStore;
        this.idempotency = idempotency;
        this.audit = audit;
        this.adjudication = adjudication;
        this.autoThreshold = autoThreshold;
        this.collectDelayMs = collectDelayMs;
    }

    /**
     * 启动时扫描检查点，把未关账任务捞回内存。
     * 对账任务常常跨天，重启后必须能接着裁决，否则差异就烂在库里。
     */
    @PostConstruct
    public void recoverUnfinished() {
        for (String runId : checkpointStore.listRuns()) {
            Optional<Checkpoint> last = checkpointStore.loadLatest(runId);
            if (last.isEmpty()) {
                continue;
            }
            try {
                ReconcileTask t = mapper.readValue(last.get().payload(), ReconcileTask.class);
                if (!t.state().isTerminal()) {
                    tasks.putIfAbsent(t.id, t);
                }
            } catch (Exception e) {
                System.err.println("[恢复] 检查点解析失败 run=" + runId + " : " + e.getMessage());
            }
        }
    }

    // ------------------------------------------------------------ 创建

    public synchronized ReconcileTask createTask(String name, String storeName,
                                                 String period, int delayMs, String failSource) {
        String id = "RT" + System.currentTimeMillis() % 10_000_000 + "-" + seq.getAndIncrement();
        ReconcileTask t = ReconcileTask.create(id,
                name == null || name.isBlank() ? period + " 库存对账" : name,
                storeName == null || storeName.isBlank() ? "华东仓" : storeName,
                period == null || period.isBlank() ? "2026-12" : period);
        t.delayMs = Math.max(delayMs, 0);
        t.failedSource = failSource == null || failSource.isBlank() || "NONE".equals(failSource)
                ? null : failSource;
        tasks.put(id, t);
        checkpoint(t, "create");
        audit.record(id, "create", "财务", "创建对账任务", t.storeName + " / " + t.period, 0, "OK");
        return t;
    }

    // ------------------------------------------------------------ 采集

    /**
     * 采集三源数据。可配置某个源延迟/失败，用来演示"某个渠道日终文件没到"的真实场景。
     * 任一个源失败时任务停在 COLLECTING，可以修好后重采，已采集的源会被覆盖。
     */
    public synchronized ReconcileTask collect(String id) {
        ReconcileTask t = require(id);
        if (t.state() != ReconcileState.INIT && t.state() != ReconcileState.COLLECTING) {
            throw new IllegalStateException("当前状态不允许采集: " + t.state);
        }
        if (t.state() == ReconcileState.INIT) {
            transition(t, ReconcileState.COLLECTING, "start-collect");
        }
        t.rows.clear();
        t.diffs.clear();
        t.autoWritten = 0;
        t.manualCount = 0;
        String failSource = t.failedSource;

        for (String source : SOURCES) {
            t.sourceStatus.put(source, "RUNNING");
            checkpoint(t, "collect-" + source.toLowerCase());
            sleep(t.delayMs);
            if (source.equals(failSource)) {
                t.sourceStatus.put(source, "FAILED");
                t.failedSource = source;
                t.touch();
                checkpoint(t, "collect-fail");
                audit.record(t.id, "collect", "采集器", "采集失败",
                        source + " 源日终文件缺失，等待重采", t.delayMs, "FAIL");
                return t;
            }
            t.rows.addAll(sampleRows(source));
            t.sourceStatus.put(source, "DONE");
            audit.record(t.id, "collect", "采集器", "采集完成",
                    source + " 源 " + sampleRows(source).size() + " 行", t.delayMs, "OK");
        }
        t.failedSource = null;
        t.touch();
        checkpoint(t, "collect-done");
        return t;
    }

    // ------------------------------------------------------------ 差异识别

    /**
     * 差异识别 + 分级。三源缺一不可，否则"差异"本身就不可信。
     */
    public synchronized ReconcileTask diff(String id) {
        ReconcileTask t = require(id);
        if (t.state() != ReconcileState.COLLECTING) {
            throw new IllegalStateException("采集未完成，当前状态: " + t.state);
        }
        for (String s : SOURCES) {
            if (!"DONE".equals(t.sourceStatus.get(s))) {
                throw new IllegalStateException("三源数据未全部采集完成，缺失: " + s);
            }
        }
        transition(t, ReconcileState.DIFFING, "diff-start");
        t.diffs.clear();
        int diffNo = 1;

        for (Sku sku : SEED) {
            ReconcileTask.Row sys = rowOf(t, SYSTEM, sku.code());
            ReconcileTask.Row phy = rowOf(t, PHYSICAL, sku.code());
            List<ReconcileTask.Row> chnRows = channelRows(t, sku.code());

            if (sys == null) {
                continue;
            }
            if (phy == null) {
                t.diffs.add(newDiff("D-" + String.format("%02d", diffNo++), sku, "MISSING_DOC", "FATAL",
                        "实物账缺少该 SKU 记录，无法核对库存", sys.qty, 0, -sys.qty));
            } else if (phy.qty != sys.qty) {
                int delta = phy.qty - sys.qty; // 正数盘盈，负数盘亏
                t.diffs.add(newDiff("D-" + String.format("%02d", diffNo++), sku, "QTY_MISMATCH",
                        severityOf(delta),
                        "实物账与系统账相差 " + (delta > 0 ? "+" : "") + delta + " 件",
                        sys.qty, phy.qty, delta));
            }

            if (chnRows.size() > 1) {
                int sum = chnRows.stream().mapToInt(r -> r.qty).sum();
                t.diffs.add(newDiff("D-" + String.format("%02d", diffNo++), sku, "DUPLICATE_DEDUCT", "FATAL",
                        "渠道账同一单号出现 " + chnRows.size() + " 条记录，疑似重复扣减",
                        sys.qty, sum, sum - sys.qty));
            } else if (chnRows.size() == 1 && chnRows.get(0).qty != sys.qty) {
                int delta = chnRows.get(0).qty - sys.qty;
                t.diffs.add(newDiff("D-" + String.format("%02d", diffNo++), sku, "QTY_MISMATCH",
                        severityOf(delta),
                        "渠道账与系统账相差 " + (delta > 0 ? "+" : "") + delta + " 件",
                        sys.qty, chnRows.get(0).qty, delta));
            }
        }
        t.touch();
        checkpoint(t, "diff-done");
        audit.record(t.id, "diff", "对账引擎", "差异识别完成",
                "共 " + t.diffs.size() + " 条差异，其中致命 " + t.diffs.stream()
                        .filter(d -> "FATAL".equals(d.severity)).count() + " 条", 0, "OK");
        return t;
    }

    // ------------------------------------------------------------ 自动核销

    /**
     * 阈值内自动平账；超阈值一律转人工。
     * 每一步核销都走幂等账本：重复点"自动核销"不会产生第二条核销凭证。
     */
    public synchronized Map<String, Object> autoWriteOff(String id) {
        ReconcileTask t = require(id);
        if (t.state() != ReconcileState.DIFFING && t.state() != ReconcileState.RESOLVING) {
            throw new IllegalStateException("尚未完成差异识别，当前状态: " + t.state);
        }
        int written = 0;
        List<Map<String, Object>> detail = new ArrayList<>();
        for (ReconcileTask.Diff d : t.diffs) {
            if (!"OPEN".equals(d.decision) || !"IGNORABLE".equals(d.severity)) {
                continue;
            }
            if (Math.abs(d.delta) > autoThreshold) {
                continue;
            }
            String bizKey = t.id + ":" + d.diffId + ":AUTO";
            String key = idempotency.key(bizKey, d.skuCode + "|" + d.delta);
            idempotency.execute(key, bizKey, () -> Boolean.TRUE, Object::toString,
                    Boolean::parseBoolean, () -> null);
            d.decision = "AUTO_WRITTEN";
            d.decidedBy = "系统";
            d.decidedAt = java.time.Instant.now().toString();
            d.note = "阈值 ±" + autoThreshold + " 件内自动平账";
            written++;
            detail.add(t.diffView(d));
        }
        t.autoWritten = (int) t.diffs.stream().filter(d -> "AUTO_WRITTEN".equals(d.decision)).count();
        if (written > 0) {
            audit.record(t.id, "auto-writeoff", "系统", "自动核销",
                    "本次平账 " + written + " 条，阈值 ±" + autoThreshold + " 件", 0, "OK");
        }
        if (t.state() == ReconcileState.DIFFING) {
            transition(t, ReconcileState.RESOLVING, "auto-writeoff");
        } else {
            checkpoint(t, "auto-writeoff");
        }
        if (t.openDiffs() == 0) {
            closeIfBalanced(t);
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("written", written);
        m.put("writtenDiffs", detail);
        m.put("autoWritten", t.autoWritten);
        m.put("openDiffs", t.openDiffs());
        m.put("task", t.toView());
        return m;
    }

    // ------------------------------------------------------------ 人工裁决

    /**
     * 人工裁决。同一条差异重复裁决直接抛异常——重复核销会让账面被改两次。
     */
    public synchronized Map<String, Object> decide(String taskId, String diffId, String action,
                                                   String operator, String note) {
        ReconcileTask t = require(taskId);
        if (t.state() != ReconcileState.RESOLVING && t.state() != ReconcileState.DIFFING) {
            throw new IllegalStateException("当前状态不允许裁决: " + t.state);
        }
        ReconcileTask.Diff d = t.requireDiff(diffId);
        if (!"OPEN".equals(d.decision)) {
            throw new IllegalStateException("该差异已核销（" + d.decision + "），不能重复提交");
        }
        if (!"ACCEPT".equals(action) && !"ADJUST".equals(action)) {
            throw new IllegalArgumentException("裁决动作只能是 ACCEPT（按账面）或 ADJUST（按实物）");
        }
        String bizKey = t.id + ":" + d.diffId + ":" + action;
        String key = idempotency.key(bizKey, d.skuCode + "|" + d.delta + "|" + action);
        idempotency.execute(key, bizKey, () -> Boolean.TRUE, Object::toString,
                Boolean::parseBoolean, () -> null);

        d.decision = "ACCEPT".equals(action) ? "MANUAL_ACCEPT" : "MANUAL_ADJUST";
        d.decidedBy = operator == null || operator.isBlank() ? "财务主管" : operator;
        d.decidedAt = java.time.Instant.now().toString();
        d.note = note == null || note.isBlank()
                ? ("ACCEPT".equals(action) ? "人工确认按系统账面" : "人工确认按实物账调整")
                : note;
        t.manualCount = (int) t.diffs.stream().filter(x -> x.decision.startsWith("MANUAL_")).count();
        adjudication.append(t.id, d.diffId, d.decision, d.decidedBy, d.note);
        t.touch();
        checkpoint(t, "decide");
        audit.record(t.id, "decide", d.decidedBy, "人工裁决",
                d.diffId + " " + d.skuName + " → " + d.decision, 0, "OK");
        if (t.openDiffs() == 0) {
            closeIfBalanced(t);
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("diff", t.diffView(d));
        m.put("task", t.toView());
        return m;
    }

    /** 差异全部处理完才关账；业务上"还有 OPEN 差异"绝不允许直接关闭 */
    private void closeIfBalanced(ReconcileTask t) {
        if (t.openDiffs() > 0) {
            return;
        }
        if (t.state() == ReconcileState.RESOLVING) {
            transition(t, ReconcileState.CLOSED, "close");
            audit.record(t.id, "close", "财务", "对账关账",
                    "自动核销 " + t.autoWritten + " 条 / 人工裁决 " + t.manualCount + " 条", 0, "OK");
        }
    }

    // ------------------------------------------------------------ 查询

    public ReconcileTask require(String id) {
        ReconcileTask t = tasks.get(id);
        if (t == null) {
            throw new IllegalArgumentException("对账任务不存在: " + id);
        }
        return t;
    }

    public List<ReconcileTask> list() {
        return tasks.values().stream()
                .sorted((a, b) -> Long.compare(b.createdAtMillis, a.createdAtMillis))
                .toList();
    }

    public List<Map<String, Object>> listViews() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (ReconcileTask t : list()) {
            list.add(t.toView());
        }
        return list;
    }

    public List<Map<String, Object>> checkpointsOf(String id) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (Checkpoint cp : checkpointStore.loadAll("RUN-" + id)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("seq", cp.seq());
            m.put("step", cp.step());
            m.put("state", cp.state());
            m.put("createdAt", cp.createdAt());
            list.add(m);
        }
        return list;
    }

    public Map<String, Object> detail(String id) {
        ReconcileTask t = require(id);
        List<Map<String, Object>> diffs = new ArrayList<>();
        for (ReconcileTask.Diff d : t.diffs) {
            diffs.add(t.diffView(d));
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        for (ReconcileTask.Row r : t.rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("source", r.source);
            m.put("skuCode", r.skuCode);
            m.put("skuName", r.skuName);
            m.put("docNo", r.docNo);
            m.put("qty", r.qty);
            rows.add(m);
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("task", t.toView());
        m.put("diffs", diffs);
        m.put("rows", rows);
        m.put("checkpoints", checkpointsOf(id));
        m.put("adjudications", adjudication.view(id));
        m.put("audit", audit.view(id));
        m.put("autoThreshold", autoThreshold);
        return m;
    }

    public Map<String, Object> dashboard() {
        long resolving = 0, closed = 0, collecting = 0;
        int fatalOpen = 0, autoWritten = 0, pendingManual = 0, diffs = 0;
        for (ReconcileTask t : tasks.values()) {
            if (t.state() == ReconcileState.RESOLVING) {
                resolving++;
            }
            if (t.state() == ReconcileState.CLOSED) {
                closed++;
            }
            if (t.state() == ReconcileState.COLLECTING || t.state() == ReconcileState.INIT) {
                collecting++;
            }
            fatalOpen += t.fatalOpen();
            autoWritten += t.autoWritten;
            pendingManual += t.openDiffs();
            diffs += t.diffs.size();
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("total", tasks.size());
        m.put("collecting", collecting);
        m.put("resolving", resolving);
        m.put("closed", closed);
        m.put("diffs", diffs);
        m.put("fatalOpen", fatalOpen);
        m.put("autoWritten", autoWritten);
        m.put("pendingManual", pendingManual);
        m.put("autoThreshold", autoThreshold);
        m.put("adjudications", adjudication.size());
        m.put("idempotencyEntries", idempotency.size());
        m.put("auditEvents", audit.count());
        m.put("checkpointRuns", checkpointStore.listRuns().size());
        return m;
    }

    // ------------------------------------------------------------ 崩溃 / 恢复

    public synchronized Map<String, Object> simulateCrash(String id) {
        ReconcileTask t = require(id);
        int cpCount = checkpointStore.count(t.runId);
        tasks.remove(id);
        audit.record(id, "crash", "演练", "模拟强杀进程",
                "内存上下文已丢弃，磁盘检查点保留 " + cpCount + " 条", 0, "CRASH");
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("crashed", true);
        m.put("checkpointCount", cpCount);
        m.put("stateBeforeCrash", t.state);
        m.put("openDiffs", t.openDiffs());
        return m;
    }

    public synchronized ReconcileTask resume(String id) {
        Optional<Checkpoint> last = checkpointStore.loadLatest("RUN-" + id);
        if (last.isEmpty()) {
            throw new IllegalStateException("没有可恢复的检查点: " + id);
        }
        try {
            ReconcileTask t = mapper.readValue(last.get().payload(), ReconcileTask.class);
            tasks.put(t.id, t);
            audit.record(t.id, "resume", "系统", "从检查点恢复",
                    "恢复到第 " + t.cpSeq + " 帧 / 状态 " + t.state + " / 未决差异 " + t.openDiffs(), 0, "OK");
            return t;
        } catch (Exception e) {
            throw new IllegalStateException("检查点反序列化失败: " + id, e);
        }
    }

    // ------------------------------------------------------------ 演示

    /** 造 3 个任务：一个采集失败待重采、一个待人工裁决、一个已平账关闭 */
    public synchronized Map<String, Object> seedDemo() {
        ReconcileTask failed = createTask("渠道日终对账（抖音）", "华东仓", "2026-12", 0, CHANNEL);
        collect(failed.id);

        ReconcileTask resolving = createTask("月度全量对账", "华东仓", "2026-12", 0, null);
        collect(resolving.id);
        diff(resolving.id);
        autoWriteOff(resolving.id);

        ReconcileTask closedTask = createTask("周度抽盘对账", "华南仓", "2026-12-W1", 0, null);
        collect(closedTask.id);
        diff(closedTask.id);
        autoWriteOff(closedTask.id);
        for (ReconcileTask.Diff d : new ArrayList<>(closedTask.diffs)) {
            if ("OPEN".equals(d.decision)) {
                decide(closedTask.id, d.diffId, "ADJUST", "财务主管", "已与仓库确认，按实物调整");
            }
        }

        List<Map<String, Object>> created = new ArrayList<>();
        for (ReconcileTask t : List.of(failed, resolving, closedTask)) {
            created.add(t.toView());
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("created", created.size());
        m.put("tasks", created);
        return m;
    }

    public synchronized void resetAll() {
        tasks.clear();
        for (String runId : checkpointStore.listRuns()) {
            checkpointStore.clear(runId);
        }
        adjudication.clear();
        audit.reset();
    }

    // ------------------------------------------------------------ 内部工具

    private void transition(ReconcileTask t, ReconcileState next, String step) {
        t.state().requireTransitionTo(next);
        t.setState(next);
        checkpoint(t, step);
    }

    private void checkpoint(ReconcileTask t, String step) {
        long s = checkpointStore.count(t.runId) + 1;
        t.cpSeq = (int) s;
        t.touch();
        checkpointStore.append(t.runId, s, step, t.state, t);
    }

    private static String severityOf(int delta) {
        int abs = Math.abs(delta);
        if (abs <= 2) {
            return "IGNORABLE";
        }
        return abs >= 20 ? "FATAL" : "PENDING";
    }

    private static ReconcileTask.Diff newDiff(String diffId, Sku sku, String type, String severity,
                                              String detail, int systemQty, int otherQty, int delta) {
        ReconcileTask.Diff d = new ReconcileTask.Diff();
        d.diffId = diffId;
        d.skuCode = sku.code();
        d.skuName = sku.name();
        d.type = type;
        d.severity = severity;
        d.detail = detail;
        d.systemQty = systemQty;
        d.otherQty = otherQty;
        d.delta = delta;
        d.decision = "OPEN";
        return d;
    }

    private static ReconcileTask.Row rowOf(ReconcileTask t, String source, String skuCode) {
        return t.rows.stream()
                .filter(r -> source.equals(r.source) && skuCode.equals(r.skuCode))
                .findFirst().orElse(null);
    }

    private static List<ReconcileTask.Row> channelRows(ReconcileTask t, String skuCode) {
        return t.rows.stream()
                .filter(r -> CHANNEL.equals(r.source) && skuCode.equals(r.skuCode))
                .toList();
    }

    /** 三个源各自的明细数据（同一套 SKU，故意制造可控差异） */
    private static List<ReconcileTask.Row> sampleRows(String source) {
        List<ReconcileTask.Row> list = new ArrayList<>();
        for (Sku sku : SEED) {
            if (PHYSICAL.equals(source)) {
                if (sku.physical() < 0) {
                    continue; // 实物账缺记录
                }
                list.add(new ReconcileTask.Row(PHYSICAL, sku.code(), sku.name(),
                        "CNT-" + sku.code(), sku.physical()));
            } else if (CHANNEL.equals(source)) {
                if ("SKU-1005".equals(sku.code())) {
                    // 同一单号被重复扣减：两条记录合计等于账面，但单号重复
                    list.add(new ReconcileTask.Row(CHANNEL, sku.code(), sku.name(),
                            "PLT-" + sku.code(), 250));
                    list.add(new ReconcileTask.Row(CHANNEL, sku.code(), sku.name(),
                            "PLT-" + sku.code(), 250));
                } else {
                    list.add(new ReconcileTask.Row(CHANNEL, sku.code(), sku.name(),
                            "PLT-" + sku.code(), sku.channel()));
                }
            } else {
                list.add(new ReconcileTask.Row(SYSTEM, sku.code(), sku.name(),
                        "ERP-" + sku.code(), sku.system()));
            }
        }
        return list;
    }

    private static void sleep(int ms) {
        if (ms <= 0) {
            return;
        }
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
