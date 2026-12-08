/* 跨境物流跟踪工作台前端
 * 纯原生 JS + fetch，无任何 CDN / npm 依赖。
 * 所有数字均来自后端真实接口，不做前端造数。
 */

const API = '/api';

/* 演示用：承运商原始码（与后端 Carrier.codeMap 一致，仅用于下拉提示） */
const RAW_CODES = {
    SF: ['已揽收', '运输中', '清关中', '派送中', '已签收', '异常'],
    DHL: ['PU', 'IT', 'CU', 'OD', 'OK', 'EX'],
    UPS: ['PU', 'TR', 'CC', 'OF', 'DL', 'RS'],
    YTO: ['GOT', 'TRANSIT', 'CUSTOMS', 'DELIVERING', 'SIGNED', 'PROBLEM']
};

const STATE_ORDER = ['CREATED', 'PICKED_UP', 'IN_TRANSIT', 'CUSTOMS', 'OUT_FOR_DELIVERY', 'DELIVERED'];

const state = {
    shipments: [],
    selectedId: null,
    detail: null,
    dashboard: null,
    carriers: []
};

/* ------------------------------------------------------------------ 工具 */

const $ = (sel) => document.querySelector(sel);

function esc(v) {
    if (v === null || v === undefined) return '';
    return String(v)
        .replace(/&/g, '&amp;')
        .replace(/</g, '&lt;')
        .replace(/>/g, '&gt;')
        .replace(/"/g, '&quot;');
}

function badgeClass(s) {
    switch (s) {
        case 'DELIVERED': return 'green';
        case 'EXCEPTION': return 'red';
        case 'CUSTOMS':
        case 'IN_TRANSIT': return 'blue';
        case 'OUT_FOR_DELIVERY': return 'teal';
        case 'CREATED': return 'gray';
        case 'PICKED_UP': return 'amber';
        default: return 'gray';
    }
}

function fmtTime(iso) {
    if (!iso) return '—';
    const d = new Date(iso);
    if (Number.isNaN(d.getTime())) return esc(iso);
    const p = (n) => String(n).padStart(2, '0');
    return `${p(d.getMonth() + 1)}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}`;
}

let toastTimer = null;
function toast(msg, isErr) {
    const el = $('#toast');
    el.textContent = msg;
    el.className = 'toast show' + (isErr ? ' err' : '');
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => { el.className = 'toast'; }, 2600);
}

async function call(method, path, body) {
    const opt = { method, headers: { 'Content-Type': 'application/json' } };
    if (body !== undefined) opt.body = JSON.stringify(body);
    const res = await fetch(API + path, opt);
    const text = await res.text();
    let data = null;
    try { data = text ? JSON.parse(text) : null; } catch (e) { data = { message: text }; }
    if (!res.ok) {
        const msg = (data && (data.message || data.error)) || ('请求失败 ' + res.status);
        throw new Error(msg);
    }
    return data;
}

/* ------------------------------------------------------------------ 渲染：KPI */

function renderKpis(d) {
    const cards = [
        { label: '在途运单', value: d.inTransit, foot: '含揽收/运输/清关/派送', cls: '' },
        { label: '异常运单', value: d.exceptions, foot: '路由回退 / 承运商异常 / 停滞', cls: d.exceptions > 0 ? 'danger' : 'ok' },
        { label: '今日签收', value: d.deliveredToday, foot: '按 deliveredAt 统计', cls: 'ok' },
        { label: '平均剩余时效', value: d.avgRemainingDays, unit: '天', foot: '各段基准 × 承运商系数', cls: '' },
        { label: '客户通知', value: d.notifications, foot: '每节点只发一次（幂等）', cls: '' }
    ];
    $('#kpis').innerHTML = cards.map(c => `
        <div class="kpi ${c.cls}">
            <div class="label">${esc(c.label)}</div>
            <div class="value">${esc(c.value)}${c.unit ? `<small>${esc(c.unit)}</small>` : ''}</div>
            <div class="foot">${esc(c.foot)}</div>
        </div>`).join('');

    $('#pillRuns').textContent = `检查点 ${d.checkpointRuns} 条`;
    $('#pillEngine').textContent = d.pendingApprovals > 0
        ? `待审批 ${d.pendingApprovals}` : '引擎就绪';
}

