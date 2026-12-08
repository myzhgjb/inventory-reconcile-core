/* 库存三源对账工作台 · 原生 JS，无框架、无 CDN */

const STAGES = [
    { key: 'INIT', label: '建任务' },
    { key: 'COLLECTING', label: '采集三源' },
    { key: 'DIFFING', label: '差异识别' },
    { key: 'RESOLVING', label: '核销裁决' },
    { key: 'CLOSED', label: '关账' }
];

const STATE_META = {
    INIT: ['gray', '待采集'],
    COLLECTING: ['amber', '采集中'],
    DIFFING: ['blue', '识别中'],
    RESOLVING: ['amber', '待裁决'],
    CLOSED: ['green', '已关账']
};

const SOURCE_META = {
    SYSTEM: ['系统账', 'ERP 账面库存'],
    PHYSICAL: ['实物账', '仓库盘点结果'],
    CHANNEL: ['渠道账', '平台已售扣减']
};

const SRC_STATUS = { PENDING: ['gray', '未采集'], RUNNING: ['blue', '采集中'], DONE: ['green', '已完成'], FAILED: ['red', '失败'] };

const state = { selectedId: null, tasks: [], detail: null, dashboard: null, filter: 'ALL' };

/* ------------------------------ 工具 ------------------------------ */

async function api(path, options = {}) {
    const opts = Object.assign({ headers: { 'Content-Type': 'application/json' } }, options);
    const res = await fetch(path, opts);
    const text = await res.text();
    let data = null;
    try { data = text ? JSON.parse(text) : null; } catch (e) { data = { message: text }; }
    if (!res.ok) { throw new Error((data && data.message) || ('请求失败 ' + res.status)); }
    return data;
}

function toast(msg, isErr = false) {
    const el = document.getElementById('toast');
    el.textContent = msg;
    el.className = 'toast show' + (isErr ? ' err' : '');
    clearTimeout(el._timer);
    el._timer = setTimeout(() => { el.className = 'toast'; }, 3600);
}

