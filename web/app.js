/* ============================================================
   罕见病知识图谱多跳推理系统 · 前端交互
   所有指标均来自 Java 后端 REST 接口实时计算
   ============================================================ */
const $ = id => document.getElementById(id);
const esc = s => String(s ?? '').replace(/[&<>"']/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
const fmt = (v, d = 3) => (typeof v === 'number' && isFinite(v)) ? v.toFixed(d) : '—';
const signed = (v, d = 3) => (typeof v === 'number' && isFinite(v)) ? (v >= 0 ? '+' : '') + v.toFixed(d) : '—';
const trunc = (s, n) => { s = String(s ?? ''); return s.length > n ? s.slice(0, n - 1) + '…' : s; };
const num = (id, def) => { const v = parseFloat($(id).value); return isFinite(v) ? v : def; };

const TYPE_COLOR = { P: '#4f6ef7', D: '#d98a1c', G: '#0f9d6e' };
const TYPE_FILL = { P: '#eef1ff', D: '#fff6e8', G: '#e9f9f2' };
const TYPE_CN = { P: '表型', D: '疾病', G: '基因' };
const REL_CN = {
  is_a: '父类', is_a_rev: '子类', has_phenotype: '表型', has_phenotype_rev: '关联疾病',
  causes: '致病基因', causes_rev: '关联疾病'
};
const ALGO_CN = { astar: 'A* 启发式', bfs: 'BFS 盲搜', mcts: 'MCTS' };
const MODE_CN = { none: 'LLM 关闭', naive: '盲信 LLM', arbited: '本体裁决器' };

const state = {
  tasks: [], realCases: [], meta: null, health: null,
  algo: 'astar', mode: 'none', view: 'lab', returnView: null,
  lastReason: null, gaTheta: null, wPrior: 0,
  traceCells: [], traceData: [], traceTimer: null, traceTotal: 0, traceHit: 0,
  exp: null, expRunning: null
};

/* ---------------- 基础工具 ---------------- */
async function api(path, body) {
  let res;
  try {
    const opt = body === undefined ? { method: 'GET' }
      : { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) };
    res = await fetch('/api' + path, opt);
  } catch (e) {
    throw new Error('无法连接 Java 后端（请确认已运行 start.bat / start.sh）');
  }
  let j;
  try { j = await res.json(); } catch (e) { throw new Error('后端返回非 JSON 响应（HTTP ' + res.status + '）'); }
  if (!j.ok) throw new Error(j.error || ('请求失败 HTTP ' + res.status));
  return j.data;
}

let toastTimer = null;
function toast(msg, isErr = false) {
  const t = $('toast');
  t.textContent = msg;
  t.classList.toggle('err', !!isErr);
  t.classList.add('show');
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => t.classList.remove('show'), 3200);
}

function setBusy(btn, busy, label) {
  if (!btn) return;
  btn.disabled = !!busy;
  btn.classList.toggle('loading', !!busy);
  if (label != null) btn.textContent = label;
}

const placeholder = (title, sub = '') =>
  `<div class="placeholder"><div class="ph-ring"></div><b>${esc(title)}</b>${sub ? `<span>${esc(sub)}</span>` : ''}</div>`;
const skeleton = () =>
  `<div class="skeleton"><div class="sk w50"></div><div class="sk tall"></div><div class="sk w70"></div></div>`;

/* ---------------- 初始化 ---------------- */
async function init() {
  bindEvents();
  renderArch();
  renderPrinciples();
  renderApiTable();
  renderKeyNumbers();
  setLabPlaceholders();

  try {
    const h = await api('/health');
    state.health = h;
    $('healthBadge').classList.add('up');
    $('healthText').textContent = `${h.backend} · ${h.node_count} 节点 · ${h.task_count} 任务`;
  } catch (e) {
    $('healthBadge').classList.add('down');
    $('healthText').textContent = '后端未连接';
    setVerdict('warn', '!', '无法连接 Java 后端', [['提示', '请先在 rare-disease-kg-system 目录运行 start.bat 或 start.sh']]);
    $('pathCanvas').innerHTML = placeholder('等待后端服务', '启动后刷新页面即可');
    toast(e.message, true);
    return;
  }

  try {
    const m = await api('/meta');
    state.meta = m;
    state.realCases = m.real_cases || [];
    const t = await api('/tasks?split=test&limit=100');
    state.tasks = t.items || [];
    populateTasks();
    if (state.tasks.length) await runReason();
  } catch (e) {
    toast('加载任务失败：' + e.message, true);
  }
}

function setLabPlaceholders() {
  $('kpis').innerHTML = '';
  $('pathCanvas').innerHTML = placeholder('正在加载病例并计算…');
  $('rankTable').innerHTML = placeholder('等待推理结果');
  $('algoCompare').innerHTML = placeholder('等待推理结果');
  $('traceGrid').innerHTML = '';
  $('explainBox').innerHTML = placeholder('等待推理结果');
  ['budgetChart', 'hallChart', 'matrixTable', 'gaChart', 'mlInfo'].forEach(id => {
    $(id).innerHTML = placeholder('尚未计算', '点击左侧「一键复现全部实验」');
  });
  $('budgetChart').dataset.filled = '';
  $('hallChart').dataset.filled = '';
  $('matrixTable').dataset.filled = '';
  $('gaChart').dataset.filled = '';
  $('mlInfo').dataset.filled = '';
}

/* ---------------- 事件绑定 ---------------- */
function bindEvents() {
  $('navTabs').addEventListener('click', e => {
    const b = e.target.closest('.tab');
    if (b) switchView(b.dataset.view);
  });

  /* 实验台控件：改动即重算，保证每次操作都有可见反馈 */
  $('taskSelect').addEventListener('change', () => { if (state.tasks.length) runReason(); });
  $('randomTaskBtn').addEventListener('click', () => {
    if (!state.tasks.length) return;
    const cur = $('taskSelect').value;
    const pool = state.tasks.filter(t => t.id !== cur);
    const pick = (pool.length ? pool : state.tasks)[Math.floor(Math.random() * (pool.length || state.tasks.length))];
    $('taskSelect').value = pick.id;
    runReason();
  });
  $('algoSeg').addEventListener('click', e => {
    const b = e.target.closest('.seg-btn');
    if (!b) return;
    state.algo = b.dataset.algo;
    [...$('algoSeg').children].forEach(x => x.classList.toggle('active', x === b));
    if (state.tasks.length) runReason();
  });
  $('modeSeg').addEventListener('click', e => {
    const b = e.target.closest('.seg-btn');
    if (!b) return;
    state.mode = b.dataset.mode;
    [...$('modeSeg').children].forEach(x => x.classList.toggle('active', x === b));
    $('hallWrap').hidden = state.mode === 'none';
    if (state.tasks.length) runReason();
  });
  $('budgetRange').addEventListener('input', () => { $('budgetVal').textContent = $('budgetRange').value + ' 节点'; });
  $('budgetRange').addEventListener('change', () => { if (state.tasks.length) runReason(); });
  $('hallRange').addEventListener('input', () => { $('hallVal').textContent = (+$('hallRange').value).toFixed(2); });
  $('hallRange').addEventListener('change', () => { if (state.mode !== 'none' && state.tasks.length) runReason(); });
  ['r3', 'r4', 'r2', 'fIdx', 'dIdx'].forEach(id => $(id).addEventListener('change', () => { if (state.tasks.length) runReason(); }));
  ['lam', 'eps', 'beta', 'gamma'].forEach(id => $(id).addEventListener('change', () => { state.wPrior = 0; if (state.tasks.length) runReason(); }));
  $('runBtn').addEventListener('click', () => runReason());
  $('playBtn').addEventListener('click', togglePlay);
  $('applyGaBtn').addEventListener('click', () => applyGaParams(true));

  /* 图谱浏览器 */
  $('nodeSearchBtn').addEventListener('click', () => searchNode());
  $('nodeInput').addEventListener('keydown', e => { if (e.key === 'Enter') searchNode(); });
  $('backToLabBtn').addEventListener('click', () => switchView('lab'));
  document.querySelectorAll('.quick-node').forEach(b => b.addEventListener('click', () => {
    state.returnView = null;
    switchView('graph');
    searchNode(b.dataset.node);
  }));
  document.querySelectorAll('.chip-btn').forEach(b => b.addEventListener('click', () => searchNode(b.dataset.node)));
  $('nodeInfo').addEventListener('click', e => {
    const b = e.target.closest('.edge-item');
    if (b && b.dataset.node) searchNode(b.dataset.node);
  });
  $('nodeCanvas').addEventListener('click', e => {
    const g = e.target.closest('[data-node]');
    if (g) searchNode(g.dataset.node);
  });
  $('pathCanvas').addEventListener('click', e => {
    const g = e.target.closest('[data-node]');
    if (g) openNode(g.dataset.node);
  });
  $('traceGrid').addEventListener('click', e => {
    const c = e.target.closest('.trace-cell');
    if (!c) return;
    const t = state.traceData[+c.dataset.i];
    if (t) openNode(t.id);
  });

  /* 消融实验 */
  $('runAllBtn').addEventListener('click', () => runAllExperiments());
  document.querySelectorAll('[data-exp]').forEach(b => b.addEventListener('click', () => runSingle(b.dataset.exp)));
  $('capSelect').addEventListener('change', () => {
    const cap = $('capSelect').value;
    $('expScope').textContent = `test · ${cap} 题`;
    if (state.exp) updateExpStatus('任务规模已变更，点击左侧重新计算', 'idle');
  });
  $('gaFoot').addEventListener('click', e => {
    if (e.target.closest('[data-apply-ga]')) applyGaParams(true, true);
  });

  document.addEventListener('keydown', e => {
    if (e.code === 'Space' && state.view === 'lab'
      && !/INPUT|SELECT|TEXTAREA|BUTTON|SUMMARY/.test(document.activeElement.tagName)) {
      e.preventDefault();
      togglePlay();
    }
  });
}