/* ------------------------------------------------------------------ 渲染：承运商 */

function renderCarriers(list) {
    if (!list || !list.length) {
        $('#carriers').innerHTML = '<div class="empty">暂无承运商数据</div>';
        return;
    }
    const max = Math.max(1, ...list.map(c => c.shipments));
    $('#carriers').innerHTML = list.map(c => {
        const ratio = Math.round((c.shipments / max) * 100);
        return `
        <div class="carrier-card">
            <div class="cc-head">
                <span class="cc-name">${esc(c.label)}</span>
                <span class="cc-code">${esc(c.code)}</span>
            </div>
            <div class="cc-nums">
                <span class="cc-num"><b>${c.shipments}</b>件数</span>
                <span class="cc-num"><b class="${c.exceptions > 0 ? 'hot' : ''}">${c.exceptions}</b>异常</span>
                <span class="cc-num"><b class="${c.delivered > 0 ? 'good' : ''}">${c.delivered}</b>签收</span>
                <span class="cc-num"><b>${c.avgRemainingDays}</b>均剩天</span>
            </div>
            <div class="cc-bar"><i style="width:${ratio}%"></i></div>
            <div class="cc-num" style="margin-top:7px">时效系数 ${esc(c.timeFactor)} · 状态码 ${esc(c.codeCount)} 个</div>
        </div>`;
    }).join('');
}

/* ------------------------------------------------------------------ 渲染：列表 */

function renderList() {
    const box = $('#list');
    $('#listCount').textContent = state.shipments.length + ' 单';
    if (!state.shipments.length) {
        box.innerHTML = '<div class="empty"><div class="empty-icon">📦</div>暂无运单，先建一单</div>';
        return;
    }
    box.innerHTML = state.shipments.map(s => `
        <div class="request-item st-${esc(s.state)} ${s.id === state.selectedId ? 'active' : ''}" data-id="${esc(s.id)}">
            <div class="row1">
                <span class="name">${esc(s.trackingNo)}</span>
                <span class="badge ${badgeClass(s.state)}">${esc(s.stateLabel)}</span>
            </div>
            <div class="meta">
                <span>${esc(s.carrierLabel)}</span>
                <span>${esc(s.origin)} → ${esc(s.destination)}</span>
            </div>
            <div class="meta">
                <span>剩余 ${esc(s.remainingDays)} 天</span>
                <span>轨迹 ${esc(s.eventCount)}</span>
                <span>${esc(s.lastCompletedStep || '')}</span>
            </div>
        </div>`).join('');

    box.querySelectorAll('.request-item').forEach(el => {
        el.addEventListener('click', () => select(el.dataset.id));
    });
}

/* ------------------------------------------------------------------ 渲染：状态推进曲线 */

