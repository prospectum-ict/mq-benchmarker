import { apiDelete, apiGet, apiPost } from './api.js';

const RUN_COLORS = ['#38bdf8', '#ff9800', '#22c55e'];

const BROKER_TYPE_LABELS = {
    ARTEMIS: 'Apache Artemis',
    REDHAT_AMQ: 'Red Hat AMQ',
    ACTIVEMQ: 'ActiveMQ Classic',
    RABBITMQ: 'RabbitMQ',
    IBMMQ: 'IBM MQ'
};

const SEND_MODE_LABELS = {
    SYNC_BROKER_ACK: 'Sync Broker Ack',
    SYNC_TX_COMMIT: 'Sync TX Commit',
    ASYNC_CONFIRMATION_WINDOW: 'Async Confirm Window',
    ASYNC_SOCKET_BUFFER: 'Async Socket Write',
    'N/A_CONSUMER_ONLY': 'Consumer Only'
};

const SEND_MODE_SHORT = {
    SYNC_BROKER_ACK: 'Sync',
    SYNC_TX_COMMIT: 'Sync TX',
    ASYNC_CONFIRMATION_WINDOW: 'Async Win',
    ASYNC_SOCKET_BUFFER: 'Async',
    'N/A_CONSUMER_ONLY': 'Transit (ms)'
};

const LATENCY_META = {
    p50: { field: 'p50Micros', short: 'p50', axisLabel: 'p50 Median Latency (ms)' },
    p95: { field: 'p95Micros', short: 'p95', axisLabel: 'p95 Latency (ms)' },
    p99: { field: 'p99Micros', short: 'p99', axisLabel: 'p99 Tail Latency (ms)' }
};

let indexEntries = [];
let reportCache = new Map();
let selectedRunIds = new Set(); // Unbounded multi-select for bulk delete & compare staging
let lastToggledRunId = null;
let activeSingleRunId = null;
let comparedRunIds = [];        // Active comparison workspace (2 or 3 runIds)
let chartMode = 'scaling';      // 'scaling' | 'timeline'
let metricFocus = 'both';       // 'throughput' | 'latency' | 'both'
let manualFocusChosen = false;  // Auto-selects 'throughput' in multi-run compare unless user overrides
let latencyPercentile = 'p95';  // 'p50' | 'p95' | 'p99'
let chartInstance = null;

let confirmModalEl = null;
let pendingDeleteIds = [];
let isDeleteInFlight = false;

export function initResultsView() {
    const on = (id, evt, fn) => {
        const el = document.getElementById(id);
        if (el) el.addEventListener(evt, fn);
    };

    ensureChartControlsMounted();
    ensureDeleteConfirmModalMounted();

    on('btnRefreshRuns', 'click', () => refreshRunsHistory());
    on('resultsSearchInput', 'input', () => renderHistoryTable());
    on('chkSelectAllRuns', 'change', e => toggleSelectAllFiltered(e.target.checked));

    on('btnCompareSelected', 'click', startComparisonFromSelection);
    on('btnClearComparison', 'click', exitComparisonMode);
    on('btnDeleteSelectedRuns', 'click', promptBulkDeleteSelected);
    on('btnClearSelection', 'click', () => {
        selectedRunIds.clear();
        lastToggledRunId = null;
        renderHistoryTable();
    });

    on('chartModeScalingBtn', 'click', () => setChartMode('scaling'));
    on('chartModeTimelineBtn', 'click', () => setChartMode('timeline'));

    on('btnExportChartPng', 'click', exportChartAsPng);
    on('btnExportRunCsv', 'click', exportActiveRunCsv);
    on('btnExportRunJson', 'click', exportActiveRunJson);
}

function ensureChartControlsMounted() {
    const timelineBtn = document.getElementById('chartModeTimelineBtn');
    if (!timelineBtn || !timelineBtn.parentElement || document.getElementById('chartFocusToolbarGroup')) {
        return;
    }

    const group = document.createElement('div');
    group.id = 'chartFocusToolbarGroup';
    group.style.display = 'inline-flex';
    group.style.alignItems = 'center';
    group.style.gap = '6px';
    group.style.flexWrap = 'wrap';

    group.appendChild(createToolbarDivider());

    const focusOptions = [
        { id: 'throughput', label: 'Throughput', title: 'Show clean msg/s curves only' },
        { id: 'latency', label: 'Latency', title: 'Dedicated full-height latency view' },
        { id: 'both', label: 'Overlay', title: 'Overlay Throughput and Latency on dual Y-axes' }
    ];

    focusOptions.forEach(opt => {
        const btn = document.createElement('button');
        btn.type = 'button';
        btn.className = 'btn-secondary-sm';
        btn.dataset.chartFocus = opt.id;
        btn.textContent = opt.label;
        btn.title = opt.title;
        btn.addEventListener('click', () => {
            manualFocusChosen = true;
            metricFocus = opt.id;
            syncChartToolbarButtons();
            loadAndRenderWorkspace();
        });
        group.appendChild(btn);
    });

    group.appendChild(createToolbarDivider());

    ['p50', 'p95', 'p99'].forEach(pct => {
        const btn = document.createElement('button');
        btn.type = 'button';
        btn.className = 'btn-secondary-sm';
        btn.dataset.latencyPct = pct;
        btn.textContent = pct;
        btn.title = `Use ${LATENCY_META[pct].axisLabel} for charts and comparison deltas`;
        btn.addEventListener('click', () => {
            latencyPercentile = pct;
            syncChartToolbarButtons();
            loadAndRenderWorkspace();
        });
        group.appendChild(btn);
    });

    timelineBtn.insertAdjacentElement('afterend', group);
    syncChartToolbarButtons();
}

function ensureDeleteConfirmModalMounted() {
    if (confirmModalEl) return;

    confirmModalEl = document.createElement('div');
    confirmModalEl.id = 'deleteConfirmModal';
    confirmModalEl.className = 'modal confirm-modal';
    confirmModalEl.setAttribute('role', 'dialog');
    confirmModalEl.setAttribute('aria-modal', 'true');
    confirmModalEl.setAttribute('aria-labelledby', 'deleteConfirmTitle');
    confirmModalEl.hidden = true;

    const box = document.createElement('div');
    box.className = 'modal-content confirm-modal-box';

    const title = document.createElement('h3');
    title.id = 'deleteConfirmTitle';
    title.className = 'modal-title confirm-modal-title';
    title.textContent = 'Delete Saved Runs';

    const desc = document.createElement('p');
    desc.id = 'deleteConfirmDesc';
    desc.className = 'confirm-modal-desc';

    const list = document.createElement('ul');
    list.id = 'deleteConfirmList';
    list.className = 'confirm-modal-list';

    const actions = document.createElement('div');
    actions.className = 'modal-actions';

    const cancelBtn = document.createElement('button');
    cancelBtn.type = 'button';
    cancelBtn.id = 'btnCancelDeleteRuns';
    cancelBtn.className = 'btn-modal cancel';
    cancelBtn.textContent = 'Cancel';
    cancelBtn.addEventListener('click', closeDeleteConfirmModal);

    const confirmBtn = document.createElement('button');
    confirmBtn.type = 'button';
    confirmBtn.id = 'btnConfirmDeleteRuns';
    confirmBtn.className = 'btn-modal danger';
    confirmBtn.textContent = 'Delete';
    confirmBtn.addEventListener('click', executeConfirmedDelete);

    actions.append(cancelBtn, confirmBtn);
    box.append(title, desc, list, actions);
    confirmModalEl.appendChild(box);

    confirmModalEl.addEventListener('click', e => {
        if (e.target === confirmModalEl && !isDeleteInFlight) {
            closeDeleteConfirmModal();
        }
    });

    document.addEventListener('keydown', e => {
        if (!confirmModalEl || confirmModalEl.hidden) return;
        if (e.key === 'Escape' && !isDeleteInFlight) {
            e.stopPropagation();
            closeDeleteConfirmModal();
        }
    });

    document.body.appendChild(confirmModalEl);
}

function createToolbarDivider() {
    const sep = document.createElement('span');
    sep.style.display = 'inline-block';
    sep.style.width = '1px';
    sep.style.height = '18px';
    sep.style.background = 'rgba(148, 163, 184, 0.28)';
    sep.style.margin = '0 2px';
    return sep;
}

export async function refreshRunsHistory(preserveBanner = false) {
    if (!preserveBanner) {
        hideBanner();
    }
    try {
        const data = await apiGet('/api/runs');
        if (!data) return;
        indexEntries = Array.isArray(data) ? data : [];

        const validIds = new Set(indexEntries.map(e => e.runId));
        for (const id of Array.from(selectedRunIds)) {
            if (!validIds.has(id)) {
                selectedRunIds.delete(id);
            }
        }
        if (lastToggledRunId && !validIds.has(lastToggledRunId)) {
            lastToggledRunId = null;
        }

        comparedRunIds = comparedRunIds.filter(id => validIds.has(id));
        if (comparedRunIds.length < 2) {
            if (comparedRunIds.length === 1 && !activeSingleRunId) {
                activeSingleRunId = comparedRunIds[0];
            }
            comparedRunIds = [];
        }

        if (activeSingleRunId && !validIds.has(activeSingleRunId)) {
            activeSingleRunId = null;
        }
        if (!activeSingleRunId && indexEntries.length > 0) {
            activeSingleRunId = indexEntries[0].runId;
            const firstEntry = indexEntries[0];
            if (comparedRunIds.length === 0) {
                chartMode = firstEntry.mode === 'SINGLE_RUN' ? 'timeline' : 'scaling';
            }
        }

        renderHistoryTable();
        await loadAndRenderWorkspace();
    } catch (err) {
        showBanner('Failed to load saved runs: ' + err.message, true);
    }
}