function switchView(view) {
  state.view = view;
  document.querySelectorAll('.tab').forEach(t => t.classList.toggle('active', t.dataset.view === view));
  document.querySelectorAll('.view').forEach(v => v.classList.toggle('active', v.id === 'view-' + view));
  document.querySelectorAll('.side-panel').forEach(p => p.classList.toggle('active', p.dataset.panel === view));
  $('backToLabBtn').hidden = state.returnView !== 'lab';

  if (view === 'graph') setTimeout(() => $('nodeInput').focus(), 60);
  if ((view === 'ablation' || view === 'arch') && !state.exp && !state.expRunning) {
    runAllExperiments();
  }
}

/* ---------------- 01 推理实验台 ---------------- */
function populateTasks() {
  const sel = $('taskSelect');
  sel.innerHTML = '';
  const realIds = new Set(state.realCases.map(t => t.id));
  const real = state.tasks.filter(t => realIds.has(t.id));
  const others = state.tasks.filter(t => !realIds.has(t.id));
  const opt = t => {
    const o = document.createElement('option');
    o.value = t.id;
    o.textContent = `${t.disease_name || t.disease} · ${t.alias || t.id} · ${t.id}`;
    return o;
  };
  if (real.length) {
    const g1 = document.createElement('optgroup'); g1.label = '真实病例';
    real.forEach(t => g1.appendChild(opt(t)));
    sel.appendChild(g1);
  }
  if (others.length) {
    const g2 = document.createElement('optgroup'); g2.label = '测试集任务';
    others.forEach(t => g2.appendChild(opt(t)));
    sel.appendChild(g2);
  }
  const first = (real[0] || state.tasks[0]);
  if (first) sel.value = first.id;
}

function reasonPayload() {
  return {
    task_id: $('taskSelect').value,
    algo: state.algo,
    budget: +$('budgetRange').value,
    llm_mode: state.mode,
    hallucination_rate: +$('hallRange').value,
    miss_rate: 0.1,
    r3: $('r3').checked, r4: $('r4').checked, r2: $('r2').checked,
    lam: num('lam', 0.4), eps: num('eps', 1.0), beta: num('beta', 1.0), gamma: num('gamma', 0.0),
    f_idx: +$('fIdx').value, d_idx: +$('dIdx').value, w_prior: state.wPrior || 0
  };
}

let reasonSeq = 0;
async function runReason() {
  const seq = ++reasonSeq;
  const btn = $('runBtn');
  setBusy(btn, true, '计算中…');
  try {
    const d = await api('/reason', reasonPayload());
    if (seq !== reasonSeq) return;
    state.lastReason = d;
    renderReason(d);
  } catch (e) {
    if (seq === reasonSeq) toast('推理失败：' + e.message, true);
  } finally {
    if (seq === reasonSeq) setBusy(btn, false, '运行多跳推理');
  }
}

function setVerdict(kind, icon, text, chips) {
  const v = $('verdict');
  v.classList.remove('ok', 'warn');
  if (kind) v.classList.add(kind);
  $('verdictIcon').textContent = icon || '…';
  $('conclusion').textContent = text || '';
  $('runMeta').innerHTML = (chips || []).map(([label, val, cls]) =>
    `<span class="chip ${cls || ''}">${esc(label)}${val != null ? `<b>${esc(val)}</b>` : ''}</span>`).join('');
}

function renderReason(d) {
  const m = d.metrics || {};
  const hit = !!m.hit10;
  setVerdict(hit ? 'ok' : 'warn', hit ? '✓' : '!', d.conclusion, [
    ['算法 ', ALGO_CN[d.algo] || d.algo, 'acc'],
    ['预算 ', d.budget + ' 节点'],
    [MODE_CN[d.mode] || d.mode, d.mode === 'none' ? null : ' · 幻觉率 ' + (+$('hallRange').value).toFixed(2), d.mode === 'naive' ? 'bad' : d.mode === 'arbited' ? 'ok' : ''],
    ['启发参数 ', `λ ${num('lam', .4).toFixed(2)} · ε ${num('eps', 1).toFixed(2)} · β ${num('beta', 1).toFixed(2)} · γ ${num('gamma', 0).toFixed(2)}`],
    ['规则 ', [d.rules.r3 ? 'R3' : null, d.rules.r4 ? 'R4' : null, d.rules.r2 ? 'R2' : null].filter(Boolean).join(' ') || '无']
  ]);

  const rankTxt = (m.rank != null && m.rank <= 10) ? '#' + m.rank : '>10';
  $('kpis').innerHTML = [
    {
      k: 'Top-10 命中', v: hit ? '命中' : '未命中', cls: hit ? 'good' : 'bad',
      s: `Top-1 ${m.hit1 ? '命中' : '未命中'} · MRR ${fmt(m.mrr)}`
    },
    { k: '真值排名', v: rankTxt, cls: '', s: `n2t 第 ${m.n2t} 步首次访问真值基因` },
    { k: '访问节点', v: String(m.visited), cls: '', s: `统一预算 ${d.budget} · 冗余访问 ${m.redundant}` },
    { k: '候选基因路径', v: String(m.n_paths), cls: '', s: `规则过滤后保留 ${m.paths_after_rules} 条` }
  ].map(x => `<div class="kpi"><div class="k"><i></i>${esc(x.k)}</div>
      <div class="v ${x.cls}">${esc(x.v)}</div><div class="s">${esc(x.s)}</div></div>`).join('');

  renderPath(d.highlight_path);
  renderRank(d.ranking || []);
  renderCompare(d.algo_compare || [], d.algo);
  renderTrace(d.visit_trace || [], d.highlight_path);
  renderExplain(d);
}