function renderChart(shipment) {
    const events = shipment.events || [];
    const W = 640, H = 152, padL = 92, padR = 16, padT = 14, padB = 22;
    const innerW = W - padL - padR;
    const innerH = H - padT - padB;

    const rankOf = (st) => {
        const i = STATE_ORDER.indexOf(st);
        return i < 0 ? -1 : i;
    };

    if (events.length < 2) {
        return `<div class="chart-wrap">
            <div class="chart-legend"><span>轨迹状态推进</span></div>
            <div class="empty" style="padding:18px">轨迹不足 2 条，无法绘制推进曲线</div>
        </div>`;
    }

    const pts = events.map((e, i) => {
        const r = rankOf(e.unifiedState);
        const y = r < 0 ? padT + innerH * 0.5 : padT + innerH - (r / (STATE_ORDER.length - 1)) * innerH;
        const x = padL + (events.length === 1 ? 0 : (i / (events.length - 1)) * innerW);
        return { x, y, bad: r < 0, label: e.stateLabel, at: e.at };
    });

    const line = pts.map((p, i) => `${i === 0 ? 'M' : 'L'}${p.x.toFixed(1)},${p.y.toFixed(1)}`).join(' ');
    const area = `${line} L${pts[pts.length - 1].x.toFixed(1)},${(padT + innerH).toFixed(1)} L${pts[0].x.toFixed(1)},${(padT + innerH).toFixed(1)} Z`;

    const grid = STATE_ORDER.map((st, i) => {
        const y = padT + innerH - (i / (STATE_ORDER.length - 1)) * innerH;
        return `<line x1="${padL}" y1="${y.toFixed(1)}" x2="${W - padR}" y2="${y.toFixed(1)}"
                    stroke="#e9eef6" stroke-width="1" stroke-dasharray="3 4"/>
                <text x="${padL - 8}" y="${(y + 3.5).toFixed(1)}" text-anchor="end"
                      font-size="9.5" fill="#94a3b8">${esc(labelOf(st))}</text>`;
    }).join('');

    const dots = pts.map(p => `<circle cx="${p.x.toFixed(1)}" cy="${p.y.toFixed(1)}" r="3.6"
        fill="${p.bad ? '#dc2626' : '#1d6fe0'}" stroke="#fff" stroke-width="1.6"/>`).join('');

    return `<div class="chart-wrap">
        <div class="chart-legend">
            <span><i style="background:#1d6fe0"></i>正常节点</span>
            <span><i style="background:#dc2626"></i>异常节点</span>
            <span style="margin-left:auto">横轴：轨迹序号 · 纵轴：统一状态</span>
        </div>
        <svg viewBox="0 0 ${W} ${H}" width="100%" height="${H}" preserveAspectRatio="none">
            ${grid}
            <path d="${area}" fill="rgba(29,111,224,.07)"/>
            <path d="${line}" fill="none" stroke="#1d6fe0" stroke-width="2" stroke-linejoin="round"/>
            ${dots}
        </svg>
    </div>`;
}

function labelOf(st) {
    return {
        CREATED: '已建单', PICKED_UP: '已揽收', IN_TRANSIT: '运输中',
        CUSTOMS: '清关中', OUT_FOR_DELIVERY: '派送中', DELIVERED: '已签收', EXCEPTION: '异常'
    }[st] || st;
}

/* ------------------------------------------------------------------ 渲染：详情 */

