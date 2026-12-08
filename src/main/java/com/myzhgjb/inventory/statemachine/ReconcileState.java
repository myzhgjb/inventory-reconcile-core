package com.myzhgjb.inventory.statemachine;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * 对账任务状态机。
 *
 * <p>三源对账是典型的长任务：采集可能要等三个系统的日终文件，差异识别要全量比对，
 * 裁决可能跨天。每一步都可能中断，所以状态必须显式：</p>
 * <pre>
 * INIT ──► COLLECTING ──► DIFFING ──► RESOLVING ──► CLOSED
 *             ▲              │            │
 *             └── 采集失败重采 ┘            └── 新增差异回到 DIFFING
 * </pre>
 */
public enum ReconcileState {

    /** 任务已建，尚未开始采集 */
    INIT,
    /** 正在采集三源数据 */
    COLLECTING,
    /** 正在识别差异并分级 */
    DIFFING,
    /** 差异待裁决 / 核销中 */
    RESOLVING,
    /** 已平账关闭 */
    CLOSED;

    private static final Map<ReconcileState, Set<ReconcileState>> ALLOWED = new EnumMap<>(ReconcileState.class);

    static {
        ALLOWED.put(INIT, EnumSet.of(COLLECTING));
        ALLOWED.put(COLLECTING, EnumSet.of(DIFFING, INIT, CLOSED));
        ALLOWED.put(DIFFING, EnumSet.of(RESOLVING, COLLECTING, CLOSED));
        ALLOWED.put(RESOLVING, EnumSet.of(CLOSED, DIFFING));
        ALLOWED.put(CLOSED, EnumSet.noneOf(ReconcileState.class));
    }

    public boolean canTransitionTo(ReconcileState next) {
        return ALLOWED.getOrDefault(this, Set.of()).contains(next);
    }

    public Set<ReconcileState> allowedNext() {
        return ALLOWED.getOrDefault(this, Set.of());
    }

    public boolean isTerminal() {
        return this == CLOSED;
    }

    /** 非法跳步直接抛异常：INIT 直接 CLOSED 这种"跳过采集与裁决"的操作必须被拒 */
    public ReconcileState requireTransitionTo(ReconcileState next) {
        if (!canTransitionTo(next)) {
            throw new IllegalStateException(
                    "非法状态流转: " + this + " -> " + next + "，允许的下一个状态: " + allowedNext());
        }
        return next;
    }
}