export async function openSavedRunById(runId) {
    comparedRunIds = [];
    activeSingleRunId = runId;
    if (!manualFocusChosen) {
        metricFocus = 'both';
    }
    await refreshRunsHistory();
    const targetEntry = indexEntries.find(e => e.runId === runId);
    if (targetEntry) {
        chartMode = targetEntry.mode === 'SINGLE_RUN' ? 'timeline' : 'scaling';
        syncChartToolbarButtons(1);
        await loadAndRenderWorkspace();
    }
}

function setChartMode(mode) {
    chartMode = mode;
    syncChartToolbarButtons();
    loadAndRenderWorkspace();
}

function resolveEffectiveFocus(reportCount) {
    if (manualFocusChosen) {
        return metricFocus;
    }
    return reportCount > 1 ? 'throughput' : 'both';
}

function syncChartToolbarButtons(reportCount = (comparedRunIds.length >= 2 ? comparedRunIds.length : 1)) {
    document.getElementById('chartModeScalingBtn')?.classList.toggle('active', chartMode === 'scaling');
    document.getElementById('chartModeTimelineBtn')?.classList.toggle('active', chartMode === 'timeline');

    const activeFocus = resolveEffectiveFocus(reportCount);
    document.querySelectorAll('[data-chart-focus]').forEach(btn => {
        btn.classList.toggle('active', btn.dataset.chartFocus === activeFocus);
    });
    document.querySelectorAll('[data-latency-pct]').forEach(btn => {
        btn.classList.toggle('active', btn.dataset.latencyPct === latencyPercentile);
    });
}

function getFilteredEntries() {
    const query = (document.getElementById('resultsSearchInput')?.value || '').trim().toLowerCase();
    if (!query) {
        return indexEntries;
    }
    return indexEntries.filter(e => {
        const brokerText = formatBrokerName(e.profileName, e.brokerType, e.protocol);
        return `${e.label} ${brokerText} ${e.profileName} ${e.protocol} ${e.role} ${e.mode} ${e.runId} ${e.effectiveSendMode || ''}`
            .toLowerCase()
            .includes(query);
    });
}

function syncSelectionToolbar(filteredEntries) {
    const selCount = selectedRunIds.size;
    const compareBtn = document.getElementById('btnCompareSelected');
    const exitCmpBtn = document.getElementById('btnClearComparison');
    const deleteSelBtn = document.getElementById('btnDeleteSelectedRuns');
    const clearSelBtn = document.getElementById('btnClearSelection');
    const selectAllCb = document.getElementById('chkSelectAllRuns');

    if (compareBtn) {
        compareBtn.hidden = indexEntries.length === 0;
        const canCompare = selCount >= 2 && selCount <= 3;
        const matchesActiveCompare = canCompare
            && comparedRunIds.length === selCount
            && Array.from(selectedRunIds).every((id, i) => comparedRunIds[i] === id);

        compareBtn.disabled = !canCompare || matchesActiveCompare;
        if (matchesActiveCompare) {
            compareBtn.textContent = `Comparing (${selCount})`;
            compareBtn.title = `Currently comparing these ${selCount} runs below`;
        } else if (canCompare) {
            compareBtn.textContent = `Compare (${selCount})`;
            compareBtn.title = `Overlay ${selCount} selected runs side-by-side (#1 checked is baseline)`;
        } else if (selCount === 1) {
            compareBtn.textContent = 'Compare (1/2+)';
            compareBtn.title = 'Check 1 or 2 more runs to compare side-by-side';
        } else if (selCount > 3) {
            compareBtn.textContent = `Compare (max 3)`;
            compareBtn.title = `Side-by-side comparison supports 2 or 3 runs (${selCount} currently checked)`;
        } else {
            compareBtn.textContent = 'Compare (2–3)';
            compareBtn.title = 'Check 2 or 3 runs in the table, then click Compare';
        }
    }

    if (exitCmpBtn) {
        exitCmpBtn.hidden = comparedRunIds.length < 2;
        exitCmpBtn.textContent = `Exit Compare (${comparedRunIds.length})`;
    }

    if (deleteSelBtn) {
        deleteSelBtn.hidden = selCount === 0;
        deleteSelBtn.disabled = isDeleteInFlight;
        deleteSelBtn.textContent = `Delete Selected (${selCount})`;
    }

    if (clearSelBtn) {
        clearSelBtn.hidden = selCount === 0;
    }

    if (selectAllCb) {
        if (filteredEntries.length === 0) {
            selectAllCb.checked = false;
            selectAllCb.indeterminate = false;
            selectAllCb.disabled = true;
        } else {
            selectAllCb.disabled = false;
            const visibleSelected = filteredEntries.filter(e => selectedRunIds.has(e.runId)).length;
            selectAllCb.checked = visibleSelected === filteredEntries.length;
            selectAllCb.indeterminate = visibleSelected > 0 && visibleSelected < filteredEntries.length;
        }
    }
}

function renderHistoryTable() {
    const badge = document.getElementById('runsCountBadge');
    if (badge) {
        badge.textContent = `${indexEntries.length} SAVED`;
    }

    const filtered = getFilteredEntries();
    syncSelectionToolbar(filtered);

    const emptyEl = document.getElementById('runsEmptyState');
    const wrapperEl = document.getElementById('runsTableWrapper');
    const detailEl = document.getElementById('resultsDetailPanel');

    if (indexEntries.length === 0) {
        if (emptyEl) emptyEl.hidden = false;
        if (wrapperEl) wrapperEl.hidden = true;
        if (detailEl) detailEl.hidden = true;
        return;
    }

    if (emptyEl) emptyEl.hidden = true;
    if (wrapperEl) wrapperEl.hidden = false;

    const tbody = document.getElementById('runsTableBody');
    if (!tbody) return;
    tbody.replaceChildren();

    filtered.forEach(entry => {
        const isChecked = selectedRunIds.has(entry.runId);
        const compareIdx = comparedRunIds.indexOf(entry.runId);
        const isCompared = compareIdx >= 0;
        const isSelectedSingle = comparedRunIds.length < 2 && entry.runId === activeSingleRunId;
        const wallClockMs = isWallClockMs(entry);

        const tr = document.createElement('tr');
        tr.className = 'results-row';
        if (isCompared) {
            tr.classList.add('results-row-compared');
            tr.style.boxShadow = `inset 3px 0 0 ${RUN_COLORS[compareIdx % RUN_COLORS.length]}`;
        } else if (isSelectedSingle) {
            tr.classList.add('results-row-selected');
        } else if (isChecked) {
            tr.classList.add('results-row-checked');
        }

        // Multi-select checkbox cell (unbounded: never locks after 3 selections)
        const tdSel = document.createElement('td');
        tdSel.className = 'col-use';
        const cb = document.createElement('input');
        cb.type = 'checkbox';
        cb.checked = isChecked;
        cb.title = 'Select run for bulk delete or side-by-side comparison (Shift+click for range)';

        cb.addEventListener('click', e => {
            e.stopPropagation();
            handleRowCheckboxToggle(entry.runId, cb.checked, e.shiftKey, filtered);
        });
        tdSel.addEventListener('click', e => {
            e.stopPropagation();
            if (e.target !== cb) {
                cb.checked = !cb.checked;
                handleRowCheckboxToggle(entry.runId, cb.checked, e.shiftKey, filtered);
            }
        });
        tdSel.appendChild(cb);

        // Timestamp
        const tdTime = document.createElement('td');
        tdTime.className = 'mono-cell';
        tdTime.textContent = formatIsoTimestamp(entry.startedAt);

        // Label & Broker profile
        const tdLabel = document.createElement('td');
        const titleDiv = document.createElement('div');
        titleDiv.className = 'profile-title results-title-line';

        if (isCompared) {
            const cmpPill = document.createElement('span');
            cmpPill.className = 'compare-order-pill';
            cmpPill.style.borderColor = RUN_COLORS[compareIdx % RUN_COLORS.length];
            cmpPill.style.color = RUN_COLORS[compareIdx % RUN_COLORS.length];
            cmpPill.textContent = `#${compareIdx + 1}`;
            titleDiv.appendChild(cmpPill);
        }

        const labelTextSpan = document.createElement('span');
        labelTextSpan.textContent = cleanLegacySweepLabel(entry.label || entry.runId);
        titleDiv.appendChild(labelTextSpan);

        const subDiv = document.createElement('div');
        subDiv.className = 'profile-sub';
        const brokerLabel = formatBrokerName(entry.profileName, entry.brokerType, entry.protocol);
        subDiv.textContent = `${brokerLabel} • by ${entry.startedBy || 'local'}`;
        tdLabel.append(titleDiv, subDiv);

        // Mode & Workload badges
        const tdMode = document.createElement('td');
        const modeBadge = document.createElement('span');
        modeBadge.className = 'broker-badge';
        modeBadge.textContent = entry.mode === 'THREAD_SWEEP'
            ? `STEPPED (${entry.stepCount} steps)`
            : 'SINGLE';

        const protoText = document.createElement('div');
        protoText.className = 'profile-sub';
        protoText.style.marginTop = '3px';
        const sendShort = entry.effectiveSendMode ? SEND_MODE_SHORT[entry.effectiveSendMode] : '';
        const pacingTag = entry.pacingMode === 'OPEN_LOOP' ? ' • Open-Loop' : '';
        protoText.textContent = `${entry.protocol} • ${entry.role} • ${formatBytes(entry.payloadBytes)}${sendShort ? ` • ${sendShort}` : ''}${pacingTag}`;
        tdMode.append(modeBadge, protoText);

        // Peak msg/s
        const tdPeak = document.createElement('td');
        tdPeak.className = 'num-col mono-cell';
        tdPeak.textContent = `${formatRate(entry.peakMsgPerSec)} msg/s`;

        // Optimal concurrency
        const tdOpt = document.createElement('td');
        tdOpt.className = 'num-col mono-cell';
        tdOpt.textContent = formatRoleConcurrency(entry.optimalThreads || 1, entry.role, entry.mode);

        // p99 at optimal
        const tdP99 = document.createElement('td');
        tdP99.className = 'num-col mono-cell';
        tdP99.textContent = formatMicros(entry.p99AtOptimalMicros, wallClockMs, entry.peakMsgPerSec > 0);
        if (wallClockMs) {
            tdP99.title = 'Wall-clock JMSTimestamp transit (whole ms, clock-dependent)';
        }

        // Row actions
        const tdActions = document.createElement('td');
        tdActions.className = 'actions-col';
        const actWrap = document.createElement('div');
        actWrap.className = 'profile-actions';

        const viewBtn = createActionBtn('View', false, ev => {
            ev.stopPropagation();
            inspectSingleRun(entry);
        });
        viewBtn.title = 'Inspect full report and charts for this run';

        const csvLink = document.createElement('a');
        csvLink.href = `/api/runs/${encodeURIComponent(entry.runId)}/csv`;
        csvLink.className = 'btn-secondary-sm results-link-btn';
        csvLink.textContent = 'CSV';
        csvLink.title = 'Download step summary CSV';
        csvLink.addEventListener('click', ev => ev.stopPropagation());

        const delBtn = createActionBtn('✕', true, ev => {
            ev.stopPropagation();
            openDeleteConfirmModal([entry]);
        });
        delBtn.title = 'Delete saved run';

        actWrap.append(viewBtn, csvLink, delBtn);
        tdActions.appendChild(actWrap);

        tr.addEventListener('click', () => inspectSingleRun(entry));

        tr.append(tdSel, tdTime, tdLabel, tdMode, tdPeak, tdOpt, tdP99, tdActions);
        tbody.appendChild(tr);
    });
}