function renderDetail() {
    const box = $('#detail');
    const d = state.detail;
    if (!d) {
        box.innerHTML = '<div class="empty big"><div class="empty-icon">🧭</div>从左侧选择一条运单查看轨迹、检查点与审批</div>';
        return;
    }
    const s = d.shipment;
    const checkpoints = d.checkpoints || [];
    const approvals = d.approvals || [];
    const pending = approvals.filter(a => a.decision === 'PENDING');
    const decided = approvals.filter(a => a.decision !== 'PENDING');

    box.innerHTML = `
        <div class="detail-head">
            <div class="detail-title">
                <h3>${esc(s.trackingNo)} <span class="badge ${badgeClass(s.state)}">${esc(s.stateLabel)}</span></h3>
                <div class="sub">
                    <span>${esc(s.carrierLabel)}（系数 ${esc(s.timeFactor)}）</span>
                    <span>${esc(s.origin)} → ${esc(s.destination)}</span>
                    <span>剩余 ${esc(s.remainingDays)} 天</span>
                    <span>ETA ${fmtTime(s.etaAt)}</span>
                    <span>建单 ${fmtTime(s.createdAt)}</span>
                </div>
            </div>
            <div class="detail-actions">
                <button class="btn blue small" id="btnAdvance">推进一程</button>
                <button class="btn teal small" id="btnPush">推送原始码</button>
                <button class="btn red-ghost small" id="btnStaleOne">模拟停滞</button>
            </div>
        </div>

        ${s.state === 'EXCEPTION' ? `
        <div class="section">
            <div class="alert red">
                <b>异常中：</b>${esc(s.exceptionReason || '未知原因')}
                ${s.previousState ? `　·　异常前状态：<b>${esc(labelOf(s.previousState))}</b>` : ''}
                ${s.resolutionPlan ? `<br/>处理方案：${esc(s.resolutionPlan)}` : ''}
            </div>
        </div>` : ''}

        <div class="section">
            <div class="section-title">路由进度</div>
            <div class="flow">
                ${(s.routeNodes || []).map((n, i) => {
                    const cls = n.exceptional ? (n.current ? 'rejected' : (n.reached ? 'done' : ''))
                        : (n.current ? 'current' : (n.reached ? 'done' : ''));
                    return `<div class="flow-step ${cls}">
                        <div class="dot">${n.exceptional ? '!' : (n.reached ? '✓' : i + 1)}</div>
                        <div class="lbl">${esc(n.label)}</div>
                        <div class="flow-line"></div>
                    </div>`;
                }).join('')}
            </div>
        </div>

        <div class="section">
            <div class="section-title">轨迹状态推进</div>
            ${renderChart(s)}
        </div>

        <div class="grid-2">
            <div class="section" style="margin-top:0">
                <div class="section-title">轨迹时间线（${(s.events || []).length}）</div>
                <div class="timeline">
                    ${(s.events || []).length === 0 ? '<div class="empty">暂无轨迹</div>' :
                        (s.events || []).slice().reverse().map(e => `
                        <div class="tl-item ${e.unifiedState === 'EXCEPTION' ? 'bad' : 'hi'}">
                            <div class="tl-top">
                                <span class="tl-step">${esc(e.stateLabel)}</span>
                                <span class="badge gray">${esc(e.rawCode)}</span>
                                <span class="tl-time">${fmtTime(e.at)}</span>
                            </div>
                            <div class="tl-detail">${esc(e.location || '未知地点')}　·　${esc(e.carrierCode)}</div>
                            <div class="mono">${esc(e.dedupKey)}</div>
                        </div>`).join('')}
                </div>
            </div>

            <div class="section" style="margin-top:0">
                <div class="section-title">检查点（${checkpoints.length}）</div>
                <table class="data-table">
                    <thead><tr><th>seq</th><th>步骤</th><th>状态</th><th>时间</th></tr></thead>
                    <tbody>
                    ${checkpoints.length === 0 ? '<tr><td colspan="4" class="empty">暂无检查点</td></tr>' :
                        checkpoints.slice().reverse().map(c => `
                        <tr>
                            <td class="mono">${esc(c.seq)}</td>
                            <td class="mono">${esc(c.step)}</td>
                            <td>${esc(labelOf(c.state))}</td>
                            <td class="mono">${fmtTime(c.createdAt)}</td>
                        </tr>`).join('')}
                    </tbody>
                </table>
            </div>
        </div>

        <div class="section">
            <div class="section-title">异常处理审批门禁</div>
            ${pending.length === 0 && decided.length === 0
                ? '<div class="empty">暂无处理方案。异常时提交方案，需物流主管审批通过才会恢复运输。</div>'
                : ''}
            ${pending.map(a => `
                <div class="approval-card">
                    <div class="ac-title">
                        <span class="badge amber">待审批</span>
                        ${esc(a.requiredRole)} · ${esc(a.action)}
                        <span class="hint" style="margin-left:auto">${esc(a.approvalId)}</span>
                    </div>
                    <div class="ac-sum">${esc(a.summary)}</div>
                    <div class="ac-actions">
                        <input id="cmt-${esc(a.approvalId)}" placeholder="审批意见（可空）">
                        <button class="btn green small" data-approve="${esc(a.approvalId)}">批准</button>
                        <button class="btn red small" data-reject="${esc(a.approvalId)}">驳回</button>
                    </div>
                </div>`).join('')}
            ${decided.length ? `
                <table class="data-table">
                    <thead><tr><th>方案</th><th>结论</th><th>审批人</th><th>意见</th><th>时间</th></tr></thead>
                    <tbody>${decided.map(a => `
                        <tr>
                            <td>${esc(a.action)}</td>
                            <td><span class="badge ${a.decision === 'APPROVED' ? 'green' : 'red'}">${a.decision === 'APPROVED' ? '已批准' : '已驳回'}</span></td>
                            <td>${esc(a.operator || '—')}</td>
                            <td>${esc(a.comment || '—')}</td>
                            <td class="mono">${fmtTime(a.decidedAt)}</td>
                        </tr>`).join('')}</tbody>
                </table>` : ''}
            ${s.state === 'EXCEPTION' && !s.pendingApprovalId ? `
                <div class="approval-card" style="border-color:#bcd9f8;background:linear-gradient(180deg,#fbfdff,#f4f9ff)">
                    <div class="ac-title"><span class="badge blue">提交方案</span>异常处理方案需主管审批</div>
                    <div class="ac-actions" style="margin-top:10px">
                        <input id="planInput" placeholder="例如：改派其他航班 / 退回发货地 / 补发">
                        <button class="btn blue small" id="btnPlan">提交</button>
                    </div>
                </div>` : ''}
        </div>

        <div class="section">
            <div class="section-title">崩溃与恢复（检查点回放）</div>
            <div class="crash-card">
                <div>
                    <div class="cc-title">内存上下文清除演示</div>
                    <div class="cc-sub">崩溃后从最后一条检查点重建：轨迹 ${(s.events || []).length} 条、通知 ${esc(s.notificationCount)} 条，且同一节点不会重复通知。</div>
                </div>
                <div class="detail-actions">
                    <button class="btn red-ghost small" id="btnCrash">模拟崩溃</button>
                    <button class="btn small" id="btnResume">从检查点恢复</button>
                </div>
            </div>
        </div>

        <div class="section">
            <div class="section-title">客户通知记录（${(s.notifications || []).length}）</div>
            ${(s.notifications || []).length === 0 ? '<div class="empty">暂无通知</div>' : `
            <table class="data-table">
                <thead><tr><th>节点</th><th>渠道</th><th>幂等键</th><th>时间</th></tr></thead>
                <tbody>${(s.notifications || []).slice().reverse().map(n => `
                    <tr>
                        <td>${esc(n.stateLabel)}</td>
                        <td>${esc(n.channel)}</td>
                        <td class="mono">${esc(n.idempotencyKey)}</td>
                        <td class="mono">${fmtTime(n.at)}</td>
                    </tr>`).join('')}</tbody>
            </table>`}
        </div>
    `;

    bindDetail(s, pending);
}