function renderPath(path) {
  const box = $('pathCanvas');
  if (!path || !path.node_details || !path.node_details.length) {
    box.innerHTML = placeholder('当前预算下尚未到达基因节点', '增大预算或切换算法后重试');
    return;
  }
  const nodes = path.node_details;
  const edges = path.edges || [];
  const n = nodes.length;
  const nodeW = 128, nodeH = 64, gap = 62, padX = 20, top = 12;
  const W = padX * 2 + n * nodeW + Math.max(0, n - 1) * gap;
  const H = top + nodeH + 46;
  const cy = top + nodeH / 2;
  const cx = i => padX + nodeW / 2 + i * (nodeW + gap);

  let s = `<svg class="path-svg" width="${W}" height="${H}" viewBox="0 0 ${W} ${H}" role="img" aria-label="多跳推理链">`;
  s += `<defs><marker id="arrowHead" markerWidth="8" markerHeight="8" refX="6" refY="4" orient="auto">
          <path d="M0,0 L8,4 L0,8 Z" fill="#94a3b8"/></marker></defs>`;

  for (let i = 0; i < edges.length && i < n - 1; i++) {
    const x1 = cx(i) + nodeW / 2, x2 = cx(i + 1) - nodeW / 2;
    const mx = (x1 + x2) / 2;
    const act = edges[i].act || '';
    s += `<line x1="${x1}" y1="${cy}" x2="${x2 - 2}" y2="${cy}" stroke="#94a3b8" stroke-width="1.6" stroke-dasharray="4 3" marker-end="url(#arrowHead)"/>`;
    s += `<text x="${mx}" y="${cy - 10}" text-anchor="middle" font-size="9.5" fill="#64748b">${esc(act)}</text>`;
    s += `<text x="${mx}" y="${cy + 15}" text-anchor="middle" font-size="9" fill="#94a3b8" font-family="Consolas,monospace">${fmt(edges[i].cost, 2)}</text>`;
  }

  nodes.forEach((nd, i) => {
    const x = cx(i), left = x - nodeW / 2;
    const col = TYPE_COLOR[nd.type] || '#64748b';
    const fill = TYPE_FILL[nd.type] || '#f8fafc';
    const tip = `${nd.type} · ${nd.id} · ${nd.name} · IC ${fmt(nd.ic, 2)}（${TYPE_CN[nd.type] || nd.type}）`;
    s += `<g class="path-node" data-node="${esc(nd.id)}">
      <title>${esc(tip)} · 点击查看图谱</title>
      <rect x="${left}" y="${top}" width="${nodeW}" height="${nodeH}" rx="11" fill="${fill}" stroke="${col}" stroke-width="1.5"/>
      <text x="${left + 10}" y="${top + 16}" font-size="9.5" font-weight="700" fill="${col}">${esc(nd.type)} · ${TYPE_CN[nd.type] || ''}</text>
      <text x="${left + nodeW - 9}" y="${top + 16}" text-anchor="end" font-size="8.5" fill="#94a3b8" font-family="Consolas,monospace">IC ${fmt(nd.ic, 2)}</text>
      <text x="${x}" y="${top + 36}" text-anchor="middle" font-size="9.8" font-weight="600" fill="#1e293b">${esc(trunc(nd.name, 18))}</text>
      <text x="${x}" y="${top + 52}" text-anchor="middle" font-size="8.6" fill="#64748b" font-family="Consolas,monospace">${esc(nd.id)}</text>
    </g>`;
  });
  s += '</svg>';

  const gene = nodes[n - 1];
  const foot = `<div class="chain-foot">
    <span>候选基因 <b>${esc(gene.id)}</b> ${esc(gene.name || '')}</span>
    <span>跳数 <b>${edges.length}</b></span>
    <span>总代价 g(π) <b>${fmt(path.g, 3)}</b></span>
    <span>覆盖疾病 <b>${Array.isArray(path.diseases) ? path.diseases.length : (path.diseases != null ? 1 : 0)}</b></span>
  </div>`;
  box.innerHTML = s + foot;
}

function renderRank(ranking) {
  const box = $('rankTable');
  if (!ranking.length) { box.innerHTML = placeholder('暂无候选基因', '当前预算下未生成到达基因的路径'); return; }
  const maxScore = Math.max(...ranking.map(r => r.score || 0), 1e-9);
  let h = '<table><thead><tr><th>#</th><th>候选基因</th><th class="num">得分</th><th>判定</th></tr></thead><tbody>';
  ranking.forEach(r => {
    const w = Math.max(4, Math.round((r.score || 0) / maxScore * 100));
    const fake = r.exists_in_kg === false;
    h += `<tr class="${r.is_truth ? 'hit' : ''}${fake ? ' fake' : ''}">
      <td class="rank-num">${r.rank}</td>
      <td><div><code>${esc(r.id)}</code></div><div class="hint">${esc(r.name || '')}</div></td>
      <td class="num"><div class="score-cell"><span class="score-bar"><i style="width:${w}%"></i></span>${fmt(r.score, 4)}</div></td>
      <td>${r.is_truth ? '<span class="badge g">真值</span>' : fake ? '<span class="badge r">虚构</span>' : '<span class="badge n">候选</span>'}</td>
    </tr>`;
  });
  box.innerHTML = h + '</tbody></table>';
}

function renderCompare(rows, curAlgo) {
  const box = $('algoCompare');
  if (!rows.length) { box.innerHTML = placeholder('暂无对比数据'); return; }
  const isCurrent = r => (curAlgo === 'bfs' && r.algo === 'bfs') || (curAlgo === 'mcts' && r.algo === 'mcts')
    || (curAlgo === 'astar' && r.name === 'A*(h1)');
  let h = '<table><thead><tr><th>算法</th><th class="num">Top-10</th><th class="num">真值排名</th><th class="num">n2t</th><th class="num">访问</th></tr></thead><tbody>';
  rows.forEach(r => {
    h += `<tr class="${isCurrent(r) ? 'current' : ''}">
      <td>${esc(r.name)}${isCurrent(r) ? ' <span class="badge b">当前</span>' : ''}</td>
      <td class="num">${r.top10 ? '<span style="color:var(--ok);font-weight:700">✓</span>' : '<span style="color:var(--bad)">✗</span>'}</td>
      <td class="num">${r.rank != null && r.rank <= 10 ? r.rank : '>10'}</td>
      <td class="num">${r.n2t}</td>
      <td class="num">${r.visited}</td>
    </tr>`;
  });
  box.innerHTML = h + '</tbody></table>';
}

/* 搜索足迹 */
function summaryTraceInfo() {
  $('traceInfo').textContent = `${state.traceTotal} 次访问 · 路径高亮 ${state.traceHit} 个`;
}
function stopPlayback(reset) {
  if (state.traceTimer) { clearInterval(state.traceTimer); state.traceTimer = null; }
  $('playBtn').textContent = '▶ 播放';
  if (reset) {
    state.traceCells.forEach(c => c.classList.remove('cur'));
    summaryTraceInfo();
  }
}
function togglePlay() {
  const cells = state.traceCells;
  if (!cells || !cells.length) { toast('暂无可回放的搜索足迹'); return; }
  if (state.traceTimer) { stopPlayback(true); return; }
  cells.forEach(c => c.classList.remove('cur'));
  let i = 0;
  $('playBtn').textContent = '⏸ 暂停';
  state.traceTimer = setInterval(() => {
    cells.forEach(c => c.classList.remove('cur'));
    if (i >= cells.length) {
      cells[cells.length - 1].classList.add('cur');
      $('traceInfo').textContent = `${cells.length} / ${cells.length}`;
      stopPlayback(false);
      return;
    }
    const c = cells[i];
    c.classList.add('cur');
    c.scrollIntoView({ block: 'nearest' });
    $('traceInfo').textContent = `${i + 1} / ${cells.length} · ${state.traceData[i].id}`;
    i++;
  }, 85);
}