function handleRowCheckboxToggle(runId, checked, shiftKey, filteredEntries) {
    if (shiftKey && lastToggledRunId && lastToggledRunId !== runId) {
        const ids = filteredEntries.map(e => e.runId);
        const startIdx = ids.indexOf(lastToggledRunId);
        const endIdx = ids.indexOf(runId);
        if (startIdx >= 0 && endIdx >= 0) {
            const [from, to] = startIdx < endIdx ? [startIdx, endIdx] : [endIdx, startIdx];
            for (let i = from; i <= to; i++) {
                if (checked) {
                    selectedRunIds.add(ids[i]);
                } else {
                    selectedRunIds.delete(ids[i]);
                }
            }
            lastToggledRunId = runId;
            renderHistoryTable();
            return;
        }
    }

    if (checked) {
        selectedRunIds.add(runId);
    } else {
        selectedRunIds.delete(runId);
    }
    lastToggledRunId = runId;
    renderHistoryTable();
}

function toggleSelectAllFiltered(shouldSelect) {
    const filtered = getFilteredEntries();
    filtered.forEach(entry => {
        if (shouldSelect) {
            selectedRunIds.add(entry.runId);
        } else {
            selectedRunIds.delete(entry.runId);
        }
    });
    renderHistoryTable();
}

function inspectSingleRun(entry) {
    if (!entry) return;
    comparedRunIds = [];
    activeSingleRunId = entry.runId;
    if (!manualFocusChosen) {
        metricFocus = 'both';
    }
    chartMode = entry.mode === 'SINGLE_RUN' ? 'timeline' : 'scaling';
    syncChartToolbarButtons(1);
    renderHistoryTable();
    loadAndRenderWorkspace();
}

function startComparisonFromSelection() {
    const chosen = Array.from(selectedRunIds);
    if (chosen.length < 2 || chosen.length > 3) {
        showBanner('Select 2 or 3 benchmark runs to compare side-by-side.', true);
        return;
    }

    comparedRunIds = chosen;
    const allSingle = comparedRunIds.every(id => {
        const entry = indexEntries.find(e => e.runId === id);
        return entry?.mode === 'SINGLE_RUN';
    });
    chartMode = allSingle ? 'timeline' : 'scaling';

    syncChartToolbarButtons(comparedRunIds.length);
    renderHistoryTable();
    loadAndRenderWorkspace();
}

function exitComparisonMode() {
    const firstCompared = comparedRunIds[0];
    comparedRunIds = [];
    if (firstCompared && indexEntries.some(e => e.runId === firstCompared)) {
        activeSingleRunId = firstCompared;
    }
    if (!manualFocusChosen) {
        metricFocus = 'both';
    }
    const activeEntry = indexEntries.find(e => e.runId === activeSingleRunId);
    if (activeEntry) {
        chartMode = activeEntry.mode === 'SINGLE_RUN' ? 'timeline' : 'scaling';
    }
    syncChartToolbarButtons(1);
    renderHistoryTable();
    loadAndRenderWorkspace();
}

function promptBulkDeleteSelected() {
    if (selectedRunIds.size === 0) return;
    const byId = new Map(indexEntries.map(e => [e.runId, e]));
    const entries = Array.from(selectedRunIds)
        .map(id => byId.get(id))
        .filter(Boolean);
    if (entries.length > 0) {
        openDeleteConfirmModal(entries);
    }
}

function openDeleteConfirmModal(entries) {
    if (!entries || entries.length === 0) return;
    ensureDeleteConfirmModalMounted();

    pendingDeleteIds = entries.map(e => e.runId);
    const titleEl = document.getElementById('deleteConfirmTitle');
    const descEl = document.getElementById('deleteConfirmDesc');
    const listEl = document.getElementById('deleteConfirmList');
    const confirmBtn = document.getElementById('btnConfirmDeleteRuns');
    const cancelBtn = document.getElementById('btnCancelDeleteRuns');

    const count = entries.length;
    titleEl.textContent = count === 1
        ? 'Delete Saved Benchmark Run'
        : `Delete ${count} Selected Benchmark Runs`;
    descEl.textContent = count === 1
        ? 'Permanently remove this saved report from /data/runs?'
        : `Permanently remove these ${count} saved reports from /data/runs?`;

    listEl.replaceChildren();
    const previewItems = entries.slice(0, 6);
    previewItems.forEach(entry => {
        const li = document.createElement('li');
        const label = cleanLegacySweepLabel(entry.label || entry.runId);
        const ts = formatIsoTimestamp(entry.startedAt);
        li.textContent = `${label} (${ts})`;
        listEl.appendChild(li);
    });
    if (entries.length > previewItems.length) {
        const moreLi = document.createElement('li');
        moreLi.className = 'confirm-modal-more';
        moreLi.textContent = `…and ${entries.length - previewItems.length} more run(s)`;
        listEl.appendChild(moreLi);
    }

    confirmBtn.disabled = false;
    cancelBtn.disabled = false;
    confirmBtn.textContent = count === 1 ? 'Delete Run' : `Delete ${count} Runs`;
    confirmModalEl.hidden = false;
    confirmBtn.focus();
}

function closeDeleteConfirmModal() {
    pendingDeleteIds = [];
    if (confirmModalEl) {
        confirmModalEl.hidden = true;
    }
}

async function executeConfirmedDelete() {
    if (isDeleteInFlight || pendingDeleteIds.length === 0) return;
    const idsToDelete = [...pendingDeleteIds];
    isDeleteInFlight = true;

    const confirmBtn = document.getElementById('btnConfirmDeleteRuns');
    const cancelBtn = document.getElementById('btnCancelDeleteRuns');
    if (confirmBtn) {
        confirmBtn.disabled = true;
        confirmBtn.textContent = 'Deleting…';
    }
    if (cancelBtn) cancelBtn.disabled = true;

    try {
        let deletedCount = 0;
        if (idsToDelete.length === 1) {
            const singleId = idsToDelete[0];
            const res = await apiDelete(`/api/runs/${encodeURIComponent(singleId)}`);
            if (!res) return;
            if (!res.ok && res.status !== 404) {
                closeDeleteConfirmModal();
                showBanner(`Could not delete run (HTTP ${res.status})`, true);
                return;
            }
            deletedCount = 1;
        } else {
            const res = await apiPost('/api/runs/bulk-delete', { runIds: idsToDelete });
            if (!res) return;
            if (!res.ok) {
                let errMsg = `HTTP ${res.status}`;
                try {
                    const errBody = await res.json();
                    if (errBody?.error) errMsg = errBody.error;
                } catch {
                    // ignore non-json error body
                }
                closeDeleteConfirmModal();
                showBanner(`Bulk delete failed: ${errMsg}`, true);
                return;
            }
            const body = await res.json();
            deletedCount = Number(body?.deletedCount ?? idsToDelete.length);
        }

        idsToDelete.forEach(id => {
            reportCache.delete(id);
            selectedRunIds.delete(id);
            if (lastToggledRunId === id) {
                lastToggledRunId = null;
            }
            if (activeSingleRunId === id) {
                activeSingleRunId = null;
            }
        });
        const deletedSet = new Set(idsToDelete);
        comparedRunIds = comparedRunIds.filter(id => !deletedSet.has(id));
        if (comparedRunIds.length < 2) {
            if (comparedRunIds.length === 1) {
                activeSingleRunId = comparedRunIds[0];
            }
            comparedRunIds = [];
        }

        closeDeleteConfirmModal();
        showBanner(
            deletedCount === 1
                ? 'Deleted 1 saved benchmark run.'
                : `Deleted ${deletedCount} saved benchmark runs.`,
            false
        );
        await refreshRunsHistory(true);
    } catch (err) {
        closeDeleteConfirmModal();
        showBanner('Error deleting run(s): ' + err.message, true);
    } finally {
        isDeleteInFlight = false;
        renderHistoryTable();
    }
}

