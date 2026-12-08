package com.myzhgjb.inventory;

import com.myzhgjb.inventory.adjudication.AdjudicationLog;
import com.myzhgjb.inventory.audit.AuditService;
import com.myzhgjb.inventory.checkpoint.Checkpoint;
import com.myzhgjb.inventory.checkpoint.CheckpointStore;
import com.myzhgjb.inventory.domain.ReconcileTask;
import com.myzhgjb.inventory.engine.ReconcileEngine;
import com.myzhgjb.inventory.idempotency.IdempotencyService;
import com.myzhgjb.inventory.statemachine.ReconcileState;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 三源对账核心行为测试：状态机、采集失败重采、差异分级、自动核销幂等、人工裁决持久化、崩溃恢复。
 */
class ReconcileFlowTest {

    @TempDir
    Path tmp;

    private CheckpointStore store;
    private IdempotencyService idem;
    private AdjudicationLog adjudication;
    private ReconcileEngine engine;

    private ReconcileEngine newEngine(int threshold) {
        store = new CheckpointStore(tmp.toString());
        idem = new IdempotencyService(tmp.toString());
        adjudication = new AdjudicationLog(tmp.toString());
        engine = new ReconcileEngine(store, idem, new AuditService(tmp.toString()),
                adjudication, threshold, 0);
        return engine;
    }

    private ReconcileTask prepared(String failSource) {
        newEngine(2);
        ReconcileTask t = engine.createTask("月度全量对账", "华东仓", "2026-12", 0, failSource);
        engine.collect(t.id);
        return t;
    }

    @Test
    @DisplayName("状态机：INIT 不能直接跳到 RESOLVING 或 CLOSED")
    void illegalTransitions() {
        ReconcileState init = ReconcileState.INIT;
        assertThrows(IllegalStateException.class, () -> init.requireTransitionTo(ReconcileState.RESOLVING));
        assertThrows(IllegalStateException.class, () -> init.requireTransitionTo(ReconcileState.CLOSED));
        assertThrows(IllegalStateException.class,
                () -> ReconcileState.COLLECTING.requireTransitionTo(ReconcileState.RESOLVING));
        assertTrue(ReconcileState.RESOLVING.canTransitionTo(ReconcileState.CLOSED));
        assertTrue(ReconcileState.CLOSED.isTerminal());
    }

    @Test
    @DisplayName("完整链路：采集→识别→自动核销→人工裁决→关账")
    void fullFlow() {
        ReconcileTask t = prepared(null);
        assertEquals("DONE", t.sourceStatus.get("SYSTEM"));
        assertEquals("DONE", t.sourceStatus.get("CHANNEL"));
        assertEquals(100, t.toView().get("progress"));

        engine.diff(t.id);
        assertEquals(ReconcileState.DIFFING, t.state());
        assertEquals(5, t.diffs.size());

        Map<String, Object> auto = engine.autoWriteOff(t.id);
        assertEquals(1, auto.get("written"));
        assertEquals(ReconcileState.RESOLVING, t.state());

        for (ReconcileTask.Diff d : t.diffs) {
            if ("OPEN".equals(d.decision)) {
                engine.decide(t.id, d.diffId, "ACCEPT", "财务主管", "确认按账面");
            }
        }
        assertEquals(ReconcileState.CLOSED, t.state());
        assertEquals(0, t.openDiffs());
        assertEquals(4, t.manualCount);

        List<Checkpoint> cps = store.loadAll("RUN-" + t.id);
        assertTrue(cps.size() >= 10, "检查点数量不足: " + cps.size());
        assertEquals("close", cps.get(cps.size() - 1).step());
        assertEquals(0, store.firstGap("RUN-" + t.id));
    }

    @Test
    @DisplayName("采集失败：渠道账缺失时任务停在 COLLECTING，重采后可继续")
    void collectFailureThenRetry() {
        ReconcileTask t = prepared("CHANNEL");
        assertEquals(ReconcileState.COLLECTING, t.state());
        assertEquals("FAILED", t.sourceStatus.get("CHANNEL"));
        assertEquals("CHANNEL", t.failedSource);
        assertEquals(2, t.collectedSources());
        assertThrows(IllegalStateException.class, () -> engine.diff(t.id), "三源不全不允许识别差异");

        // 修好渠道文件后重采
        engine.require(t.id).failedSource = null;
        engine.collect(t.id);
        assertEquals("DONE", engine.require(t.id).sourceStatus.get("CHANNEL"));
        engine.diff(t.id);
        assertEquals(5, engine.require(t.id).diffs.size());
    }

    @Test
    @DisplayName("差异分级：可忽略 / 待确认 / 致命三类都能识别")
    void diffSeverityClassification() {
        ReconcileTask t = prepared(null);
        engine.diff(t.id);

        long ignorable = t.diffs.stream().filter(d -> "IGNORABLE".equals(d.severity)).count();
        long pending = t.diffs.stream().filter(d -> "PENDING".equals(d.severity)).count();
        long fatal = t.diffs.stream().filter(d -> "FATAL".equals(d.severity)).count();
        assertEquals(1, ignorable, "238 件差 2 件应判可忽略");
        assertEquals(1, pending, "1497 vs 1500 差 3 件应判待确认");
        assertEquals(3, fatal, "盘亏 25 件 / 缺记录 / 重复扣减 应判致命");

        assertTrue(t.diffs.stream().anyMatch(d -> "MISSING_DOC".equals(d.type) && "SKU-1004".equals(d.skuCode)));
        assertTrue(t.diffs.stream().anyMatch(d -> "DUPLICATE_DEDUCT".equals(d.type) && "SKU-1005".equals(d.skuCode)));
        assertTrue(t.diffs.isEmpty() == false);
    }

