package com.myzhgjb.inventory.domain;

import com.myzhgjb.inventory.statemachine.ReconcileState;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 对账任务聚合根。
 *
 * <p>一个任务装三份账：系统账（ERP 账面）、实物账（盘点/仓储）、渠道账（平台已售）。
 * 差异不是"两个数字不相等"这么简单，必须带上：差在哪两本账、差多少、什么级别、
 * 有没有自动核销、谁裁决的——否则复盘时说不清。</p>
 */
public class ReconcileTask {

    /** 三源之一返回的一条明细 */
    public static class Row {
        public String source;
        public String skuCode;
        public String skuName;
        public String docNo;
        public int qty;

        public Row() {
        }

        public Row(String source, String skuCode, String skuName, String docNo, int qty) {
            this.source = source;
            this.skuCode = skuCode;
            this.skuName = skuName;
            this.docNo = docNo;
            this.qty = qty;
        }
    }

    /** 一条差异 */
    public static class Diff {
        public String diffId;
        public String skuCode;
        public String skuName;
        /** QTY_MISMATCH / MISSING_DOC / DUPLICATE_DEDUCT */
        public String type;
        /** FATAL / PENDING / IGNORABLE */
        public String severity;
        /** 差异来源说明：哪两本账、差多少 */
        public String detail;
        public int systemQty;
        public int otherQty;
        public int delta;
        /** OPEN / AUTO_WRITTEN / MANUAL_ACCEPT / MANUAL_ADJUST */
        public String decision = "OPEN";
        public String decidedBy;
        public String decidedAt;
        public String note;
    }

    public String id;
    public String runId;
    public String name;
    public String storeName = "华东仓";
    public String period;
    public String state = "INIT";
    public String failedSource;
    public int delayMs;
    /** SYSTEM / PHYSICAL / CHANNEL -> PENDING / RUNNING / DONE / FAILED */
    public Map<String, String> sourceStatus = new LinkedHashMap<>();
    public List<Row> rows = new ArrayList<>();
    public List<Diff> diffs = new ArrayList<>();
    public int autoWritten;
    public int manualCount;
    public int cpSeq;
    public long createdAtMillis;
    public String createdAt;
    public String updatedAt;

    public ReconcileTask() {
    }

    public static ReconcileTask create(String id, String name, String storeName, String period) {
        ReconcileTask t = new ReconcileTask();
        t.id = id;
        t.runId = "RUN-" + id;
        t.name = name;
        t.storeName = storeName;
        t.period = period;
        t.createdAtMillis = System.currentTimeMillis();
        t.createdAt = Instant.now().toString();
        t.updatedAt = t.createdAt;
        t.sourceStatus.put("SYSTEM", "PENDING");
        t.sourceStatus.put("PHYSICAL", "PENDING");
        t.sourceStatus.put("CHANNEL", "PENDING");
        return t;
    }

    public ReconcileState state() {
        return ReconcileState.valueOf(state);
    }

    public void setState(ReconcileState next) {
        this.state = next.name();
        this.updatedAt = Instant.now().toString();
    }

    public void touch() {
        this.updatedAt = Instant.now().toString();
    }

    /** 已采集完成的源数量 */
    public int collectedSources() {
        int n = 0;
        for (String s : sourceStatus.values()) {
            if ("DONE".equals(s)) {
                n++;
            }
        }
        return n;
    }

    public int sourceQty(String source) {
        return rows.stream().filter(r -> source.equals(r.source)).mapToInt(r -> r.qty).sum();
    }

    public int openDiffs() {
        return (int) diffs.stream().filter(d -> "OPEN".equals(d.decision)).count();
    }

    public int fatalOpen() {
        return (int) diffs.stream().filter(d -> "OPEN".equals(d.decision) && "FATAL".equals(d.severity)).count();
    }

    public Diff requireDiff(String diffId) {
        for (Diff d : diffs) {
            if (d.diffId.equals(diffId)) {
                return d;
            }
        }
        throw new IllegalArgumentException("差异不存在: " + diffId);
    }

    public Map<String, Object> toView() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("name", name);
        m.put("storeName", storeName);
        m.put("period", period);
        m.put("state", state);
        m.put("failedSource", failedSource);
        m.put("sourceStatus", new LinkedHashMap<>(sourceStatus));
        m.put("collectedSources", collectedSources());
        m.put("progress", collectedSources() * 100 / 3);
        m.put("systemQty", sourceQty("SYSTEM"));
        m.put("physicalQty", sourceQty("PHYSICAL"));
        m.put("channelQty", sourceQty("CHANNEL"));
        m.put("rowCount", rows.size());
        m.put("diffCount", diffs.size());
        m.put("openDiffs", openDiffs());
        m.put("fatalOpen", fatalOpen());
        m.put("autoWritten", autoWritten);
        m.put("manualCount", manualCount);
        m.put("cpSeq", cpSeq);
        m.put("ageSeconds", (System.currentTimeMillis() - createdAtMillis) / 1000);
        m.put("createdAt", createdAt);
        m.put("updatedAt", updatedAt);
        return m;
    }

    public Map<String, Object> diffView(Diff d) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("diffId", d.diffId);
        m.put("skuCode", d.skuCode);
        m.put("skuName", d.skuName);
        m.put("type", d.type);
        m.put("severity", d.severity);
        m.put("detail", d.detail);
        m.put("systemQty", d.systemQty);
        m.put("otherQty", d.otherQty);
        m.put("delta", d.delta);
        m.put("decision", d.decision);
        m.put("decidedBy", d.decidedBy);
        m.put("decidedAt", d.decidedAt);
        m.put("note", d.note);
        return m;
    }
}