async function fetchReportCached(runId) {
    if (reportCache.has(runId)) {
        return reportCache.get(runId);
    }
    const report = await apiGet(`/api/runs/${encodeURIComponent(runId)}`);
    if (report) {
        reportCache.set(runId, report);
    }
    return report;
}

async function loadAndRenderWorkspace() {
    const detailPanel = document.getElementById('resultsDetailPanel');
    const targetIds = comparedRunIds.length >= 2
        ? comparedRunIds
        : (activeSingleRunId ? [activeSingleRunId] : []);

    if (targetIds.length === 0) {
        if (detailPanel) detailPanel.hidden = true;
        return;
    }

    try {
        const loaded = (await Promise.all(targetIds.map(id => fetchReportCached(id)))).filter(Boolean);
        if (loaded.length === 0) {
            if (detailPanel) detailPanel.hidden = true;
            return;
        }
        if (detailPanel) detailPanel.hidden = false;

        const singleExportVisible = loaded.length === 1;
        const csvBtn = document.getElementById('btnExportRunCsv');
        const jsonBtn = document.getElementById('btnExportRunJson');
        if (csvBtn) csvBtn.hidden = !singleExportVisible;
        if (jsonBtn) jsonBtn.hidden = !singleExportVisible;

        syncChartToolbarButtons(loaded.length);
        renderComparisonMethodologyNotice(loaded);
        renderHeaderAndKpis(loaded);
        renderChart(loaded);
        renderStepTable(loaded);
    } catch (err) {
        showBanner('Failed loading run report details: ' + err.message, true);
    }
}

/**
 * Alerts the user when comparing runs with incompatible latency semantics
 * (e.g., CORE async confirmationWindow vs. AMQP persistent sync send, or wall-clock RECEIVER vs. SENDER).
 */
function renderComparisonMethodologyNotice(reports) {
    if (reports.length <= 1) {
        return;
    }
    const semantics = new Set(reports.map(r => describeLatencySemantics(r)));
    const pacingModes = new Set(reports.map(r => r.workload?.pacingMode || 'CLOSED_LOOP'));

    if (semantics.size > 1 || pacingModes.size > 1) {
        const details = reports.map((r, i) => `#${i + 1}: ${describeLatencySemantics(r)}${r.workload?.pacingMode === 'OPEN_LOOP' ? ' [Open-Loop]' : ''}`).join(' vs. ');
        showBanner(`Methodology note — Compared runs measure different latency semantics (${details}). Compare latency deltas with care; throughput (msg/s) remains directly comparable.`, false);
    } else {
        hideBanner();
    }
}

function renderHeaderAndKpis(reports) {
    const titleEl = document.getElementById('resultsDetailTitle');
    const subEl = document.getElementById('resultsDetailSub');
    const kpiGrid = document.getElementById('resultsKpiGrid');
    kpiGrid.replaceChildren();

    const pctMeta = LATENCY_META[latencyPercentile];

    if (reports.length === 1) {
        const r = reports[0];
        const broker = r.broker || {};
        const workload = r.workload || {};
        const wallClockMs = isWallClockMs(r);
        const hasTraffic = (r.highlights?.peakMsgPerSec || 0) > 0;
        const brokerName = getReportBrokerName(r);
        const brokerTypeLabel = BROKER_TYPE_LABELS[broker.brokerType] || broker.brokerType || 'Broker';
        const queues = workload.queues || 1;
        const queuesLabel = `${queues} ${queues === 1 ? 'queue' : 'queues'}`;
        const envInfo = workload.xsdEnabled ? 'XSD XML' : 'Raw Payload';
        const txInfo = workload.transacted ? 'Transacted' : 'Auto-Ack';
        const persistInfo = workload.persistent ? 'Persistent' : 'Non-Persistent';
        const semanticsInfo = describeLatencySemantics(r);
        const pacingInfo = workload.pacingMode === 'OPEN_LOOP'
            ? `Open-Loop (${formatRate(workload.targetRateMsgPerSec)} msg/s)`
            : 'Closed-Loop';

        titleEl.textContent = `${brokerName} — ${cleanLegacySweepLabel(r.label || r.runId)}`;
        subEl.textContent = `${brokerTypeLabel} (${broker.protocol || 'JMS'}) • ${workload.role} • ${queuesLabel} • ${formatBytes(workload.payloadBytes)} ${envInfo} • ${persistInfo}, ${txInfo} • ${semanticsInfo} • ${pacingInfo} • URI: ${broker.maskedEffectiveUri || '—'}`;

        const hasBottleneck = (r.stepSummaries || []).some(s => s.clientBottleneck);
        const totalReconnects = (r.stepSummaries || []).reduce((acc, s) => acc + (s.reconnectCount || 0), 0);

        const optSelectedLat = getOptimalLatencyMicros(r, latencyPercentile);
        const optP50 = getOptimalLatencyMicros(r, 'p50');
        const optP95 = getOptimalLatencyMicros(r, 'p95');
        const optP99 = getOptimalLatencyMicros(r, 'p99');

        const secondaryPercentiles = latencyPercentile === 'p99'
            ? `p50: ${formatMicros(optP50, wallClockMs, hasTraffic)} • p95: ${formatMicros(optP95, wallClockMs, hasTraffic)}`
            : (latencyPercentile === 'p50'
                ? `p95: ${formatMicros(optP95, wallClockMs, hasTraffic)} • p99: ${formatMicros(optP99, wallClockMs, hasTraffic)}`
                : `p50: ${formatMicros(optP50, wallClockMs, hasTraffic)} • p99: ${formatMicros(optP99, wallClockMs, hasTraffic)}`);

        kpiGrid.append(
            buildKpiCard(
                'PEAK THROUGHPUT',
                `${formatRate(r.highlights?.peakMsgPerSec)} msg/s`,
                `Mode: ${r.mode === 'THREAD_SWEEP' ? 'Stepped Benchmark' : 'Single Run'} (${pacingInfo})`
            ),
            buildKpiCard(
                'OPTIMAL CONCURRENCY',
                formatRoleConcurrency(r.highlights?.optimalThreads || 1, workload.role, r.mode),
                r.highlights?.saturationDetected ? 'Broker saturation knee detected' : 'Scaled up to max step'
            ),
            buildKpiCard(
                `LATENCY @ OPTIMAL (${pctMeta.short.toUpperCase()})`,
                formatMicros(optSelectedLat, wallClockMs, hasTraffic),
                secondaryPercentiles,
                false,
                semanticsInfo
            ),
            buildKpiCard(
                'RESILIENCE & CLIENT LOAD',
                totalReconnects > 0 ? `${totalReconnects} reconnect(s)` : '0 reconnects',
                hasBottleneck ? 'Client CPU >= 80% on top steps' : 'Client CPU within headroom',
                hasBottleneck
            )
        );
        return;
    }

    const baseBroker = getReportBrokerName(reports[0]);
    const baseLabel = cleanLegacySweepLabel(reports[0].label || reports[0].runId);
    titleEl.textContent = `Side-by-Side Comparison (${reports.length} Runs)`;
    subEl.textContent = `Baseline (#1): ${baseBroker} — ${baseLabel} • Comparing throughput and ${pctMeta.short} latency.`;

    const baselinePeak = reports[0].highlights?.peakMsgPerSec || 0;
    const baselineLat = getOptimalLatencyMicros(reports[0], latencyPercentile);

    reports.forEach((r, idx) => {
        const color = RUN_COLORS[idx % RUN_COLORS.length];
        const broker = r.broker || {};
        const workload = r.workload || {};
        const wallClockMs = isWallClockMs(r);
        const hasTraffic = (r.highlights?.peakMsgPerSec || 0) > 0;
        const brokerName = getReportBrokerName(r);
        const brokerTypeLabel = BROKER_TYPE_LABELS[broker.brokerType] || broker.brokerType || 'Broker';
        const runLat = getOptimalLatencyMicros(r, latencyPercentile);

        let deltaText = 'Baseline Run (#1)';
        if (idx > 0 && baselinePeak > 0) {
            const ratePct = ((r.highlights.peakMsgPerSec - baselinePeak) / baselinePeak) * 100.0;
            const latPct = baselineLat > 0
                ? ((runLat - baselineLat) / baselineLat) * 100.0
                : 0.0;
            const rateSign = ratePct >= 0 ? '+' : '';
            const latSign = latPct >= 0 ? '+' : '';
            deltaText = `${rateSign}${ratePct.toFixed(1)}% msg/s • ${latSign}${latPct.toFixed(1)}% ${pctMeta.short} vs #1`;
        }

        const optConcurrency = formatRoleConcurrency(r.highlights?.optimalThreads || 1, workload.role, r.mode);
        const workloadSummary = `${cleanLegacySweepLabel(r.label || r.runId)} • ${brokerTypeLabel} (${broker.protocol || 'JMS'}) • ${describeLatencySemantics(r)} • Opt: ${optConcurrency}`;

        const card = buildKpiCard(
            `#${idx + 1} ${brokerName}`,
            `${formatRate(r.highlights?.peakMsgPerSec)} msg/s`,
            `${pctMeta.short}: ${formatMicros(runLat, wallClockMs, hasTraffic)} • ${deltaText}`,
            false,
            workloadSummary
        );
        card.style.borderLeft = `3px solid ${color}`;
        kpiGrid.appendChild(card);
    });
}