function renderTrace(trace, highlight) {
  stopPlayback(true);
  state.traceData = trace;
  state.traceTotal = trace.length;
  const hl = new Set((highlight && highlight.nodes) || []);
  state.traceHit = hl.size;
  const box = $('traceGrid');
  if (!trace.length) {
    box.innerHTML = placeholder('本次搜索没有访问记录');
    state.traceCells = [];
    $('traceInfo').textContent = '0 次访问';
    return;
  }
  box.innerHTML = trace.map((t, i) =>
    `<button type="button" class="trace-cell ${t.type} ${hl.has(t.id) ? 'on' : ''}" data-i="${i}"
      title="#${t.order} ${esc(t.id)} · ${esc(t.name)}（${t.type}，IC ${fmt(t.ic, 2)}）">${t.order}</button>`).join('');
  state.traceCells = [...box.querySelectorAll('.trace-cell')];
  summaryTraceInfo();
}

/* 解释与审计 */
function renderExplain(d) {
  const box = $('explainBox');
  if (d.mode === 'none' || !d.explanation) {
    box.innerHTML = `<div class="note-box">
      <b>当前为纯符号推理模式</b>
      <span>未调用 LLM 语义引导。切换到「盲信」可观察幻觉如何让 Top-1 下滑；切换到「裁决器」可查看编造节点被存在性硬判定拦截，以及解释文本的 ID 审计结果。</span>
    </div>`;
    return;
  }
  const audit = d.explanation_audit || {};
  const abs = d.arbiter_stats || {};
  const calls = d.llm_calls || {};
  const bad = audit.hallucinated || [];
  const blockedIds = d.arbiter_blocked_ids || [];

  let safe = esc(d.explanation || '');
  bad.forEach(id => { const e = esc(id); safe = safe.split(e).join(`<span class="badge r">${e}</span>`); });

  const callSum = (calls.propose || 0) + (calls.reward || 0) + (calls.explain || 0);
  let h = `<div class="explain-text">${safe}</div>`;
  h += `<div class="audit ${bad.length ? 'bad' : ''}">
    <div class="audit-grid">
      <div class="audit-cell"><b>${audit.total ?? 0}</b><span>解释内本体 ID</span></div>
      <div class="audit-cell ${bad.length ? 'danger' : 'ok'}"><b>${bad.length}</b><span>检出编造 ID</span></div>
      <div class="audit-cell ${abs.blocked ? 'ok' : ''}"><b>${abs.blocked ?? 0}</b><span>裁决器拦截</span></div>
      <div class="audit-cell"><b>${callSum}</b><span>LLM 调用</span></div>
    </div>
    <div class="audit-ids">节点存在性检查 <b>${abs.checked ?? 0}</b> 次 · LLM 调用分布：提案 ${calls.propose ?? 0} / 打分 ${calls.reward ?? 0} / 解释 ${calls.explain ?? 0}</div>
    ${blockedIds.length ? `<div class="audit-ids">拦截的虚构节点：${blockedIds.map(id => `<code>${esc(id)}</code>`).join(' ')}</div>` : ''}
  </div>`;
  box.innerHTML = h;
}

/* ---------------- 02 图谱浏览器 ---------------- */
function openNode(id) {
  if (state.view === 'lab') state.returnView = 'lab';
  switchView('graph');
  $('nodeInput').value = id;
  $('backToLabBtn').hidden = state.returnView !== 'lab';
  searchNode(id);
}

let nodeSeq = 0;
async function searchNode(idArg) {
  const id = (idArg != null ? String(idArg) : $('nodeInput').value).trim();
  if (!id) { toast('请输入节点 ID'); $('nodeInput').focus(); return; }
  const seq = ++nodeSeq;
  $('nodeInput').value = id;
  setBusy($('nodeSearchBtn'), true, '查询中…');
  $('nodeMetaTag').textContent = '';
  try {
    const d = await api('/node?id=' + encodeURIComponent(id));
    if (seq !== nodeSeq) return;
    renderNode(d);
  } catch (e) {
    if (seq === nodeSeq) toast('节点查询失败：' + e.message, true);
  } finally {
    if (seq === nodeSeq) setBusy($('nodeSearchBtn'), false, '查询节点');
  }
}

function renderNode(d) {
  const info = $('nodeInfo'), canvas = $('nodeCanvas');
  if (!d.found) {
    info.innerHTML = `<div class="notfound">
      <b>节点不存在于官方知识图谱</b>
      <p><code>${esc(d.id)}</code> 未出现在官方 KG 节点表中。这通常意味着它是 LLM 编造的「结构幻觉」节点——推理扩展阶段会被本体裁决器直接拦截，解释文本也会被 ID 审计标记。</p>
    </div>`;
    canvas.innerHTML = placeholder('无邻域可展示', '虚构节点不会进入推理图');
    return;
  }
  const n = d.node;
  const edges = d.edges || [];
  const icMax = (state.meta && state.meta.ic_max) || 10;
  const icW = Math.max(3, Math.min(100, (d.ic || 0) / icMax * 100));

  let h = `<div class="node-title">
    <span class="type-pill ${esc(n.type)}">${esc(n.type)} · ${TYPE_CN[n.type] || ''}</span>
    <b>${esc(n.name)}</b><code>${esc(n.id)}</code>
  </div>
  <dl class="kv">
    <dt>节点 ID</dt><dd><code>${esc(n.id)}</code></dd>
    <dt>类型</dt><dd>${esc(TYPE_CN[n.type] || n.type)}（${esc(n.type)}）</dd>
    <dt>名称</dt><dd>${esc(n.name)}</dd>
    <dt>信息量 IC</dt><dd><div class="ic-bar"><span class="score-bar"><i style="width:${icW}%"></i></span><span>${fmt(d.ic, 4)}</span></div></dd>
    ${n.level != null ? `<dt>层级</dt><dd>L${esc(n.level)}</dd>` : ''}
    ${n.alias ? `<dt>真实别名</dt><dd>${esc(n.alias)}</dd>` : ''}
  </dl>
  <div class="sub-head"><span>邻接关系</span><span class="hint">${edges.length} 条</span></div>`;
  if (edges.length) {
    h += `<div class="edge-list">` + edges.slice(0, 80).map(e =>
      `<button type="button" class="edge-item" data-node="${esc(e.from)}">
        <span class="rel">${esc(REL_CN[e.relation] || e.relation)}</span>
        <i class="dot ${esc(e.type.toLowerCase())}"></i>
        <span class="eid">${esc(e.from)}</span>
        <span class="ename">${esc(e.name || '')}</span>
      </button>`).join('') + `</div>`;
    if (edges.length > 80) h += `<div class="hint" style="margin-top:6px">仅展示前 80 条，共 ${edges.length} 条。</div>`;
  } else {
    h += `<div class="hint">该节点没有邻接边。</div>`;
  }
  info.innerHTML = h;

  /* 局部邻域：中心节点 + 右侧邻居列表（曲线连接，宽度自适应卡片） */
  const list = edges.slice(0, 10);
  if (!list.length) { canvas.innerHTML = placeholder('该节点暂无邻接边'); return; }
  const cw = canvas.clientWidth;
  const W = Math.max(340, Math.round(cw > 0 ? cw : 380));
  const rowH = 42, topPad = 22;
  const H = Math.max(170, list.length * rowH + topPad * 2);
  const cy = H / 2;
  const cLeft = 8, cW = 112, cH = 58;
  const nbX = cLeft + cW + 42, nbW = W - nbX - 8;
  const nameMax = Math.max(8, Math.floor((nbW - 30) / 9.2));
  const col = TYPE_COLOR[n.type] || '#64748b';
  const fill = TYPE_FILL[n.type] || '#fafbfc';

  let s = `<svg class="path-svg nb-svg" width="${W}" height="${H}" viewBox="0 0 ${W} ${H}" role="img" aria-label="节点局部邻域">`;
  const ys = i => topPad + i * rowH + rowH / 2;
  list.forEach((e, i) => {
    const ey = ys(i);
    s += `<path d="M ${cLeft + cW} ${cy} C ${cLeft + cW + 22} ${cy}, ${nbX - 26} ${ey}, ${nbX} ${ey}" fill="none" stroke="#cbd5e1" stroke-width="1.3"/>`;
  });
  s += `<g>
    <rect x="${cLeft}" y="${cy - cH / 2}" width="${cW}" height="${cH}" rx="12" fill="${fill}" stroke="${col}" stroke-width="1.8"/>
    <text x="${cLeft + 10}" y="${cy - 15}" font-size="9.2" font-weight="700" fill="${col}">${esc(n.type)} · ${TYPE_CN[n.type] || ''}</text>
    <text x="${cLeft + cW / 2}" y="${cy + 3}" text-anchor="middle" font-size="10.2" font-weight="600" fill="#1e293b">${esc(trunc(n.name, 11))}</text>
    <text x="${cLeft + cW / 2}" y="${cy + 18}" text-anchor="middle" font-size="8.2" fill="#64748b" font-family="Consolas,monospace">${esc(n.id)}</text>
  </g>`;
  list.forEach((e, i) => {
    const ey = ys(i);
    const ec = TYPE_COLOR[e.type] || '#64748b';
    s += `<g class="nb-node" data-node="${esc(e.from)}">
      <title>${esc(e.from)} · ${esc(e.name || '')}（${REL_CN[e.relation] || e.relation}）· 点击跳转</title>
      <rect x="${nbX}" y="${ey - 16}" width="${nbW}" height="32" rx="8" fill="#ffffff" stroke="#e6e9ef" stroke-width="1"/>
      <circle cx="${nbX + 13}" cy="${ey}" r="4" fill="${ec}"/>
      <text x="${nbX + 24}" y="${ey - 1}" font-size="9.6" font-weight="600" fill="#0f172a" font-family="Consolas,monospace">${esc(e.from)}</text>
      <text x="${nbX + 24}" y="${ey + 11}" font-size="9" fill="#64748b">${esc(REL_CN[e.relation] || e.relation)} · ${esc(trunc(e.name || '', nameMax))}</text>
    </g>`;
  });
  s += '</svg>';
  if (edges.length > list.length) s += `<div class="hint" style="margin-top:6px">仅展示前 ${list.length} 条邻接边，共 ${edges.length} 条。</div>`;
  canvas.innerHTML = s;
}