function esc(s) {
    if (s === null || s === undefined) return '';
    return String(s).replace(/[&<>"']/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' })[c]);
}

function badge(text, color) { return `<span class="badge ${color}">${esc(text)}</span>`; }
function clock(iso) { return iso ? String(iso).replace('T', ' ').slice(11, 19) : ''; }
function num(n) { return Number(n || 0).toLocaleString('zh-CN'); }

/* ------------------------------ 数据 ------------------------------ */

async function reload(keep = true, preferred = null) {
    const [dashboard, tasks] = await Promise.all([api('/api/dashboard'), api('/api/tasks')]);
    state.dashboard = dashboard;
    state.tasks = tasks;

    if (preferred && tasks.some(t => t.id === preferred)) {
        state.selectedId = preferred;
    } else if (!keep || !state.selectedId || !tasks.some(t => t.id === state.selectedId)) {
        const need = tasks.find(t => t.state === 'RESOLVING' && t.openDiffs > 0)
            || tasks.find(t => t.state === 'COLLECTING')
            || (tasks.length ? tasks[0] : null);
        state.selectedId = need ? need.id : null;
    }
    state.detail = state.selectedId ? await api('/api/tasks/' + encodeURIComponent(state.selectedId)) : null;
    render();
}

/* ------------------------------ 渲染 ------------------------------ */

function render() {
    renderKpis();
    renderList();
    renderDetail();
    const d = state.dashboard || {};
    document.getElementById('thresholdBadge').textContent = '自动阈值 ±' + (d.autoThreshold || 0) + ' 件';
    document.getElementById('cpBadge').textContent = '检查点 run ' + (d.checkpointRuns || 0) + ' · 裁决 ' + (d.adjudications || 0);
}

function renderKpis() {
    const d = state.dashboard || {};
    const items = [
        { label: '对账任务', value: d.total || 0, foot: '采集 / 裁决 / 关账全流程', cls: '' },
        { label: '待裁决任务', value: d.resolving || 0, foot: '差异未清不允许关账', cls: 'warn' },
        { label: '致命差异', value: d.fatalOpen || 0, foot: '盘亏 ≥20 件 / 缺单号 / 重复扣减', cls: 'bad' },
        { label: '自动核销', value: d.autoWritten || 0, foot: '阈值 ±' + (d.autoThreshold || 0) + ' 件内自动平账', cls: 'ok' },
        { label: '待人工 / 已关账', value: (d.pendingManual || 0) + ' / ' + (d.closed || 0), foot: '共识别差异 ' + (d.diffs || 0) + ' 条', cls: '' }
    ];
    document.getElementById('kpis').innerHTML = items.map(i => `
        <div class="kpi ${i.cls}">
            <div class="label">${esc(i.label)}</div>
            <div class="value">${esc(i.value)}</div>
            <div class="foot">${esc(i.foot)}</div>
        </div>`).join('');
}

function renderList() {
    const box = document.getElementById('taskList');
    if (!state.tasks.length) {
        box.innerHTML = '<div class="empty">暂无任务，点右上角「一键造演示任务」</div>';
        return;
    }
    box.innerHTML = state.tasks.map(t => {
        const meta = STATE_META[t.state] || ['gray', t.state];
        const active = t.id === state.selectedId ? ' active' : '';
        return `
        <div class="order-item${active}" data-id="${esc(t.id)}">
            <div class="row1">
                <span class="name">${esc(t.name)}</span>
                ${badge(meta[1], meta[0])}
            </div>
            <div class="meta">
                <span>${esc(t.storeName)}</span>
                <span>${esc(t.period)}</span>
                <span>差异 ${t.diffCount}</span>
                ${t.fatalOpen ? `<span style="color:#dc2626">致命 ${t.fatalOpen}</span>` : ''}
            </div>
        </div>`;
    }).join('');
    box.querySelectorAll('.order-item').forEach(el => {
        el.addEventListener('click', async () => {
            state.selectedId = el.dataset.id;
            state.detail = await api('/api/tasks/' + encodeURIComponent(state.selectedId));
            render();
        });
    });
}

function renderStages(t) {
    const idx = STAGES.findIndex(s => s.key === t.state);
    return `<div class="stage-bar">` + STAGES.map((s, i) => {
        let cls = 'stage';
        if (i < idx) cls += ' done';
        if (i === idx) cls += ' now';
        return `<span class="${cls}">${esc(s.label)}</span>` + (i < STAGES.length - 1 ? '<span class="stage-arrow">›</span>' : '');
    }).join('') + `</div>`;
}

function ring(percent, caption) {
    const r = 52, c = 2 * Math.PI * r;
    const off = c - (c * Math.min(100, Math.max(0, percent)) / 100);
    return `<div class="ring">
        <svg width="118" height="118" viewBox="0 0 118 118">
            <circle cx="59" cy="59" r="${r}" fill="none" stroke="#eef2f7" stroke-width="9"/>
            <circle cx="59" cy="59" r="${r}" fill="none" stroke="#2f6fed" stroke-width="9"
                    stroke-linecap="round" stroke-dasharray="${c}" stroke-dashoffset="${off}"/>
        </svg>
        <div class="ring-center"><div><b>${percent}%</b>${esc(caption)}</div></div>
    </div>`;
}

function renderSources(t, rows) {
    const sys = t.systemQty || 0;
    return `<div class="source-grid">` + ['SYSTEM', 'PHYSICAL', 'CHANNEL'].map(src => {
        const st = t.sourceStatus[src] || 'PENDING';
        const meta = SRC_STATUS[st] || ['gray', st];
        const info = SOURCE_META[src];
        const qty = src === 'SYSTEM' ? t.systemQty : (src === 'PHYSICAL' ? t.physicalQty : t.channelQty);
        const rowCount = rows.filter(r => r.source === src).length;
        const delta = src === 'SYSTEM' ? 0 : qty - sys;
        const cls = st === 'DONE' ? ' done' : (st === 'FAILED' ? ' failed' : '');
        return `<div class="source-card${cls}">
            <div class="src-head">
                <div>
                    <div class="src-name">${esc(info[0])}</div>
                    <div class="src-code">${esc(info[1])}</div>
                </div>
                ${badge(meta[1], meta[0])}
            </div>
            <div class="src-qty">${num(qty)}<small>件</small></div>
            <div class="src-foot">${rowCount} 行明细 · 与系统账
                ${src === 'SYSTEM' ? '基准' : `<b class="${delta < 0 ? 'delta-neg' : (delta > 0 ? 'delta-pos' : '')}">${delta > 0 ? '+' : ''}${num(delta)}</b>`}
            </div>
        </div>`;
    }).join('') + `</div>`;
}

function renderDiffs(t, diffs) {
    if (!diffs.length) return '<div class="empty">还没有差异数据，先采集三源并识别</div>';
    const filters = [
        { key: 'ALL', label: '全部 ' + diffs.length },
        { key: 'FATAL', label: '致命 ' + diffs.filter(d => d.severity === 'FATAL').length },
        { key: 'PENDING', label: '待确认 ' + diffs.filter(d => d.severity === 'PENDING').length },
        { key: 'IGNORABLE', label: '可忽略 ' + diffs.filter(d => d.severity === 'IGNORABLE').length },
        { key: 'RESOLVED', label: '已核销 ' + diffs.filter(d => d.decision !== 'OPEN').length }
    ];
    const shown = diffs.filter(d => {
        if (state.filter === 'ALL') return true;
        if (state.filter === 'RESOLVED') return d.decision !== 'OPEN';
        return d.severity === state.filter;
    });
    return `<div class="filter-group">` + filters.map(f =>
        `<button class="filter ${state.filter === f.key ? 'on' : ''}" data-filter="${f.key}">${esc(f.label)}</button>`).join('') + `</div>
    <table class="table">
        <thead><tr><th>差异号</th><th>SKU</th><th>类型</th><th>级别</th><th>系统账</th><th>对方账</th><th>差值</th><th>处理状态</th></tr></thead>
        <tbody>` + shown.map(d => `
            <tr>
                <td>${esc(d.diffId)}</td>
                <td><b>${esc(d.skuName)}</b><div style="font-size:10.5px;color:#94a3b8">${esc(d.skuCode)}</div></td>
                <td>${typeLabel(d.type)}</td>
                <td><span class="sev ${esc(d.severity)}">${severityLabel(d.severity)}</span></td>
                <td class="money">${num(d.systemQty)}</td>
                <td class="money">${num(d.otherQty)}</td>
                <td class="money ${d.delta < 0 ? 'delta-neg' : (d.delta > 0 ? 'delta-pos' : '')}">${d.delta > 0 ? '+' : ''}${num(d.delta)}</td>
                <td>${decisionBadge(d)}</td>
            </tr>`).join('') + `</tbody></table>`;
}

function typeLabel(t) {
    return { QTY_MISMATCH: '数量差异', MISSING_DOC: '单号缺失', DUPLICATE_DEDUCT: '重复扣减' }[t] || t;
}

function severityLabel(s) {
    return { FATAL: '致命', PENDING: '待确认', IGNORABLE: '可忽略' }[s] || s;
}

function decisionBadge(d) {
    if (d.decision === 'OPEN') return badge('待处理', 'gray');
    if (d.decision === 'AUTO_WRITTEN') return badge('自动平账', 'green');
    if (d.decision === 'MANUAL_ACCEPT') return badge('按账面', 'blue');
    if (d.decision === 'MANUAL_ADJUST') return badge('按实物', 'blue');
    return badge(d.decision, 'gray');
}

function renderStats(t) {
    const total = Math.max(1, t.diffCount);
    const auto = t.autoWritten, manual = t.manualCount;
    const open = t.openDiffs;
    return `<div class="stat-bars">
        <div class="stat-row"><span>自动核销</span><div class="bar-wrap"><div class="bar auto" style="width:${auto / total * 100}%"></div></div><b>${auto}</b></div>
        <div class="stat-row"><span>人工裁决</span><div class="bar-wrap"><div class="bar manual" style="width:${manual / total * 100}%"></div></div><b>${manual}</b></div>
        <div class="stat-row"><span>仍待处理</span><div class="bar-wrap"><div class="bar" style="width:${open / total * 100}%;background:#cbd5e1"></div></div><b>${open}</b></div>
    </div>
    <div class="chips" style="margin-top:10px">
        <span class="chip">识别差异 ${t.diffCount} 条</span>
        <span class="chip ok">自动 ${auto}</span>
        <span class="chip warn">人工 ${manual}</span>
        <span class="chip ${open ? 'bad' : 'ok'}">未决 ${open}</span>
    </div>`;
}

function renderDecidePanel(t, diffs) {
    const openList = diffs.filter(d => d.decision === 'OPEN');
    if (!openList.length) {
        return `<div class="decide-box"><b style="font-size:13px">差异已全部处理</b>
            <div style="font-size:12px;color:#64748b;margin-top:6px">当前任务可自动关账；如需重新核对，可重新采集。</div></div>`;
    }
    return `<div class="decide-box">
        <div style="font-size:13px;font-weight:650">人工裁决（未决 ${openList.length} 条）</div>
        <div style="font-size:12px;color:#64748b;margin-top:4px">选择一条差异，决定按系统账面（ACCEPT）还是按实物/渠道账调整（ADJUST）；裁决结果落库，重启不丢。</div>
        <div class="decide-row">
            <select id="diffSelect">${openList.map(d =>
                `<option value="${esc(d.diffId)}">${esc(d.diffId)} · ${esc(d.skuName)} · ${severityLabel(d.severity)} · ${d.delta > 0 ? '+' : ''}${d.delta}</option>`).join('')}</select>
            <input id="decideNote" placeholder="裁决备注（写入台账）" style="flex:1;min-width:180px" />
            <button class="btn blue" id="btnAccept">按账面 ACCEPT</button>
            <button class="btn amber" id="btnAdjust">按实物 ADJUST</button>
        </div>
    </div>`;
}

function renderDetail() {
    const box = document.getElementById('detail');
    if (!state.detail || !state.detail.task) {
        box.innerHTML = `<div class="empty big"><div class="empty-icon">◷</div><p>选择左侧任务查看三源对比、差异明细与裁决面板</p></div>`;
        return;
    }
    const d = state.detail;
    const t = d.task;
    const meta = STATE_META[t.state] || ['gray', t.state];
    const canCollect = ['INIT', 'COLLECTING'].includes(t.state);

    box.innerHTML = `
        <div class="detail-head">
            <div class="detail-title">
                <h3>${esc(t.name)}</h3>
                <div class="sub">
                    <span>${esc(t.id)}</span>
                    <span>${esc(t.storeName)} · ${esc(t.period)}</span>
                    <span>第 ${t.cpSeq} 帧检查点</span>
                    ${t.failedSource ? `<span style="color:#dc2626">${esc(t.failedSource)} 源采集失败</span>` : ''}
                </div>
            </div>
            <div class="detail-actions">
                ${badge(meta[1], meta[0])}
                <button class="btn blue" id="btnCollect" ${canCollect ? '' : 'disabled'}>采集三源</button>
                <button class="btn" id="btnDiff" ${t.state === 'COLLECTING' ? '' : 'disabled'}>识别差异</button>
                <button class="btn" id="btnAuto" ${['DIFFING', 'RESOLVING'].includes(t.state) ? '' : 'disabled'}>自动核销</button>
                <button class="btn" id="btnCrash">模拟崩溃</button>
                <button class="btn" id="btnResume">从检查点恢复</button>
            </div>
        </div>

        <div class="section">
            <div class="section-title">任务阶段</div>
            ${renderStages(t)}
        </div>

        <div class="section">
            <div class="section-title">三源数据采集</div>
            ${renderSources(t, d.rows || [])}
        </div>

        <div class="section">
            <div class="section-title">采集进度与自动核销统计</div>
            <div class="grid-2">
                <div class="ring-wrap">
                    ${ring(t.progress, '三源采集进度')}
                    <div>
                        <div style="font-size:13px;font-weight:650">已采集 ${t.collectedSources}/3 个源</div>
                        <div style="font-size:12px;color:#64748b;margin-top:6px">差值 ≤ 自动阈值且判定为可忽略时自动平账；致命差异必须人工裁决。</div>
                        <div class="kv-row" style="margin-top:8px"><span>系统账合计</span><b>${num(t.systemQty)} 件</b></div>
                        <div class="kv-row"><span>实物账合计</span><b>${num(t.physicalQty)} 件</b></div>
                        <div class="kv-row"><span>渠道账合计</span><b>${num(t.channelQty)} 件</b></div>
                    </div>
                </div>
                <div>${renderStats(t)}</div>
            </div>
        </div>

        <div class="section">
            <div class="section-title">差异明细（${t.diffCount} 条）</div>
            ${renderDiffs(t, d.diffs || [])}
        </div>

        <div class="section">
            <div class="section-title">裁决面板</div>
            ${renderDecidePanel(t, d.diffs || [])}
        </div>

        <div class="grid-2" style="margin-top:22px">
            <div>
                <div class="section-title">检查点时间线（${(d.checkpoints || []).length} 条）</div>
                ${renderCheckpoints(d.checkpoints)}
            </div>
            <div>
                <div class="section-title">裁决台账（${(d.adjudications || []).length} 条）</div>
                ${renderAdjudications(d.adjudications)}
            </div>
        </div>
    `;

    box.querySelectorAll('.filter').forEach(el => {
        el.addEventListener('click', () => { state.filter = el.dataset.filter; renderDetail(); });
    });
    bindActions(t, d);
}

function renderCheckpoints(cps) {
    if (!cps || !cps.length) return '<div class="empty">暂无检查点</div>';
    return `<div class="timeline">` + cps.slice().reverse().map((c, i) => `
        <div class="tl-item ${i === 0 ? 'hi' : ''} ${c.step === 'collect-fail' ? 'bad' : ''}">
            <div class="tl-top">
                <span class="tl-step">#${c.seq} ${esc(c.step)}</span>
                ${badge(c.state, 'gray')}
                <span class="tl-time">${clock(c.createdAt)}</span>
            </div>
        </div>`).join('') + `</div>`;
}

function renderAdjudications(rows) {
    if (!rows || !rows.length) return '<div class="empty">还没有人工裁决记录</div>';
    return `<div class="timeline">` + rows.slice().reverse().map(r => `
        <div class="tl-item hi">
            <div class="tl-top">
                <span class="tl-step">${esc(r.diffId)} ${esc(r.action)}</span>
                <span class="tl-time">${esc(r.operator)} · ${clock(r.at)}</span>
            </div>
            <div class="tl-detail">${esc(r.note || '')}</div>
        </div>`).join('') + `</div>`;
}

/* ------------------------------ 动作 ------------------------------ */

function bindActions(t, d) {
    const id = encodeURIComponent(t.id);
    const wrap = (fn, okMsg) => async () => {
        try { const r = await fn(); await reload(true, t.id); toast(typeof okMsg === 'function' ? okMsg(r) : okMsg); }
        catch (e) { toast(e.message, true); }
    };

    const btn = (elId, fn) => { const el = document.getElementById(elId); if (el) el.addEventListener('click', fn); };

    btn('btnCollect', wrap(() => api(`/api/tasks/${id}/collect`, { method: 'POST' }),
        r => r.task.failedSource ? `采集失败：${r.task.failedSource} 源日终文件缺失，可重采` : '三源采集完成'));
    btn('btnDiff', wrap(() => api(`/api/tasks/${id}/diff`, { method: 'POST' }),
        r => `差异识别完成，共 ${r.task.diffCount} 条，致命 ${r.task.fatalOpen} 条`));
    btn('btnAuto', wrap(() => api(`/api/tasks/${id}/auto-writeoff`, { method: 'POST' }),
        r => r.written ? `自动平账 ${r.written} 条，仍待处理 ${r.openDiffs} 条` : `没有符合阈值的差异，仍待处理 ${r.openDiffs} 条`));
    btn('btnCrash', wrap(() => api(`/api/tasks/${id}/crash`, { method: 'POST' }),
        r => `已模拟强杀：磁盘保留 ${r.checkpointCount} 条检查点，未决差异 ${r.openDiffs} 条`));
    btn('btnResume', wrap(() => api(`/api/tasks/${id}/resume`, { method: 'POST' }),
        r => `已从检查点恢复：${r.task.state} / 未决 ${r.task.openDiffs} 条`));

    const doDecide = async (action) => {
        const diffId = (document.getElementById('diffSelect') || {}).value;
        const note = (document.getElementById('decideNote') || {}).value || '';
        try {
            const r = await api(`/api/tasks/${id}/diffs/${encodeURIComponent(diffId)}/decide`, {
                method: 'POST', body: JSON.stringify({ action, operator: '财务主管', note })
            });
            await reload(true, t.id);
            toast(action === 'ACCEPT' ? '已按系统账面核销' : '已按实物账调整核销');
        } catch (e) { toast(e.message, true); }
    };
    btn('btnAccept', () => doDecide('ACCEPT'));
    btn('btnAdjust', () => doDecide('ADJUST'));
}

/* ------------------------------ 顶栏 ------------------------------ */

document.getElementById('btnSeed').addEventListener('click', async () => {
    const b = document.getElementById('btnSeed');
    b.disabled = true; b.textContent = '生成中…';
    try {
        await api('/api/seed', { method: 'POST' });
        await reload(false);
        toast('已生成 3 个任务：采集失败 / 待裁决 / 已关账');
    } catch (e) { toast(e.message, true); }
    finally { b.disabled = false; b.textContent = '一键造演示任务'; }
});

document.getElementById('btnReset').addEventListener('click', async () => {
    try {
        await api('/api/reset', { method: 'POST' });
        state.selectedId = null;
        await reload(false);
        toast('演示数据已重置');
    } catch (e) { toast(e.message, true); }
});

document.getElementById('btnNew').addEventListener('click', async () => {
    try {
        const r = await api('/api/tasks', {
            method: 'POST',
            body: JSON.stringify({ name: '临时抽盘对账', storeName: '华北仓', period: '2026-12', delayMs: 0 })
        });
        await reload(true, r.task.id);
        toast('已创建任务 ' + r.task.id);
    } catch (e) { toast(e.message, true); }
});

/* ------------------------------ 启动 ------------------------------ */

(async function boot() {
    try {
        const hashId = decodeURIComponent((location.hash || '').replace('#', ''));
        await reload(true, hashId || null);
    } catch (e) {
        toast('初始化失败：' + e.message, true);
    }
})();