function buildKpiCard(label, value, sub, warn = false, contextLine = '') {
    const box = document.createElement('div');
    box.className = 'stat-box stat-box-compact';

    const lbl = document.createElement('div');
    lbl.className = 'stat-label';
    lbl.textContent = label;
    box.appendChild(lbl);

    if (contextLine) {
        const ctx = document.createElement('div');
        ctx.className = 'profile-sub';
        ctx.style.marginBottom = '4px';
        ctx.textContent = contextLine;
        box.appendChild(ctx);
    }

    const val = document.createElement('div');
    val.className = 'stat-value stat-value-sm';
    val.textContent = value;
    if (warn) val.style.color = '#f97316';

    const rate = document.createElement('div');
    rate.className = 'stat-rate';
    rate.textContent = sub;
    if (warn) rate.style.color = '#f97316';

    box.append(val, rate);
    return box;
}

function renderChart(reports) {
    const notice = document.getElementById('chartMissingNotice');
    const wrapper = document.getElementById('resultsChartWrapper');
    const canvas = document.getElementById('resultsChartCanvas');

    if (typeof window.Chart !== 'function') {
        if (notice) notice.hidden = false;
        if (wrapper) wrapper.hidden = true;
        return;
    }
    if (notice) notice.hidden = true;
    if (wrapper) wrapper.hidden = false;

    if (chartInstance) {
        chartInstance.destroy();
        chartInstance = null;
    }

    const darkBgPlugin = {
        id: 'customCanvasBackground',
        beforeDraw(chart) {
            const { ctx, width, height } = chart;
            ctx.save();
            ctx.globalCompositeOperation = 'destination-over';
            ctx.fillStyle = '#161b22';
            ctx.fillRect(0, 0, width, height);
            ctx.restore();
        }
    };

    const effectiveFocus = resolveEffectiveFocus(reports.length);

    if (chartMode === 'timeline') {
        chartInstance = buildTimelineChart(canvas, reports, effectiveFocus, darkBgPlugin);
    } else {
        const allSingleStep = reports.every(r => (r.stepSummaries || []).length <= 1);
        chartInstance = allSingleStep
            ? buildSingleStepBarChart(canvas, reports, effectiveFocus, darkBgPlugin)
            : buildSweepScalingChart(canvas, reports, effectiveFocus, darkBgPlugin);
    }
}

function buildSweepScalingChart(canvas, reports, focus, bgPlugin) {
    const allThreads = Array.from(
        new Set(reports.flatMap(r => (r.stepSummaries || []).map(s => s.threads)))
    ).sort((a, b) => a - b);

    const pctMeta = LATENCY_META[latencyPercentile];
    const datasets = [];

    if (focus === 'latency' && reports.length === 1) {
        const r = reports[0];
        const wallClockMs = isWallClockMs(r);
        const byThr = new Map((r.stepSummaries || []).map(s => [s.threads, s]));
        const fanConfig = [
            { key: 'p50', label: 'p50 Median (ms)', color: '#22c55e', dash: [] },
            { key: 'p95', label: 'p95 Latency (ms)', color: '#38bdf8', dash: [] },
            { key: 'p99', label: 'p99 Tail (ms)', color: '#ff9800', dash: [6, 4] }
        ];

        fanConfig.forEach(cfg => {
            const isSelected = cfg.key === latencyPercentile;
            datasets.push({
                label: cfg.label,
                yAxisID: 'yLatency',
                data: allThreads.map(t => {
                    const step = byThr.get(t);
                    return microsToChartMs(getStepLatencyMicros(step, cfg.key), wallClockMs, (step?.primaryMsgPerSec || 0) > 0);
                }),
                borderColor: cfg.color,
                backgroundColor: cfg.color + '18',
                fill: cfg.key === 'p50',
                borderDash: cfg.dash,
                borderWidth: isSelected ? 2.8 : 1.8,
                pointRadius: isSelected ? 4 : 2.8,
                tension: 0.2
            });
        });
    } else {
        reports.forEach((r, idx) => {
            const color = RUN_COLORS[idx % RUN_COLORS.length];
            const wallClockMs = isWallClockMs(r);
            const runTitle = describeRunForLegend(r, idx, reports);
            const byThr = new Map((r.stepSummaries || []).map(s => [s.threads, s]));

            if (focus === 'throughput' || focus === 'both') {
                datasets.push({
                    label: `${runTitle} — msg/s`,
                    yAxisID: 'yThroughput',
                    data: allThreads.map(t => byThr.get(t)?.primaryMsgPerSec ?? null),
                    borderColor: color,
                    backgroundColor: color + '22',
                    fill: reports.length === 1 && focus !== 'latency',
                    borderWidth: 2.5,
                    tension: 0.2,
                    pointBorderColor: allThreads.map(t => byThr.get(t)?.clientBottleneck ? '#f97316' : color),
                    pointBackgroundColor: allThreads.map(t => byThr.get(t)?.clientBottleneck ? '#f97316' : color),
                    pointRadius: allThreads.map(t => {
                        const s = byThr.get(t);
                        if (!s) return 3;
                        if (s.clientBottleneck) return 6;
                        return t === r.highlights?.optimalThreads ? 5.5 : 3.5;
                    })
                });
            }

            if (focus === 'latency' || focus === 'both') {
                const latOnly = focus === 'latency';
                datasets.push({
                    label: `${runTitle} — ${pctMeta.short} (ms)`,
                    yAxisID: 'yLatency',
                    data: allThreads.map(t => {
                        const step = byThr.get(t);
                        return microsToChartMs(getStepLatencyMicros(step, latencyPercentile), wallClockMs, (step?.primaryMsgPerSec || 0) > 0);
                    }),
                    borderColor: reports.length === 1 && !latOnly ? '#ff9800' : color,
                    backgroundColor: color + '1a',
                    fill: false,
                    borderDash: latOnly ? [] : [6, 4],
                    borderWidth: latOnly ? 2.5 : 1.8,
                    pointRadius: latOnly ? 3.8 : 2.8,
                    tension: 0.2
                });
            }
        });
    }

    const singleWallClock = reports.length === 1 && isWallClockMs(reports[0]);
    const latencyAxis = singleWallClock
        ? `${pctMeta.short} Transit (ms, wall-clock)`
        : (focus === 'latency' && reports.length === 1 ? 'Latency Percentiles (ms)' : pctMeta.axisLabel);

    return new window.Chart(canvas, {
        type: 'line',
        plugins: [bgPlugin],
        data: {
            labels: allThreads.map(t => formatStepAxisLabel(t, reports)),
            datasets
        },
        options: buildChartOptions(
            'Throughput (msg/s)',
            latencyAxis,
            focus,
            items => {
                const idx = items[0]?.dataIndex;
                const thr = allThreads[idx];
                const notes = [];
                reports.forEach((r, rIdx) => {
                    const tag = reports.length > 1
                        ? `#${rIdx + 1} (${getReportBrokerName(r)})`
                        : getReportBrokerName(r);
                    const step = (r.stepSummaries || []).find(s => s.threads === thr);
                    if (step?.clientBottleneck) {
                        notes.push(`Warning ${tag}: Client CPU ${step.avgClientCpuPct}% (>= 80%)`);
                    }
                    if (thr === r.highlights?.optimalThreads) {
                        notes.push(`Optimal ${tag}: Concurrency sweet-spot`);
                    }
                });
                return notes;
            }
        )
    });
}

function buildSingleStepBarChart(canvas, reports, focus, bgPlugin) {
    const labels = reports.map((r, i) => describeRunForLegend(r, i, reports));
    const pctMeta = LATENCY_META[latencyPercentile];
    const datasets = [];

    if (focus === 'throughput') {
        datasets.push({
            label: 'Throughput (msg/s)',
            yAxisID: 'yThroughput',
            data: reports.map(r => r.stepSummaries?.[0]?.primaryMsgPerSec ?? 0),
            backgroundColor: reports.map((_, i) => RUN_COLORS[i % RUN_COLORS.length] + 'cc'),
            borderColor: reports.map((_, i) => RUN_COLORS[i % RUN_COLORS.length]),
            borderWidth: 1.5
        });
    } else if (focus === 'latency') {
        [
            { key: 'p50', label: 'p50 Median (ms)', color: '#22c55e' },
            { key: 'p95', label: 'p95 Latency (ms)', color: '#38bdf8' },
            { key: 'p99', label: 'p99 Tail (ms)', color: '#ff9800' }
        ].forEach(cfg => {
            datasets.push({
                label: cfg.label,
                yAxisID: 'yLatency',
                data: reports.map(r => {
                    const s = r.stepSummaries?.[0];
                    return microsToChartMs(getStepLatencyMicros(s, cfg.key), isWallClockMs(r), (s?.primaryMsgPerSec || 0) > 0) ?? 0;
                }),
                backgroundColor: cfg.color + 'cc',
                borderColor: cfg.color,
                borderWidth: 1.5
            });
        });
    } else {
        datasets.push(
            {
                label: 'Throughput (msg/s)',
                yAxisID: 'yThroughput',
                data: reports.map(r => r.stepSummaries?.[0]?.primaryMsgPerSec ?? 0),
                backgroundColor: '#38bdf8cc',
                borderColor: '#38bdf8',
                borderWidth: 1.5
            },
            {
                label: `${pctMeta.short} Latency (ms)`,
                yAxisID: 'yLatency',
                data: reports.map(r => {
                    const s = r.stepSummaries?.[0];
                    return microsToChartMs(getStepLatencyMicros(s, latencyPercentile), isWallClockMs(r), (s?.primaryMsgPerSec || 0) > 0) ?? 0;
                }),
                backgroundColor: '#ff9800cc',
                borderColor: '#ff9800',
                borderWidth: 1.5
            }
        );
    }

    return new window.Chart(canvas, {
        type: 'bar',
        plugins: [bgPlugin],
        data: { labels, datasets },
        options: buildChartOptions(
            'Throughput (msg/s)',
            focus === 'latency' ? 'Latency Percentiles (ms)' : pctMeta.axisLabel,
            focus
        )
    });
}