function bindDetail(s, pending) {
    $('#btnAdvance').addEventListener('click', async () => {
        try {
            const r = await call('POST', `/shipments/${s.id}/advance`);
            toast(r.accepted ? '已推进：' + (r.state || '') : (r.message || '无法推进'), !r.accepted);
            await refresh(s.id);
        } catch (e) { toast(e.message, true); }
    });

    $('#btnPush').addEventListener('click', async () => {
        const codes = RAW_CODES[s.carrier] || [];
        const raw = prompt(`输入 ${s.carrierLabel} 的原始状态码\n可用：${codes.join(' / ')}\n（输入未知码可验证"忽略并留审计"）`, codes[0] || '');
        if (raw === null) return;
        const loc = prompt('地点', '香港中转站') || '';
        try {
            const r = await call('POST', `/shipments/${s.id}/events`, { rawCode: raw, location: loc });
            toast(r.accepted ? '已接收：' + r.message : (r.message || '未接收'), !r.accepted);
            await refresh(s.id);
        } catch (e) { toast(e.message, true); }
    });

    $('#btnStaleOne').addEventListener('click', async () => {
        try {
            const r = await call('POST', '/detect-stale?offsetHours=49');
            toast(`扫描完成：${r.marked} 单被判停滞`, r.marked === 0);
            await refresh(s.id);
        } catch (e) { toast(e.message, true); }
    });

    if ($('#btnPlan')) {
        $('#btnPlan').addEventListener('click', async () => {
            const plan = $('#planInput').value.trim();
            if (!plan) { toast('请填写处理方案', true); return; }
            try {
                await call('POST', `/shipments/${s.id}/resolution`, { plan, operator: '客服专员' });
                toast('方案已提交，等待物流主管审批');
                await refresh(s.id);
            } catch (e) { toast(e.message, true); }
        });
    }

    pending.forEach(a => {
        const ok = document.querySelector(`[data-approve="${a.approvalId}"]`);
        const no = document.querySelector(`[data-reject="${a.approvalId}"]`);
        if (ok) ok.addEventListener('click', async () => {
            const cmt = ($(`#cmt-${a.approvalId}`) || {}).value || '同意';
            try {
                await call('POST', `/approvals/${a.approvalId}/approve`, { operator: '物流主管', comment: cmt });
                toast('已批准，运单恢复运输');
                await refresh(s.id);
            } catch (e) { toast(e.message, true); }
        });
        if (no) no.addEventListener('click', async () => {
            const cmt = ($(`#cmt-${a.approvalId}`) || {}).value || '方案成本过高';
            try {
                await call('POST', `/approvals/${a.approvalId}/reject`, { operator: '物流主管', comment: cmt });
                toast('已驳回，运单仍为异常');
                await refresh(s.id);
            } catch (e) { toast(e.message, true); }
        });
    });

    $('#btnCrash').addEventListener('click', async () => {
        try {
            const r = await call('POST', `/shipments/${s.id}/crash`);
            toast(`已模拟崩溃：内存清除，最后检查点 seq=${r.checkpointSeq}`);
            state.selectedId = s.id;
            await loadAll(true);
        } catch (e) { toast(e.message, true); }
    });

    $('#btnResume').addEventListener('click', async () => {
        try {
            const r = await call('POST', `/shipments/${s.id}/resume`);
            toast(`已从检查点恢复：轨迹 ${r.shipment.eventCount} 条，状态 ${r.shipment.stateLabel}`);
            await refresh(s.id);
        } catch (e) { toast(e.message, true); }
    });
}