/* ---------------- 03 消融实验 ---------------- */
const EXP = {
  budget: {
    el: 'budgetChart', title: '预算扫描', btn: '预算扫描',
    path: cap => `/experiments/budget-sweep?cap=${cap}`,
    render: d => renderBudget(d)
  },
  hall: {
    el: 'hallChart', title: '幻觉消融', btn: '幻觉消融',
    path: cap => `/experiments/llm-ablation?cap=${cap}&budget=40`,
    render: d => renderHall(d)
  },
  matrix: {
    el: 'matrixTable', title: '配置矩阵', btn: '配置矩阵',
    path: cap => `/experiments/matrix?cap=${cap}&budget=20`,
    render: d => renderMatrix(d)
  },
  ga: {
    el: 'gaChart', title: 'GA 优化', btn: 'GA 优化',
    path: cap => `/experiments/ga?budget=20&generations=25&pop_size=24&cap=${cap}`,
    render: d => renderGa(d)
  },
  ml: {
    el: 'mlInfo', title: 'ML 评估', btn: 'ML 评估',
    path: cap => `/experiments/ml?budget=20&cap=${cap}`,
    render: d => renderMl(d)
  }
};

function setSectionState(key, st) {
  const def = EXP[key];
  const dotEl = document.querySelector(`.status-dot[data-sec="${key}"]`);
  if (dotEl) dotEl.className = 'status-dot ' + (st === 'loading' ? 'loading' : st === 'done' ? 'done' : st === 'error' ? 'error' : '');
  const el = $(def.el);
  if (st === 'loading' && el && el.dataset.filled !== '1') el.innerHTML = skeleton();
}

function updateExpStatus(text, kind) {
  const el = $('expStatus');
  el.textContent = text;
  el.style.color = kind === 'ok' ? 'var(--ok)' : kind === 'err' ? 'var(--bad)' : 'var(--muted)';
}

async function runAllExperiments() {
  if (state.expRunning) return state.expRunning;
  const cap = +$('capSelect').value;
  const btn = $('runAllBtn');
  setBusy(btn, true, '计算中…');
  $('expScope').textContent = `test · ${cap} 题`;
  updateExpStatus('正在并行计算 5 组实验…', 'idle');
  Object.keys(EXP).forEach(k => setSectionState(k, 'loading'));
  const t0 = performance.now();
  const keys = Object.keys(EXP);

  state.expRunning = (async () => {
    const results = await Promise.all(keys.map(async k => {
      try {
        const d = await api(EXP[k].path(cap));
        state.exp = state.exp || {};
        state.exp[k] = d;
        EXP[k].render(d);
        const el = $(EXP[k].el);
        if (el) el.dataset.filled = '1';
        setSectionState(k, 'done');
        return true;
      } catch (e) {
        setSectionState(k, 'error');
        toast(`${EXP[k].title} 计算失败：${e.message}`, true);
        return false;
      }
    }));
    const sec = ((performance.now() - t0) / 1000).toFixed(1);
    const okN = results.filter(Boolean).length;
    if (okN === keys.length) updateExpStatus(`计算完成 · ${okN}/${keys.length} 组 · ${sec}s`, 'ok');
    else updateExpStatus(`部分完成 ${okN}/${keys.length} · ${sec}s`, 'err');
    renderKeyNumbers();
    return true;
  })().finally(() => {
    state.expRunning = null;
    setBusy(btn, false, '一键复现全部实验');
  });
  return state.expRunning;
}

async function runSingle(key) {
  const def = EXP[key];
  const cap = +$('capSelect').value;
  const btn = document.querySelector(`[data-exp="${key}"]`);
  setBusy(btn, true, def.title + '…');
  setSectionState(key, 'loading');
  try {
    const d = await api(def.path(cap));
    state.exp = state.exp || {};
    state.exp[key] = d;
    def.render(d);
    $(def.el).dataset.filled = '1';
    setSectionState(key, 'done');
    renderKeyNumbers();
    toast(`${def.title} 已更新（${cap} 题）`);
  } catch (e) {
    setSectionState(key, 'error');
    toast(`${def.title} 计算失败：${e.message}`, true);
  } finally {
    setBusy(btn, false, def.btn);
  }
}