function buildTimelineChart(canvas, reports, focus, bgPlugin) {
    const maxSec = Math.max(1, ...reports.map(r => (r.timeline || []).length));
    const labels = Array.from({ length: maxSec }, (_, i) => `${i + 1}s`);
    const pctMeta = LATENCY_META[latencyPercentile];
    const datasets = [];

    if (reports.length === 1) {
        const r = reports[0];
        const wallClockMs = isWallClockMs(r);
        const tl = r.timeline || [];

        if (focus === 'throughput' || focus === 'both') {
            datasets.push({
                label: 'Produced (msg/s)',
                yAxisID: 'yThroughput',
                data: tl.map(t => t.sentPerSec),
                borderColor: '#38bdf8',
                backgroundColor: '#38bdf81a',
                fill: true,
                borderWidth: 2,
                pointRadius: tl.map(t => t.reconnectEvents > 0 ? 5.5 : 0),
                pointBackgroundColor: tl.map(t => t.reconnectEvents > 0 ? '#ef4444' : '#38bdf8'),
                tension: 0.15
            });
            datasets.push({
                label: 'Consumed (msg/s)',
                yAxisID: 'yThroughput',
                data: tl.map(t => t.recvPerSec),
                borderColor: '#22c55e',
                borderWidth: 1.8,
                pointRadius: 0,
                tension: 0.15
            });
        }

        if (focus === 'both') {
            datasets.push({
                label: `${pctMeta.short} Latency (ms)`,
                yAxisID: 'yLatency',
                data: tl.map(t => microsToChartMs(getStepLatencyMicros(t, latencyPercentile), wallClockMs, (t.recvPerSec || 0) > 0)),
                borderColor: '#ff9800',
                borderDash: [5, 4],
                borderWidth: 1.7,
                pointRadius: 0,
                tension: 0.15
            });
        } else if (focus === 'latency') {
            [
                { key: 'p50', label: 'p50 Median (ms)', color: '#22c55e', dash: [] },
                { key: 'p95', label: 'p95 Latency (ms)', color: '#38bdf8', dash: [] },
                { key: 'p99', label: 'p99 Tail (ms)', color: '#ff9800', dash: [5, 4] }
            ].forEach(cfg => {
                datasets.push({
                    label: cfg.label,
                    yAxisID: 'yLatency',
                    data: tl.map(t => microsToChartMs(getStepLatencyMicros(t, cfg.key), wallClockMs, (t.recvPerSec || 0) > 0)),
                    borderColor: cfg.color,
                    borderDash: cfg.dash,
                    borderWidth: cfg.key === latencyPercentile ? 2.4 : 1.5,
                    pointRadius: 0,
                    tension: 0.15
                });
            });
        }
    } else {
        reports.forEach((r, idx) => {
            const color = RUN_COLORS[idx % RUN_COLORS.length];
            const wallClockMs = isWallClockMs(r);
            const runTitle = describeRunForLegend(r, idx, reports);
            const tl = r.timeline || [];
            const role = r.workload?.role || 'BOTH';
            const isConsumerOnly = role === 'RECEIVER' || role === 'RESPONDER';

            if (focus === 'throughput' || focus === 'both') {
                datasets.push({
                    label: `${runTitle} — msg/s`,
                    yAxisID: 'yThroughput',
                    data: labels.map((_, sIdx) => {
                        const tick = tl[sIdx];
                        if (!tick) return null;
                        return isConsumerOnly ? tick.recvPerSec : tick.sentPerSec;
                    }),
                    borderColor: color,
                    borderWidth: 2.2,
                    pointRadius: labels.map((_, sIdx) => (tl[sIdx]?.reconnectEvents > 0 ? 5 : 0)),
                    pointBackgroundColor: '#ef4444',
                    tension: 0.15
                });
            }

            if (focus === 'latency' || focus === 'both') {
                const latOnly = focus === 'latency';
                datasets.push({
                    label: `${runTitle} — ${pctMeta.short} (ms)`,
                    yAxisID: 'yLatency',
                    data: labels.map((_, sIdx) => {
                        const tick = tl[sIdx];
                        return tick
                            ? microsToChartMs(getStepLatencyMicros(tick, latencyPercentile), wallClockMs, (tick.recvPerSec || 0) > 0)
                            : null;
                    }),
                    borderColor: color,
                    borderDash: latOnly ? [] : [5, 4],
                    borderWidth: latOnly ? 2.2 : 1.5,
                    pointRadius: 0,
                    tension: 0.15
                });
            }
        });
    }

    const singleWallClock = reports.length === 1 && isWallClockMs(reports[0]);
    const latencyAxis = singleWallClock
        ? `${pctMeta.short} Transit (ms, wall-clock)`
        : (focus === 'latency' && reports.length === 1 ? 'Latency Percentiles (ms)' : pctMeta.axisLabel);

    return new window.Chart(canvas, {
        type: 'line',
        plugins: [bgPlugin],
        data: { labels, datasets },
        options: buildChartOptions(
            'Rate (msg/s)',
            latencyAxis,
            focus,
            items => {
                const secIdx = items[0]?.dataIndex;
                const notes = [];
                reports.forEach((r, rIdx) => {
                    const tick = (r.timeline || [])[secIdx];
                    if (!tick) return;
                    const concurrencyText = formatRoleConcurrency(tick.activeThreads, r.workload?.role, r.mode);
                    if (reports.length === 1) {
                        notes.push(`Phase: ${tick.phase} • Step #${tick.stepIndex} (${concurrencyText}) • Conns: ${tick.activeConnections}/side • CPU: ${tick.clientCpuPct}%`);
                    } else if (tick.phase === 'WARMUP') {
                        notes.push(`#${rIdx + 1} (${getReportBrokerName(r)}): WARMUP Step #${tick.stepIndex} (${concurrencyText})`);
                    }
                    if (tick.reconnectEvents > 0) {
                        notes.push(`Reconnect #${rIdx + 1} (${getReportBrokerName(r)}): ${tick.reconnectEvents} event(s)`);
                    }
                });
                return notes;
            }
        )
    });
}

function buildChartOptions(throughputAxisTitle, latencyAxisTitle, focus, afterBodyCb) {
    const showThroughput = focus === 'throughput' || focus === 'both';
    const showLatency = focus === 'latency' || focus === 'both';
    const latencyOnLeft = focus === 'latency';

    const scales = {
        x: {
            ticks: { color: '#94a3b8', maxTicksLimit: 18 },
            grid: { color: 'rgba(148, 163, 184, 0.10)' }
        }
    };

    if (showThroughput) {
        scales.yThroughput = {
            type: 'linear',
            position: 'left',
            beginAtZero: true,
            ticks: { color: '#cbd5e1' },
            grid: { color: 'rgba(148, 163, 184, 0.14)' },
            title: { display: true, text: throughputAxisTitle, color: '#94a3b8' }
        };
    }

    if (showLatency) {
        scales.yLatency = {
            type: 'linear',
            position: latencyOnLeft ? 'left' : 'right',
            beginAtZero: true,
            ticks: { color: '#cbd5e1' },
            grid: latencyOnLeft
                ? { color: 'rgba(148, 163, 184, 0.14)' }
                : { drawOnChartArea: false },
            title: { display: true, text: latencyAxisTitle, color: '#94a3b8' }
        };
    }

    return {
        responsive: true,
        maintainAspectRatio: false,
        interaction: { mode: 'index', intersect: false },
        plugins: {
            legend: {
                labels: { color: '#cbd5e1', boxWidth: 14, font: { size: 12 } }
            },
            tooltip: {
                backgroundColor: 'rgba(15, 23, 42, 0.95)',
                titleColor: '#f8fafc',
                bodyColor: '#e2e8f0',
                borderColor: 'rgba(56, 189, 248, 0.35)',
                borderWidth: 1,
                callbacks: afterBodyCb ? { afterBody: afterBodyCb } : {}
            }
        },
        scales
    };
}