/* ------------------------------------------------------------------ 数据加载 */

async function loadAll(keepSelection) {
    const [dash, list, carriers] = await Promise.all([
        call('GET', '/dashboard'),
        call('GET', '/shipments'),
        call('GET', '/carriers')
    ]);
    state.dashboard = dash;
    state.shipments = list;
    state.carriers = carriers;

    renderKpis(dash);
    renderCarriers(carriers);

    if (!keepSelection || !state.selectedId || !list.some(s => s.id === state.selectedId)) {
        state.selectedId = list.length ? list[0].id : null;
    }
    renderList();
    if (state.selectedId) {
        await loadDetail(state.selectedId);
    } else {
        state.detail = null;
        renderDetail();
    }
}

async function loadDetail(id) {
    try {
        state.detail = await call('GET', `/shipments/${id}`);
    } catch (e) {
        state.detail = null;
    }
    renderDetail();
}

async function select(id) {
    state.selectedId = id;
    renderList();
    await loadDetail(id);
}

async function refresh(id) {
    const [dash, list, carriers] = await Promise.all([
        call('GET', '/dashboard'),
        call('GET', '/shipments'),
        call('GET', '/carriers')
    ]);
    state.dashboard = dash;
    state.shipments = list;
    state.carriers = carriers;
    renderKpis(dash);
    renderCarriers(carriers);
    renderList();
    await loadDetail(id);
}

/* ------------------------------------------------------------------ 事件绑定 */

$('#btnCreate').addEventListener('click', async () => {
    const carrier = $('#carrierSel').value;
    const trackingNo = $('#trackingInput').value.trim();
    try {
        const r = await call('POST', '/shipments', {
            trackingNo: trackingNo || null,
            carrier,
            origin: '中国深圳',
            destination: '美国洛杉矶'
        });
        $('#trackingInput').value = '';
        toast('已建单：' + r.shipment.trackingNo);
        state.selectedId = r.shipment.id;
        await loadAll(true);
        await select(r.shipment.id);
    } catch (e) { toast(e.message, true); }
});

$('#btnStale').addEventListener('click', async () => {
    try {
        const r = await call('POST', '/detect-stale?offsetHours=49');
        toast(`扫描完成：${r.marked} 单超过 48 小时无更新，已转异常并通知`);
        await loadAll(true);
    } catch (e) { toast(e.message, true); }
});

$('#btnReset').addEventListener('click', async () => {
    try {
        await call('POST', '/reset');
        state.selectedId = null;
        toast('演示数据已重置');
        await loadAll(false);
    } catch (e) { toast(e.message, true); }
});

/* 启动：支持 ?select=<运单ID> 直接定位到某条运单（便于分享与截图） */
const preset = new URLSearchParams(location.search).get('select');
loadAll(false)
    .then(() => {
        if (preset && state.shipments.some(s => s.id === preset)) {
            return select(preset);
        }
        return null;
    })
    .catch(e => toast('初始化失败：' + e.message, true));