/* 折线图：labels + 与标签等长的数值数组 */
function lineChart(el, cfg) {
  const W = 640, H = 292, L = 44, R = 16, T = 26, B = 46;
  const labels = cfg.labels || [];
  const n = labels.length;
  const yMax = cfg.yMax || 1;
  const plotW = W - L - R, plotH = H - T - B;
  const xAt = i => n <= 1 ? L + plotW / 2 : L + i * plotW / (n - 1);
  const yAt = v => H - B - Math.max(0, Math.min(1, (v == null ? 0 : v) / yMax)) * plotH;

  let s = `<svg class="chart-svg" viewBox="0 0 ${W} ${H}" role="img" aria-label="${esc(cfg.aria || '折线图')}">`;
  if (cfg.yTitle) s += `<text x="${L}" y="13" class="chart-axis" font-size="10.5">${esc(cfg.yTitle)}</text>`;

  for (let k = 0; k <= 5; k++) {
    const v = yMax * k / 5;
    const y = yAt(v);
    s += `<line x1="${L}" y1="${y}" x2="${W - R}" y2="${y}" stroke="#eef1f5" stroke-width="1"/>`;
    s += `<text x="${L - 7}" y="${y + 3.5}" text-anchor="end" class="chart-tip">${v.toFixed(2)}</text>`;
  }
  s += `<line x1="${L}" y1="${H - B}" x2="${W - R}" y2="${H - B}" stroke="#dbe1ea" stroke-width="1"/>`;

  const stride = n <= 9 ? 1 : Math.ceil(n / 8);
  labels.forEach((lb, i) => {
    if (i % stride !== 0 && i !== n - 1) return;
    s += `<text x="${xAt(i)}" y="${H - B + 17}" text-anchor="middle" class="chart-axis">${esc(lb)}</text>`;
  });
  if (cfg.xTitle) s += `<text x="${L + plotW / 2}" y="${H - 7}" text-anchor="middle" class="chart-axis" font-size="10.5">${esc(cfg.xTitle)}</text>`;

  (cfg.series || []).forEach(se => {
    const vals = se.values || [];
    let seg = [];
    const flush = () => {
      if (seg.length > 1) {
        s += `<polyline fill="none" stroke="${se.color}" stroke-width="2.2" stroke-linejoin="round" stroke-linecap="round"
          ${se.dash ? `stroke-dasharray="${se.dash}"` : ''} points="${seg.join(' ')}"/>`;
      }
      seg = [];
    };
    vals.forEach((v, i) => {
      if (v == null || !isFinite(v)) { flush(); return; }
      seg.push(`${xAt(i)},${yAt(v)}`);
    });
    flush();

    if (se.markers !== false) {
      vals.forEach((v, i) => {
        if (v == null || !isFinite(v)) return;
        const x = xAt(i), y = yAt(v);
        const tip = `${se.name} · ${labels[i]}：${v.toFixed(3)}`;
        s += `<circle cx="${x}" cy="${y}" r="8" fill="transparent"><title>${esc(tip)}</title></circle>`;
        s += `<circle cx="${x}" cy="${y}" r="3.1" fill="#ffffff" stroke="${se.color}" stroke-width="2" pointer-events="none"/>`;
      });
    }
  });
  s += '</svg>';

  const legend = `<div class="legend" style="justify-content:center;margin-top:6px">` +
    (cfg.series || []).map(se => `<span><i style="background:${se.color}"></i>${esc(se.name)}</span>`).join('') + '</div>';
  el.innerHTML = s + legend + (cfg.insight ? `<div class="insight">${cfg.insight}</div>` : '');
}

function renderBudget(d) {
  const budgets = ((d.meta && d.meta.budgets) || Object.keys(d).filter(k => k !== 'meta').map(Number)).map(Number).sort((a, b) => a - b);
  const labels = budgets.map(String);
  const col = { bfs: '#94a3b8', h0: '#d98a1c', h1: '#3b5bdb', mcts: '#0f9d6e' };
  const names = { bfs: 'BFS 盲搜', h0: 'A*(h0)=UCS', h1: 'A*(h1)', mcts: 'MCTS' };
  const series = Object.keys(names).map(k => ({
    name: names[k], color: col[k],
    values: budgets.map(b => { const row = d[String(b)]; return row && row[k] ? row[k].top10 : null; })
  }));

  let insight = '';
  const b15 = d['15'] || (budgets.length > 2 ? d[String(budgets[2])] : null);
  const bRef = d['15'] ? 15 : budgets[2];
  if (b15 && b15.h1 && b15.bfs) {
    const ratio = b15.bfs.top10 > 0 ? (b15.h1.top10 / b15.bfs.top10).toFixed(1) + '×' : '—';
    let chase = '';
    for (const b of budgets) {
      const r = d[String(b)];
      if (r && r.bfs && r.bfs.top10 >= 0.999) { chase = `；预算 ${b} 起 BFS 追平至 ${fmt(r.bfs.top10)}`; break; }
    }
    insight = `预算 <b>${bRef}</b>：A*(h1) Top-10 <b>${fmt(b15.h1.top10)}</b> vs BFS <b>${fmt(b15.bfs.top10)}</b>（${ratio}）${chase}。`;
  }
  lineChart($('budgetChart'), {
    labels, series, yMax: 1, yTitle: 'Top-10 命中率', xTitle: '统一预算（唯一访问节点数）', aria: '预算扫描折线图', insight
  });
}

function renderHall(d) {
  const rates = Object.keys(d).filter(k => k !== 'meta' && k !== 'baseline' && isFinite(+k)).map(Number).sort((a, b) => a - b);
  const labels = rates.map(r => r.toFixed(1));
  const base = d.baseline ? d.baseline.top1 : null;
  const series = [
    { name: '盲信 LLM', color: '#dc2626', values: rates.map(r => (d[String(r)] && d[String(r)].naive) ? d[String(r)].naive.top1 : null) },
    { name: '本体裁决器', color: '#0f9d6e', values: rates.map(r => (d[String(r)] && d[String(r)].arbited) ? d[String(r)].arbited.top1 : null) },
    { name: '无 LLM 基线', color: '#3b5bdb', values: rates.map(() => base), dash: '5 4', markers: false }
  ];

  let insight = '';
  const maxRate = rates[rates.length - 1];
  const row = maxRate != null ? d[String(maxRate)] : null;
  if (row && row.naive && row.arbited) {
    const blocked = (d.meta && d.meta.total_blocked) || 0;
    insight = `幻觉率 <b>${maxRate.toFixed(1)}</b>：盲信 Top-1 <b>${fmt(row.naive.top1)}</b> → 裁决器 <b>${fmt(row.arbited.top1)}</b>（无 LLM 基线 ${fmt(base)}）；全过程累计拦截 <b>${blocked}</b> 个编造节点（漏检率 ${fmt((d.meta && d.meta.miss_rate) || 0.1, 2)}）。`;
  }
  lineChart($('hallChart'), {
    labels, series, yMax: 1, yTitle: 'Top-1 命中率', xTitle: 'LLM 幻觉率', aria: '幻觉消融折线图', insight
  });
}