    @Test
    @DisplayName("自动核销幂等：重复执行不产生第二条核销")
    void autoWriteOffIdempotent() {
        ReconcileTask t = prepared(null);
        engine.diff(t.id);
        Map<String, Object> first = engine.autoWriteOff(t.id);
        Map<String, Object> second = engine.autoWriteOff(t.id);
        assertEquals(1, first.get("written"));
        assertEquals(0, second.get("written"), "重复点击自动核销不应再次平账");
        assertEquals(1, t.autoWritten);
        assertEquals(1, idem.snapshot().size());
        assertEquals(4, t.openDiffs());
    }

    @Test
    @DisplayName("同一差异不能重复裁决")
    void duplicateDecisionRejected() {
        ReconcileTask t = prepared(null);
        engine.diff(t.id);
        engine.autoWriteOff(t.id);
        String openDiff = t.diffs.stream().filter(d -> "OPEN".equals(d.decision))
                .findFirst().orElseThrow().diffId;
        engine.decide(t.id, openDiff, "ADJUST", "财务主管", "按实物调整");
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> engine.decide(t.id, openDiff, "ADJUST", "财务主管", "再调一次"));
        assertTrue(ex.getMessage().contains("不能重复提交"));
    }

    @Test
    @DisplayName("人工裁决持久化：新实例能读到裁决台账")
    void adjudicationPersisted() {
        ReconcileTask t = prepared(null);
        engine.diff(t.id);
        engine.autoWriteOff(t.id);
        String openDiff = t.diffs.stream().filter(d -> "OPEN".equals(d.decision))
                .findFirst().orElseThrow().diffId;
        engine.decide(t.id, openDiff, "ADJUST", "王会计", "已与仓库核对");
        assertThrows(IllegalStateException.class,
                () -> engine.decide(t.id, openDiff, "ACCEPT", "王会计", "重复提交"));

        AdjudicationLog reloaded = new AdjudicationLog(tmp.toString());
        List<Map<String, Object>> rows = reloaded.view(t.id);
        assertEquals(1, rows.size(), "重复动作不应写入第二条裁决");
        assertEquals("MANUAL_ADJUST", rows.get(0).get("action"));
        assertEquals("王会计", rows.get(0).get("operator"));
        assertTrue(reloaded.has(t.id, openDiff, "MANUAL_ADJUST"));
    }

    @Test
    @DisplayName("崩溃后从检查点恢复：未决差异与状态一致")
    void crashThenResume() {
        ReconcileTask t = prepared(null);
        engine.diff(t.id);
        engine.autoWriteOff(t.id);
        int seqBefore = t.cpSeq;
        int openBefore = t.openDiffs();

        Map<String, Object> crash = engine.simulateCrash(t.id);
        assertEquals(Boolean.TRUE, crash.get("crashed"));
        assertThrows(IllegalArgumentException.class, () -> engine.require(t.id));

        ReconcileTask resumed = engine.resume(t.id);
        assertEquals(ReconcileState.RESOLVING, resumed.state());
        assertEquals(seqBefore, resumed.cpSeq);
        assertEquals(openBefore, resumed.openDiffs());
        assertEquals(1, resumed.autoWritten);
    }

    @Test
    @DisplayName("未采集就识别差异被拒绝")
    void diffBeforeCollectRejected() {
        newEngine(2);
        ReconcileTask t = engine.createTask("空任务", "华东仓", "2026-12", 0, null);
        assertThrows(IllegalStateException.class, () -> engine.diff(t.id));
        assertThrows(IllegalStateException.class, () -> engine.autoWriteOff(t.id));
    }

    @Test
    @DisplayName("检查点半行损坏不影响后续恢复")
    void corruptedLineSkipped() throws Exception {
        ReconcileTask t = prepared(null);
        Path file = store.getBaseDir().resolve("RUN-" + t.id + ".jsonl");
        Files.writeString(file, "{\"runId\":\"RUN-" + t.id + "\",\"seq\":99,\"step\":\"bro",
                StandardCharsets.UTF_8, StandardOpenOption.APPEND);
        List<Checkpoint> cps = store.loadAll("RUN-" + t.id);
        assertTrue(cps.stream().allMatch(c -> c.seq() < 99), "坏行应被跳过");
        engine.diff(t.id);
        assertEquals(0, store.firstGap("RUN-" + t.id));
    }

    @Test
    @DisplayName("仪表盘统计：采集失败 / 待裁决 / 已关账各 1 个")
    void dashboardCounts() {
        newEngine(2);
        engine.seedDemo();
        Map<String, Object> d = engine.dashboard();
        assertEquals(3, d.get("total"));
        assertEquals(1L, d.get("collecting"));
        assertEquals(1L, d.get("resolving"));
        assertEquals(1L, d.get("closed"));
        assertEquals(2, d.get("autoWritten"), "待裁决任务 1 条 + 已关账任务 1 条");
        assertEquals(3, d.get("fatalOpen"), "待裁决任务里有 3 条致命差异");
        assertFalse(d.get("adjudications").toString().equals("0"));
    }

    @Test
    @DisplayName("差异类型与数量统计正确")
    void diffTypeCounting() {
        ReconcileTask t = prepared(null);
        engine.diff(t.id);
        Map<String, Object> view = t.toView();
        assertEquals(5, view.get("diffCount"));
        assertEquals(5, view.get("openDiffs"));
        assertNotNull(view.get("createdAt"));
        assertEquals(1200 + 640 + 880 + 320 + 500 + 1500, view.get("systemQty"));
    }
}