function renderStepTable(reports) {
    const titleEl = document.getElementById('stepBreakdownTitle');
    const thead = document.getElementById('stepBreakdownThead');
    const tbody = document.getElementById('stepBreakdownTbody');
    thead.replaceChildren();
    tbody.replaceChildren();

    if (reports.length === 1) {
        const r = reports[0];
        const role = r.workload?.role || 'BOTH';
        const wallClockMs = isWallClockMs(r);
        titleEl.textContent = wallClockMs
            ? 'Step-by-Step Telemetry Breakdown — Transit Latency in Whole ms (Wall-Clock)'
            : `Step-by-Step Telemetry Breakdown — ${describeLatencySemantics(r)}`;

        const hr = document.createElement('tr');
        ['Step', 'Concurrency', 'Max Conns', 'Primary msg/s', 'Sent/s', 'Recv/s', 'MB/s',
         'p50', 'p95', 'p99', 'p99.9', 'Errors', 'Reconn', 'Client CPU'].forEach((col, i) => {
            const th = document.createElement('th');
            th.textContent = col;
            if (i >= 1) th.className = 'num-col';
            hr.appendChild(th);
        });
        thead.appendChild(hr);

        (r.stepSummaries || []).forEach(s => {
            const tr = document.createElement('tr');
            const isOpt = s.threads === r.highlights?.optimalThreads && (r.stepSummaries || []).length > 1;
            const hasTraffic = (s.primaryMsgPerSec || 0) > 0;
            if (isOpt) tr.classList.add('results-row-optimal');

            const vals = [
                `#${s.stepIndex + 1}${isOpt ? ' ★' : ''}`,
                formatRoleConcurrency(s.threads, role, r.mode),
                s.connections,
                formatRate(s.primaryMsgPerSec),
                formatRate(s.avgSentPerSec),
                formatRate(s.avgRecvPerSec),
                s.avgMbPerSec.toFixed(2),
                formatMicros(s.p50Micros, wallClockMs, hasTraffic),
                formatMicros(s.p95Micros, wallClockMs, hasTraffic),
                formatMicros(s.p99Micros, wallClockMs, hasTraffic),
                formatMicros(s.p999Micros, wallClockMs, hasTraffic),
                s.totalErrors,
                s.reconnectCount,
                `${s.avgClientCpuPct.toFixed(1)}%${s.clientBottleneck ? ' ⚠' : ''}`
            ];

            vals.forEach((v, idx) => {
                const td = document.createElement('td');
                td.textContent = String(v);
                if (idx >= 1) td.className = 'num-col mono-cell';
                if (idx === 13 && s.clientBottleneck) td.style.color = '#f97316';
                tr.appendChild(td);
            });
            tbody.appendChild(tr);
        });
        return;
    }

    const allSingleStep = reports.every(r => (r.stepSummaries || []).length <= 1);
    if (allSingleStep) {
        renderSingleRunsComparisonTable(reports, titleEl, thead, tbody);
        return;
    }

    const pctMeta = LATENCY_META[latencyPercentile];
    titleEl.textContent = `Side-by-Side Step Comparison (Throughput & ${pctMeta.short})`;

    const hr = document.createElement('tr');
    const thThr = document.createElement('th');
    thThr.textContent = 'Step Concurrency';
    hr.appendChild(thThr);

    reports.forEach((r, idx) => {
        const brokerShort = truncateText(getReportBrokerName(r), 20);
        const fullTooltip = `#${idx + 1} ${getReportBrokerName(r)} (${r.broker?.protocol || 'JMS'}) — ${describeLatencySemantics(r)} • ${cleanLegacySweepLabel(r.label || r.runId)} • ${r.broker?.maskedEffectiveUri || ''}`;

        const thRate = document.createElement('th');
        thRate.className = 'num-col';
        thRate.textContent = `#${idx + 1} ${brokerShort} msg/s${idx > 0 ? ' (Δ%)' : ''}`;
        thRate.title = fullTooltip;

        const thLat = document.createElement('th');
        thLat.className = 'num-col';
        thLat.textContent = `#${idx + 1} ${pctMeta.short}${idx > 0 ? ' (Δ%)' : ''}`;
        thLat.title = fullTooltip;

        hr.append(thRate, thLat);
    });
    thead.appendChild(hr);

    const allThreads = Array.from(
        new Set(reports.flatMap(r => (r.stepSummaries || []).map(s => s.threads)))
    ).sort((a, b) => a - b);

    const baseMap = new Map((reports[0].stepSummaries || []).map(s => [s.threads, s]));

    allThreads.forEach(t => {
        const tr = document.createElement('tr');
        const tdT = document.createElement('td');
        tdT.className = 'mono-cell';
        tdT.textContent = formatStepAxisLabel(t, reports);
        tr.appendChild(tdT);

        const baseStep = baseMap.get(t);
        const baseLat = getStepLatencyMicros(baseStep, latencyPercentile);

        reports.forEach((r, idx) => {
            const wallClockMs = isWallClockMs(r);
            const step = (r.stepSummaries || []).find(s => s.threads === t);
            const tdRate = document.createElement('td');
            tdRate.className = 'num-col mono-cell';
            const tdLat = document.createElement('td');
            tdLat.className = 'num-col mono-cell';

            if (!step) {
                tdRate.textContent = '—';
                tdLat.textContent = '—';
            } else {
                let rateText = formatRate(step.primaryMsgPerSec);
                if (idx > 0 && baseStep && baseStep.primaryMsgPerSec > 0) {
                    const pct = ((step.primaryMsgPerSec - baseStep.primaryMsgPerSec) / baseStep.primaryMsgPerSec) * 100.0;
                    const sign = pct >= 0 ? '+' : '';
                    rateText += ` (${sign}${pct.toFixed(1)}%)`;
                    tdRate.style.color = pct >= 0 ? '#22c55e' : '#f97316';
                }
                tdRate.textContent = rateText;

                const stepLat = getStepLatencyMicros(step, latencyPercentile);
                let latText = formatMicros(stepLat, wallClockMs, (step.primaryMsgPerSec || 0) > 0);
                if (idx > 0 && baseLat > 0 && stepLat > 0) {
                    const latPct = ((stepLat - baseLat) / baseLat) * 100.0;
                    const sign = latPct >= 0 ? '+' : '';
                    latText += ` (${sign}${latPct.toFixed(1)}%)`;
                    tdLat.style.color = latPct <= 0 ? '#22c55e' : '#f97316';
                }
                tdLat.textContent = latText;
            }
            tr.append(tdRate, tdLat);
        });
        tbody.appendChild(tr);
    });
}

function renderSingleRunsComparisonTable(reports, titleEl, thead, tbody) {
    const pctMeta = LATENCY_META[latencyPercentile];
    titleEl.textContent = 'Side-by-Side Run Comparison';
    const hr = document.createElement('tr');
    ['Run', 'Broker Profile', 'Concurrency', 'Max Conns', 'Primary msg/s', 'Δ msg/s', 'MB/s',
     'p50', 'p95', 'p99', `Δ ${pctMeta.short}`, 'p99.9', 'Client CPU'].forEach((col, i) => {
        const th = document.createElement('th');
        th.textContent = col;
        if (i >= 2) th.className = 'num-col';
        hr.appendChild(th);
    });
    thead.appendChild(hr);

    const baseStep = reports[0].stepSummaries?.[0];
    const baseRate = baseStep?.primaryMsgPerSec || 0;
    const baseLat = getStepLatencyMicros(baseStep, latencyPercentile);

    reports.forEach((r, idx) => {
        const s = r.stepSummaries?.[0];
        if (!s) return;
        const wallClockMs = isWallClockMs(r);
        const hasTraffic = (s.primaryMsgPerSec || 0) > 0;

        const tr = document.createElement('tr');

        const tdRun = document.createElement('td');
        tdRun.style.borderLeft = `3px solid ${RUN_COLORS[idx % RUN_COLORS.length]}`;
        const timePart = extractShortTime(r.startedAt);
        tdRun.textContent = `#${idx + 1} ${cleanLegacySweepLabel(r.label || r.runId)}${timePart ? ` (${timePart})` : ''}`;
        tr.appendChild(tdRun);

        const tdBroker = document.createElement('td');
        const brokerDiv = document.createElement('div');
        brokerDiv.className = 'profile-title';
        brokerDiv.textContent = getReportBrokerName(r);
        const protoSub = document.createElement('div');
        protoSub.className = 'profile-sub';
        const brokerTypeLabel = BROKER_TYPE_LABELS[r.broker?.brokerType] || r.broker?.brokerType || 'Broker';
        protoSub.textContent = `${brokerTypeLabel} • ${r.broker?.protocol || 'JMS'} • ${describeLatencySemantics(r)}`;
        tdBroker.append(brokerDiv, protoSub);
        tr.appendChild(tdBroker);

        let rateDelta = 'Baseline';
        let rateColor = '';
        if (idx > 0 && baseRate > 0) {
            const pct = ((s.primaryMsgPerSec - baseRate) / baseRate) * 100.0;
            rateDelta = `${pct >= 0 ? '+' : ''}${pct.toFixed(1)}%`;
            rateColor = pct >= 0 ? '#22c55e' : '#f97316';
        }

        const stepLat = getStepLatencyMicros(s, latencyPercentile);
        let latDelta = 'Baseline';
        let latColor = '';
        if (idx > 0 && baseLat > 0 && stepLat > 0) {
            const pct = ((stepLat - baseLat) / baseLat) * 100.0;
            latDelta = `${pct >= 0 ? '+' : ''}${pct.toFixed(1)}%`;
            latColor = pct <= 0 ? '#22c55e' : '#f97316';
        }

        const cells = [
            { text: formatRoleConcurrency(s.threads, r.workload?.role, r.mode) },
            { text: String(s.connections) },
            { text: formatRate(s.primaryMsgPerSec) },
            { text: rateDelta, color: rateColor },
            { text: s.avgMbPerSec.toFixed(2) },
            { text: formatMicros(s.p50Micros, wallClockMs, hasTraffic) },
            { text: formatMicros(s.p95Micros, wallClockMs, hasTraffic) },
            { text: formatMicros(s.p99Micros, wallClockMs, hasTraffic) },
            { text: latDelta, color: latColor },
            { text: formatMicros(s.p999Micros, wallClockMs, hasTraffic) },
            { text: `${s.avgClientCpuPct.toFixed(1)}%${s.clientBottleneck ? ' ⚠' : ''}`,
              color: s.clientBottleneck ? '#f97316' : '' }
        ];

        cells.forEach(cell => {
            const td = document.createElement('td');
            td.className = 'num-col mono-cell';
            td.textContent = cell.text;
            if (cell.color) td.style.color = cell.color;
            tr.appendChild(td);
        });
        tbody.appendChild(tr);
    });
}

function exportChartAsPng() {
    const canvas = document.getElementById('resultsChartCanvas');
    if (!canvas || !chartInstance) return;
    const focus = resolveEffectiveFocus(comparedRunIds.length >= 2 ? comparedRunIds.length : 1);
    const focusTag = focus === 'throughput' ? 'throughput' : `${focus}-${latencyPercentile}`;
    canvas.toBlob(blob => {
        if (!blob) return;
        const url = URL.createObjectURL(blob);
        const link = document.createElement('a');
        const suffix = comparedRunIds.length >= 2 ? 'comparison' : (activeSingleRunId || 'chart');
        link.download = `mq-benchmark-${suffix}-${chartMode}-${focusTag}.png`;
        link.href = url;
        link.click();
        setTimeout(() => URL.revokeObjectURL(url), 1500);
    }, 'image/png');
}