function renderMatrix(d) {
  const keys = Object.keys(d).filter(k => k !== 'meta').sort((a, b) => parseInt(a.slice(1), 10) - parseInt(b.slice(1), 10));
  if (!keys.length) { $('matrixTable').innerHTML = placeholder('暂无矩阵数据'); return; }
  const maxTop1 = Math.max(...keys.map(k => d[k].top1 || 0));

  let h = '<table class="matrix-table"><thead><tr><th>配置</th><th class="num">Top-1</th><th class="num">Top-5</th><th class="num">Top-10</th><th class="num">MRR</th><th class="num">n2t</th><th class="num">访问节点</th></tr></thead><tbody>';
  keys.forEach(k => {
    const r = d[k];
    const w = Math.max(3, Math.round((r.top1 || 0) / Math.max(maxTop1, 1e-9) * 100));
    const atBest = r.top1 >= maxTop1 - 1e-9 && maxTop1 > 0;
    const highlight = atBest && (k === 'C5' || k === 'C8');
    h += `<tr class="${highlight ? 'hit' : ''}">
      <td>${esc(k)} <span style="font-weight:600;font-family:var(--sans);margin-left:5px">${esc(r.name || '')}</span></td>
      <td class="num"><span class="matrix-bar"><span class="score-bar"><i style="width:${w}%"></i></span>${fmt(r.top1)}</span></td>
      <td class="num">${fmt(r.top5)}</td><td class="num">${fmt(r.top10)}</td>
      <td class="num">${fmt(r.mrr)}</td><td class="num">${fmt(r.n2t, 1)}</td><td class="num">${fmt(r.visited, 1)}</td>
    </tr>`;
  });
  h += '</tbody></table>';

  const c0 = d.C0, c5 = d.C5, c8 = d.C8;
  if (c0 && c5) {
    const ratio = c0.top1 > 0 ? (c5.top1 / c0.top1).toFixed(1) + '×' : '—';
    let text = `启发式显著优于盲搜：C5（A*(hGA)）Top-1 <b>${fmt(c5.top1)}</b> vs C0（BFS）<b>${fmt(c0.top1)}</b>（${ratio}）`;
    if (c5.n2t != null && c0.n2t != null && Math.abs(c5.n2t - c0.n2t) > 0.05) {
      text += `，真值首次访问步数 n2t <b>${fmt(c5.n2t, 1)}</b> vs <b>${fmt(c0.n2t, 1)}</b>`;
    }
    text += '。';
    if (c8) text += `完整系统 C8 Top-1 <b>${fmt(c8.top1)}</b>，与 C5 差 ${signed((c8.top1 || 0) - (c5.top1 || 0))}。`;
    h += `<div class="insight">${text}</div>`;
  }
  $('matrixTable').innerHTML = h;
}

function renderGa(d) {
  state.gaTheta = d.best_theta || null;
  const best = (d.log && d.log.best) || [];
  const mean = (d.log && d.log.mean) || [];
  const labels = best.map((_, i) => String(i));
  lineChart($('gaChart'), {
    labels, yMax: 1, yTitle: '验证集适应度', xTitle: '进化代数', aria: 'GA 收敛曲线',
    series: [
      { name: '每代最优', color: '#3b5bdb', values: best },
      { name: '种群平均', color: '#94a3b8', values: mean, dash: '4 3', markers: false }
    ]
  });

  const th = d.best_theta || [];
  const thetaNames = ['λ', 'ε', 'β', 'γ', 'f', 'd', 'w'];
  const chips = th.map((v, i) => `<span class="theta-chip">${thetaNames[i] || ('θ' + i)} <b>${fmt(v, 2)}</b></span>`).join('');
  $('gaFoot').innerHTML = `<div class="ga-theta">${chips}</div>
    <div class="ga-foot-row">
      <span class="hint">验证集最优适应度 <b style="color:var(--ink-2)">${fmt(d.best_val_fitness, 4)}</b>
        · test Top-10 <b style="color:var(--ink-2)">${fmt(d.test && d.test.top10)}</b></span>
      <button type="button" class="btn soft sm" data-apply-ga>应用到实验台 →</button>
    </div>`;
}

function renderMl(d) {
  const lr = d.logreg || {}, gb = d.gbdt || {};
  const names = d.feature_names || [];
  const imp = gb.importance || [];
  const maxImp = Math.max(...imp, 1e-9);

  let h = `<div class="metric-grid">
    <div class="metric-mini">
      <div class="m-label">Logistic Regression · 5 折 AUC</div>
      <div class="m-val acc">${fmt(lr.auc)}</div>
      <div class="m-sub">7 维路径特征 · L2 正则</div>
    </div>
    <div class="metric-mini">
      <div class="m-label">GBDT · 5 折 AUC</div>
      <div class="m-val">${fmt(gb.auc)}</div>
      <div class="m-sub">决策树集成 · 特征重要性如下</div>
    </div>
  </div>
  <div class="hint" style="margin-bottom:8px">样本 ${d.n_samples ?? '—'} 条路径 · 正样本 ${d.positives ?? '—'} 条 · ${d.folds ?? 5} 折分层交叉验证</div>
  <div class="ml-bars">`;
  names.forEach((nm, i) => {
    const v = imp[i] || 0;
    const w = Math.max(2, Math.round(v / maxImp * 100));
    h += `<div class="bar-row"><span>${esc(nm)}</span><span class="bar"><i style="width:${w}%"></i></span><span class="num">${fmt(v, 3)}</span></div>`;
  });
  h += `</div>`;

  const pr = d.prune || {};
  if (pr.baseline_top10 != null) {
    const diff = (pr.gene_level_prune_top10 || 0) - (pr.baseline_top10 || 0);
    const verdict = diff >= -0.005 ? '基本无损' : '存在精度损失';
    h += `<div class="note-box">
      <b>基因级 ML 剪枝对照（${verdict}）</b>
      <span>基线 Top-10 <b>${fmt(pr.baseline_top10)}</b> → 剪枝后 <b>${fmt(pr.gene_level_prune_top10)}</b>（Δ ${signed(diff)}，阈值 ${fmt(pr.threshold, 2)}，${pr.n_tasks ?? '—'} 题）。仅对基因候选剪枝、保留中间扩展路径；对中间节点的预剪枝属分布外预测，完整实验中会系统性掉点，因此不使用。</span>
    </div>`;
  }
  $('mlInfo').innerHTML = h;
}

/* ---------------- 04 系统与原理 ---------------- */
function renderArch() {
  const layers = [
    {
      c: '#3b5bdb', tag: '展示层', title: 'Web 前端 · 单页四视图（原生 HTML / CSS / JS）',
      sub: 'fetch 调用 REST 接口 · 原生 SVG 可视化 · 无框架、无构建步骤',
      chips: ['推理实验台', '图谱浏览器', '消融实验', '系统与原理']
    },
    {
      c: '#0f9d6e', tag: '接口层', title: 'Java 12+ HttpServer · JSON 编解码自实现',
      sub: 'com.rarekg.ApiHandler 统一路由 · CORS / no-store · 4 线程执行器',
      chips: ['POST /api/reason', 'GET /api/node', 'GET /api/tasks', 'GET /api/experiments/*']
    },
    {
      c: '#d98a1c', tag: '推理与增强层', title: '统一预算搜索内核 + 混合增强组件',
      sub: 'BFS / A*(h0·h1·h3·hGA) / MCTS 共享预算口径；LLM 只做受限结构化评估，不直接给答案',
      chips: ['BFS', 'A*', 'MCTS', 'GA 7 维调参', 'LLM 提案-打分-解释', '本体幻觉裁决器', '规则 R1–R4', 'LR + GBDT']
    },
    {
      c: '#64748b', tag: '数据层', title: '自包含知识图谱与任务集（data/kg.json）',
      sub: 'HPO-like 表型 DAG + OMIM 疾病 + NCBIGene 基因；train / val / test 按疾病切分',
      chips: ['417 节点', '297 表型', '60 疾病', '60 基因', '240 任务', '240 题：144 / 48 / 48']
    }
  ];
  $('arch').innerHTML = layers.map((l, i) => `
    <div class="arch-layer" style="--c:${l.c}">
      <div class="arch-tag">${esc(l.tag)}</div>
      <div class="arch-body">
        <div class="arch-title">${esc(l.title)}</div>
        <div class="arch-sub">${esc(l.sub)}</div>
        <div class="arch-chips">${l.chips.map(c => `<span class="arch-chip">${esc(c)}</span>`).join('')}</div>
      </div>
    </div>
    ${i < layers.length - 1 ? '<div class="arch-arrow">↓</div>' : ''}`).join('');
}

function renderPrinciples() {
  $('principles').innerHTML = `
    <h4>状态空间</h4>
    <p>状态 <code>s=(v, nodes, edges, g, diseases)</code>；动作 <code>Gen</code>（沿 is_a 上溯泛化，代价 λ·IC 损失）、<code>ToDisease</code>（反向 has_phenotype 关联疾病）、<code>ToGene</code>（反向 causes 到达致病基因）。</p>
    <h4>统一预算口径</h4>
    <p>BFS / A* / MCTS 共用 <code>search(problem, algo, budget)</code>，预算统一定义为「访问过的不同图节点数」，避免 MCTS 迭代次数与 BFS 扩展数不可直接比较的口径陷阱。</p>
    <h4>启发函数 h(n)</h4>
    <p>疾病层 <code>ε·(1+β·(1−dis_sim/ICmax))</code>（Phenomizer BMA 相似度）；表型层 <code>ε·(2+λ·(ICmax−IC(v))+β·(1−Resnik/ICmax)+γ/(1+n_dis))</code>；当 <code>λ=β=γ=0</code> 时严格退化为 UCS。</p>
    <h4>打分与聚合</h4>
    <p><code>w(π)=exp(−g(π))·(1+sim_dis(π)/ICmax)</code>；基因最终得分 <code>max(π)·(1+0.05·ln(1+|Π(g)|))</code>。按路径经过的疾病加权，使用 max 聚合而非 sum，避免低质量路径稀释真值基因。</p>
    <h4>LLM 受限辅助与幻觉裁决</h4>
    <p>LLM 只输出节点 / 边的结构化评估，绝不直接给答案；编造节点由官方 KG 节点表硬判定拦截，解释文本中的 HP / OMIM / NCBIGene ID 可被正则审计并高亮标记。</p>`;
}

function renderApiTable() {
  const rows = [
    ['GET', '/api/health', '健康检查：版本、节点数、任务数'],
    ['GET', '/api/meta', '元数据：真实病例、默认参数、选项'],
    ['GET', '/api/tasks?split=&limit=', '任务列表：train / val / test'],
    ['GET', '/api/node?id=', '节点详情：属性、IC、邻接边'],
    ['POST', '/api/reason', '单次推理：排序、推理链、足迹、审计'],
    ['GET', '/api/experiments/budget-sweep', '预算扫描：4 算法 × 多档预算'],
    ['GET', '/api/experiments/llm-ablation', '幻觉消融：盲信 vs 裁决器'],
    ['GET', '/api/experiments/matrix', '12 配置矩阵 C0–C11（预算 20）'],
    ['GET', '/api/experiments/ga', 'GA 优化 7 维启发函数（验证集选择）'],
    ['GET', '/api/experiments/ml', 'LR / GBDT 5 折 AUC 与剪枝对照'],
    ['GET', '/api/experiments/run-all', '一键复现全部五组实验']
  ];
  $('apiTable').innerHTML = `<table class="api-table"><thead><tr><th>方法</th><th>路径</th><th>说明</th></tr></thead><tbody>` +
    rows.map(([m, p, d]) => `<tr><td><span class="api-method ${m}">${m}</span></td><td><span class="api-path">${esc(p)}</span></td><td class="hint" style="color:var(--ink-2)">${esc(d)}</td></tr>`).join('') +
    '</tbody></table>';
}

function renderKeyNumbers() {
  const e = state.exp;
  const box = $('keyNumbers');
  const ks = $('keyStatus');

  if (!e || !e.budget || !e.hall || !e.matrix) {
    ks.textContent = '平台规格 · 实验数字计算中';
    box.innerHTML = [
      ['417', '知识图谱节点', '297 表型 / 60 疾病 / 60 基因'],
      ['240', '评测任务', 'train 144 · val 48 · test 48'],
      ['11', 'REST 接口', 'Java HttpServer · 零第三方依赖'],
      ['0', '外部依赖', 'JDK 12+ 直接编译运行']
    ].map(([v, l, s]) => `<div class="key-card"><div class="key-val">${esc(v)}</div><div class="key-label">${esc(l)}</div><div class="key-sub">${esc(s)}</div></div>`).join('');
    return;
  }

  ks.textContent = '来自后端实时计算';
  const bs = e.budget['15'] || e.budget[String(((e.budget.meta && e.budget.meta.budgets) || [10, 15])[1])];
  const rates = Object.keys(e.hall).filter(k => k !== 'meta' && k !== 'baseline' && isFinite(+k)).map(Number).sort((a, b) => a - b);
  const topRate = rates[rates.length - 1];
  const hall = topRate != null ? e.hall[String(topRate)] : null;
  const mx = e.matrix;
  const cards = [];

  if (bs && bs.h1 && bs.bfs) {
    const ratio = bs.bfs.top10 > 0 ? (bs.h1.top10 / bs.bfs.top10).toFixed(1) + '×' : '—';
    cards.push({
      v: `${fmt(bs.h1.top10)} / ${fmt(bs.bfs.top10)}`,
      l: '预算 15 · Top-10（A*(h1) / BFS）',
      s: `A*(h1) 领先 ${ratio}；同预算直接对比`
    });
  }
  if (hall && hall.naive && hall.arbited) {
    cards.push({
      v: `${fmt(hall.naive.top1)} → ${fmt(hall.arbited.top1)}`,
      l: `幻觉率 ${topRate.toFixed(1)} · Top-1（盲信 → 裁决器）`,
      s: `累计拦截 ${e.hall.meta ? e.hall.meta.total_blocked : '—'} 个编造节点`
    });
  }
  if (mx.C5 && mx.C0) {
    cards.push({
      v: `${fmt(mx.C5.top1)} / ${fmt(mx.C0.top1)}`,
      l: '配置矩阵 · Top-1（C5 / C0）',
      s: `n2t ${fmt(mx.C5.n2t, 1)} vs ${fmt(mx.C0.n2t, 1)} · 12 配置 · 预算 20`
    });
  }
  if (e.ga && e.ml) {
    cards.push({
      v: fmt(e.ga.best_val_fitness),
      l: 'GA 验证集最优适应度',
      s: `test Top-10 ${fmt(e.ga.test && e.ga.test.top10)} · ML AUC ${fmt(e.ml.logreg && e.ml.logreg.auc)} / ${fmt(e.ml.gbdt && e.ml.gbdt.auc)}`
    });
  }
  box.innerHTML = cards.slice(0, 4).map(c =>
    `<div class="key-card"><div class="key-val">${esc(c.v)}</div><div class="key-label">${esc(c.l)}</div><div class="key-sub">${esc(c.s)}</div></div>`).join('');
}

/* ---------------- GA 参数应用 ---------------- */
async function applyGaParams(runAfter, goLab) {
  const btn = $('applyGaBtn');
  try {
    if (!state.gaTheta) {
      setBusy(btn, true, '计算 GA 最优解…');
      const d = await api('/experiments/ga?budget=20&generations=12&pop_size=16&cap=40');
      state.gaTheta = d.best_theta;
    }
    const t = state.gaTheta;
    if (!t || t.length < 7) { toast('GA 未返回有效参数', true); return; }
    $('lam').value = Number(t[0]).toFixed(2);
    $('eps').value = Number(t[1]).toFixed(2);
    $('beta').value = Number(t[2]).toFixed(2);
    $('gamma').value = Number(t[3]).toFixed(2);
    $('fIdx').value = String(Math.min(3, Math.max(0, Math.floor(t[4]) % 4)));
    $('dIdx').value = String(Math.min(2, Math.max(0, Math.floor(t[5]) % 3)));
    state.wPrior = Number(t[6]) || 0;
    toast('已载入 GA 最优 7 维启发参数');
    if (goLab) switchView('lab');
    if (runAfter && state.tasks.length) runReason();
  } catch (e) {
    toast('GA 参数载入失败：' + e.message, true);
  } finally {
    setBusy(btn, false, '载入 GA 最优参数');
  }
}

init();