function exportActiveRunCsv() {
    if (comparedRunIds.length >= 2 || !activeSingleRunId) return;
    window.location.href = `/api/runs/${encodeURIComponent(activeSingleRunId)}/csv`;
}

async function exportActiveRunJson() {
    if (comparedRunIds.length >= 2 || !activeSingleRunId) return;
    const report = await fetchReportCached(activeSingleRunId);
    if (!report) return;

    const blob = new Blob([JSON.stringify(report, null, 2)], { type: 'application/json' });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.download = `mq-benchmark-${activeSingleRunId}.json`;
    a.href = url;
    a.click();
    setTimeout(() => URL.revokeObjectURL(url), 1500);
}

function createActionBtn(label, danger, onClick) {
    const btn = document.createElement('button');
    btn.type = 'button';
    btn.className = danger ? 'btn-icon danger' : 'btn-secondary-sm';
    if (danger) {
        btn.style.width = 'auto';
        btn.style.padding = '3px 8px';
        btn.style.fontSize = '0.78em';
    }
    btn.textContent = label;
    btn.addEventListener('click', onClick);
    return btn;
}

function isWallClockMs(reportOrEntry) {
    if (!reportOrEntry) return false;
    const unit = reportOrEntry.workload?.latencyUnit || reportOrEntry.latencyUnit;
    if (unit) {
        return String(unit).toLowerCase() === 'ms';
    }
    const role = reportOrEntry.workload?.role || reportOrEntry.role;
    return String(role || '').toUpperCase() === 'RECEIVER';
}

function describeLatencySemantics(report) {
    const metric = report?.workload?.latencyMetric;
    const sendMode = report?.broker?.effectiveSendMode;
    const role = String(report?.workload?.role || 'BOTH').toUpperCase();

    if (metric === 'JMS_TIMESTAMP_TRANSIT_WALLCLOCK_MS' || role === 'RECEIVER') {
        return 'Transit (ms, clock-dependent)';
    }
    if (metric === 'REQUEST_REPLY_RTT_US' || role === 'REQUESTER') {
        return 'Request-Reply RTT';
    }
    if (metric === 'RESPONDER_REPLY_SEND_US' || role === 'RESPONDER') {
        return 'Responder Reply Send';
    }
    if (metric === 'IN_JVM_TRANSIT_NANOTIME_US') {
        return 'In-JVM E2E Transit';
    }
    if (sendMode && SEND_MODE_LABELS[sendMode]) {
        return `Send (${SEND_MODE_LABELS[sendMode]})`;
    }
    return report?.workload?.transacted
        ? 'Send (Sync TX Commit)'
        : (report?.workload?.persistent !== false ? 'Send (Persistent)' : 'Send (Non-Persistent)');
}

function getReportBrokerName(report) {
    const b = report?.broker || {};
    return formatBrokerName(b.profileName, b.brokerType, b.protocol);
}

function formatBrokerName(rawProfileName, brokerType, protocol) {
    const trimmed = String(rawProfileName || '').trim();
    const looksLikeRawUri = !trimmed
        || /^[a-zA-Z0-9+.-]+:\/\//.test(trimmed)
        || /^\([a-zA-Z0-9+.-]+:\/\//.test(trimmed);

    if (!looksLikeRawUri) {
        return trimmed;
    }

    const shortTypeMap = {
        ARTEMIS: 'Artemis',
        REDHAT_AMQ: 'Red Hat AMQ',
        ACTIVEMQ: 'ActiveMQ',
        RABBITMQ: 'RabbitMQ',
        IBMMQ: 'IBM MQ'
    };
    const typeName = shortTypeMap[brokerType]
        || (protocol === 'CORE' ? 'Artemis' : (protocol === 'MQI' ? 'IBM MQ' : 'Broker'));

    const cleanHost = trimmed
        .replace(/^\(+|\)+$/g, '')
        .split(',')[0]
        .replace(/^[a-zA-Z0-9+.-]+:\/\//, '')
        .split(/[/?#)]/)[0]
        .trim();

    return cleanHost ? `${typeName} (${cleanHost})` : typeName;
}

function cleanLegacySweepLabel(label) {
    return String(label || '').replace(/\(Sweep\)/gi, '(Stepped)');
}

function describeRunForLegend(report, idx, allReports) {
    const brokerName = getReportBrokerName(report);
    const label = cleanLegacySweepLabel(report.label || report.runId);

    if (allReports.length === 1) {
        return `${brokerName} · ${label}`;
    }

    const threads = report.highlights?.optimalThreads || report.stepSummaries?.[0]?.threads || 1;
    const concurrency = formatRoleConcurrency(threads, report.workload?.role, report.mode);
    const timePart = extractShortTime(report.startedAt);

    if (report.mode === 'SINGLE_RUN') {
        return `#${idx + 1} ${brokerName} · ${label} · ${concurrency}${timePart ? ` (${timePart})` : ''}`;
    }

    const duplicateCombo = allReports.some((other, oIdx) =>
        oIdx !== idx
        && getReportBrokerName(other) === brokerName
        && cleanLegacySweepLabel(other.label || other.runId) === label
    );

    return `#${idx + 1} ${brokerName} · ${label}${duplicateCombo && timePart ? ` (${timePart})` : ''}`;
}

function formatStepAxisLabel(stepThreads, reports) {
    const allStepped = reports.every(r => r.mode === 'THREAD_SWEEP');
    if (allStepped && reports.length > 0) {
        const firstRole = reports[0].workload?.role || 'BOTH';
        const sameRole = reports.every(r => (r.workload?.role || 'BOTH') === firstRole);
        if (sameRole) {
            return formatRoleConcurrency(stepThreads, firstRole, 'THREAD_SWEEP');
        }
    }
    return formatThreads(stepThreads);
}

function formatRoleConcurrency(count, role, mode) {
    const n = Number(count) || 0;
    if (mode === 'THREAD_SWEEP') {
        const r = String(role || 'BOTH').toUpperCase();
        if (r === 'BOTH' || r === 'REQUESTER') return `${n} P / ${n} C`;
        if (r === 'SENDER') return `${n} ${n === 1 ? 'producer' : 'producers'}`;
        if (r === 'RECEIVER' || r === 'RESPONDER') return `${n} ${n === 1 ? 'consumer' : 'consumers'}`;
    }
    return formatThreads(n);
}

function getStepLatencyMicros(stepOrTick, pctKey = latencyPercentile) {
    if (!stepOrTick) return 0;
    const field = LATENCY_META[pctKey]?.field || 'p95Micros';
    const raw = stepOrTick[field];
    if (raw !== undefined && raw !== null) {
        return Number(raw);
    }
    return Number(stepOrTick.p99Micros || 0);
}

function getOptimalLatencyMicros(report, pctKey = latencyPercentile) {
    if (!report) return 0;
    const steps = report.stepSummaries || [];
    const optStep = steps.find(s => s.threads === report.highlights?.optimalThreads) || steps[0];
    if (optStep) {
        return getStepLatencyMicros(optStep, pctKey);
    }
    if (pctKey === 'p95' && report.highlights?.p95AtOptimalMicros !== undefined && report.highlights?.p95AtOptimalMicros !== null) {
        return Number(report.highlights.p95AtOptimalMicros);
    }
    return pctKey === 'p99' ? Number(report.highlights?.p99AtOptimalMicros || 0) : 0;
}

function microsToChartMs(micros, wallClockMs = false, hasTraffic = false) {
    if (micros === null || micros === undefined || Number.isNaN(Number(micros))) return null;
    const num = Number(micros);
    if (wallClockMs) {
        if (num < 0 || (num === 0 && !hasTraffic)) return null;
        return Math.round(num / 1000.0);
    }
    if (num <= 0) return null;
    return Number((num / 1000.0).toFixed(3));
}

function truncateText(str, maxLen) {
    const s = String(str || '');
    return s.length > maxLen ? s.slice(0, maxLen - 1) + '…' : s;
}

function extractShortTime(iso) {
    if (!iso) return '';
    const match = String(iso).match(/T(\d{2}:\d{2}:\d{2})/);
    return match ? match[1] : '';
}

function formatThreads(count) {
    const n = Number(count) || 0;
    return `${n} ${n === 1 ? 'thread' : 'threads'}`;
}

function formatIsoTimestamp(iso) {
    if (!iso) return '—';
    return String(iso).replace('T', ' ').replace('Z', '');
}

function formatBytes(bytes) {
    if (!bytes || bytes <= 0) return '0 B';
    if (bytes >= 1024 && bytes % 1024 === 0) return `${bytes / 1024} KB`;
    return `${bytes} B`;
}

function formatRate(rate) {
    return Number(rate || 0).toLocaleString(undefined, { maximumFractionDigits: 1 });
}

function formatMicros(micros, wallClockMs = false, hasTraffic = false) {
    if (micros === null || micros === undefined || Number.isNaN(Number(micros))) return '—';
    const num = Number(micros);
    if (wallClockMs) {
        if (num < 0 || (num === 0 && !hasTraffic)) return '—';
        return `${Math.round(num / 1000.0)} ms`;
    }
    if (num <= 0) return '—';
    return `${(num / 1000.0).toFixed(2)} ms`;
}

function showBanner(msg, isError) {
    const el = document.getElementById('resultsBanner');
    if (!el) return;
    el.textContent = msg;
    el.className = `settings-banner ${isError ? 'err' : 'ok'}`;
    el.hidden = false;
}

function hideBanner() {
    const el = document.getElementById('resultsBanner');
    if (el) el.hidden = true;
}
