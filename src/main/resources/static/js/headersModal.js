import { apiGet, apiPost } from './api.js';

const HEADER_PRESETS = [
    { label: 'UUID v4 ({{uuid}})', value: '{{uuid}}' },
    { label: 'Run ID ({{runId}})', value: '{{runId}}' },
    { label: 'W3C Traceparent ({{traceparent}})', value: '{{traceparent}}' },
    { label: 'Sequence # ({{seq}})', value: '{{seq}}' },
    { label: 'ISO-8601 Timestamp ({{timestamp}})', value: '{{timestamp}}' },
    { label: 'ISO Date ({{date}})', value: '{{date}}' },
    { label: 'Epoch ms ({{epochMs}})', value: '{{epochMs}}' },
    { label: 'Queue Name ({{destination}})', value: '{{destination}}' }
];

const STANDARD_ORG_PRESET = [
    { name: 'messageId', valueTemplate: '{{uuid}}', enabled: true },
    { name: 'conversationId', valueTemplate: '{{runId}}', enabled: true },
    { name: 'traceparent', valueTemplate: '{{traceparent}}', enabled: true },
    { name: 'sentAt', valueTemplate: '{{timestamp}}', enabled: true }
];

let orgConfig = { enabled: false, headers: [] };
let runOverrideConfig = null;
let runEnabledOverride = null;

let modalContext = 'benchmark'; // 'benchmark' | 'settings'
let draftHeaders = [];
let settingsBound = false;
let contextProvider = () => ({ destination: 'benchmark.q.1' });

export function initHeadersModal(getContextFn) {
    if (typeof getContextFn === 'function') {
        contextProvider = getContextFn;
    }

    const on = (id, evt, fn) => {
        const el = document.getElementById(id);
        if (el) el.addEventListener(evt, fn);
    };

    on('customHeadersEnabled', 'change', handleInlineBenchmarkToggle);
    on('btnConfigHeaders', 'click', () => openHeadersModal('benchmark', false));

    on('btnCloseHeadersModal', 'click', closeHeadersModal);
    on('btnCancelHeadersModal', 'click', closeHeadersModal);
    on('btnAddHeaderRow', 'click', () => {
        draftHeaders.push({ name: '', valueTemplate: '{{uuid}}', enabled: true });
        renderDraftRows();
    });
    on('btnLoadPresetHeaders', 'click', loadStandardPresetIntoDraft);
    on('btnResetToOrgDefaults', 'click', resetRunOverrideToOrgDefaults);
    on('btnClearAllHeaders', 'click', () => {
        draftHeaders = [];
        document.getElementById('hdrModalEnabled').checked = false;
        hidePreview();
        renderDraftRows();
    });
    on('btnPreviewHeaders', 'click', runHeadersPreview);
    on('btnSaveHeadersModal', 'click', saveOrApplyFromModal);

    const modal = document.getElementById('headersModal');
    if (modal) {
        modal.addEventListener('click', e => {
            if (e.target === modal) closeHeadersModal();
        });
    }

    initSettingsHeadersControls();
    refreshHeadersFromServer();
}

export function initSettingsHeadersControls() {
    if (settingsBound || !document.getElementById('btnEditOrgHeaders')) {
        return;
    }
    settingsBound = true;
    document.getElementById('btnEditOrgHeaders')?.addEventListener('click', () => {
        openHeadersModal('settings', false);
    });
    renderSettingsOrgHeadersCard();
}

export function syncOrgHeadersFromSettings(rawCfg) {
    if (!rawCfg) return;
    orgConfig = normalizeHeadersConfig(rawCfg);
    renderSettingsOrgHeadersCard();
    updateBenchmarkInlineBadge();
}

export function isHeadersEnabledForRun() {
    const effective = getEffectiveRunConfig();
    return Boolean(effective.enabled && countActiveRules(effective.headers) > 0);
}

export function getRuntimeHeadersPayload() {
    if (!runOverrideConfig) {
        return {};
    }
    return {
        customHeadersConfig: {
            enabled: isHeadersEnabledForRun(),
            headers: runOverrideConfig.headers
        }
    };
}

async function refreshHeadersFromServer() {
    try {
        const data = await apiGet('/api/benchmark/headers');
        if (data?.config) {
            orgConfig = normalizeHeadersConfig(data.config);
            renderSettingsOrgHeadersCard();
            updateBenchmarkInlineBadge();
        }
    } catch (err) {
        console.error('Failed to load custom headers configuration:', err);
    }
}

function getEffectiveRunConfig() {
    const base = runOverrideConfig || orgConfig;
    const enabled = (runEnabledOverride !== null) ? runEnabledOverride : base.enabled;
    return {
        enabled: Boolean(enabled),
        headers: base.headers || []
    };
}

function handleInlineBenchmarkToggle(e) {
    const wantsEnabled = e.target.checked;
    const effective = getEffectiveRunConfig();
    const activeCount = countActiveRules(effective.headers);

    if (wantsEnabled && activeCount === 0) {
        e.target.checked = false;
        openHeadersModal('benchmark', true);
        return;
    }

    runEnabledOverride = wantsEnabled;
    updateBenchmarkInlineBadge();
}

function updateBenchmarkInlineBadge() {
    const checkbox = document.getElementById('customHeadersEnabled');
    const badge = document.getElementById('customHeadersBadge');
    if (!checkbox || !badge) return;

    const effective = getEffectiveRunConfig();
    const activeCount = countActiveRules(effective.headers);
    const totalCount = (effective.headers || []).length;
    const isOverride = Boolean(runOverrideConfig);
    const isActive = Boolean(effective.enabled && activeCount > 0);

    checkbox.checked = isActive;
    badge.classList.remove('active', 'ready');

    if (totalCount === 0 || activeCount === 0) {
        badge.textContent = 'Not configured';
        return;
    }

    const sourceLabel = isOverride ? 'Run override' : 'Org defaults';
    if (isActive) {
        badge.textContent = `${sourceLabel} (${activeCount})`;
        badge.classList.add('active');
    } else {
        badge.textContent = `Off (${activeCount} ${isOverride ? 'override' : 'defaults'})`;
        badge.classList.add('ready');
    }
}

function renderSettingsOrgHeadersCard() {
    const container = document.getElementById('orgHeadersList');
    const badge = document.getElementById('orgHeadersStatusBadge');
    if (!container) return;

    const activeCount = countActiveRules(orgConfig.headers);
    if (badge) {
        if (orgConfig.headers.length === 0) {
            badge.textContent = 'None configured';
        } else if (orgConfig.enabled && activeCount > 0) {
            badge.textContent = `Enabled by default (${activeCount} active)`;
        } else {
            badge.textContent = `Saved (${activeCount} configured, off by default)`;
        }
    }

    container.replaceChildren();
    if (orgConfig.headers.length === 0) {
        const empty = document.createElement('div');
        empty.className = 'empty-hint';
        empty.textContent = 'No Organization Default Headers saved yet. Configure reusable JMS properties (e.g. messageId, conversationId, traceparent, tenantId) for all runs.';
        container.appendChild(empty);
        return;
    }

    orgConfig.headers.forEach(rule => {
        const item = document.createElement('div');
        item.className = 'profile-item';
        if (!rule.enabled) {
            item.style.opacity = '0.55';
        }

        const meta = document.createElement('div');
        meta.className = 'profile-meta';

        const title = document.createElement('div');
        title.className = 'profile-title';
        title.style.fontFamily = 'ui-monospace, SFMono-Regular, Menlo, Consolas, monospace';
        title.textContent = rule.name;

        const sub = document.createElement('div');
        sub.className = 'profile-sub';
        sub.textContent = `Value: ${rule.valueTemplate || '(empty)'}${rule.enabled ? '' : ' • Disabled'}`;

        meta.append(title, sub);
        item.appendChild(meta);
        container.appendChild(item);
    });
}

function openHeadersModal(context, defaultEnableOnOpen) {
    modalContext = context;
    hideBanner();
    hidePreview();

    const isSettings = context === 'settings';
    const source = isSettings ? orgConfig : getEffectiveRunConfig();

    draftHeaders = (source.headers || []).map(r => ({ ...r }));
    if (draftHeaders.length === 0) {
        draftHeaders.push({ name: '', valueTemplate: '{{uuid}}', enabled: true });
    }

    const hasConfigured = countActiveRules(source.headers) > 0;
    const modalEnabled = document.getElementById('hdrModalEnabled');
    if (modalEnabled) {
        modalEnabled.checked = defaultEnableOnOpen ? true : (hasConfigured ? Boolean(source.enabled) : true);
    }

    const enabledLabel = document.getElementById('hdrModalEnabledLabel');
    if (enabledLabel) {
        enabledLabel.textContent = isSettings ? 'Enable by default' : 'Active for run';
    }

    const tag = document.getElementById('hdrModalContextTag');
    if (tag) {
        tag.textContent = isSettings ? 'ORG DEFAULTS' : 'RUN OVERRIDE';
    }

    const resetBtn = document.getElementById('btnResetToOrgDefaults');
    if (resetBtn) {
        resetBtn.hidden = isSettings;
        resetBtn.disabled = !runOverrideConfig && runEnabledOverride === null;
    }

    const saveBtn = document.getElementById('btnSaveHeadersModal');
    if (saveBtn) {
        saveBtn.textContent = isSettings ? 'Save Organization Defaults' : 'Apply for Run';
    }

    renderDraftRows();
    document.getElementById('headersModal').hidden = false;
}

function closeHeadersModal() {
    const modal = document.getElementById('headersModal');
    if (modal) modal.hidden = true;
    updateBenchmarkInlineBadge();
}

function loadStandardPresetIntoDraft() {
    const existingNames = new Set(
        draftHeaders.map(h => h.name.trim().toLowerCase()).filter(Boolean)
    );
    draftHeaders = draftHeaders.filter(h => h.name.trim() !== '');

    STANDARD_ORG_PRESET.forEach(preset => {
        if (!existingNames.has(preset.name.toLowerCase())) {
            draftHeaders.push({ ...preset });
        }
    });

    document.getElementById('hdrModalEnabled').checked = true;
    renderDraftRows();
}

function resetRunOverrideToOrgDefaults() {
    runOverrideConfig = null;
    runEnabledOverride = null;
    draftHeaders = (orgConfig.headers || []).map(r => ({ ...r }));
    if (draftHeaders.length === 0) {
        draftHeaders.push({ name: '', valueTemplate: '{{uuid}}', enabled: true });
    }
    document.getElementById('hdrModalEnabled').checked = Boolean(orgConfig.enabled);
    const resetBtn = document.getElementById('btnResetToOrgDefaults');
    if (resetBtn) resetBtn.disabled = true;

    hidePreview();
    renderDraftRows();
    updateBenchmarkInlineBadge();
    showBanner('Reverted to stored Organization Default Headers.', false);
}

function renderDraftRows() {
    const tbody = document.getElementById('hdrRulesTbody');
    if (!tbody) return;
    tbody.replaceChildren();

    if (draftHeaders.length === 0) {
        const tr = document.createElement('tr');
        const td = document.createElement('td');
        td.colSpan = 3;
        td.className = 'empty-hint';
        td.style.padding = '12px';
        td.textContent = 'No headers defined. Click "+ Add Header" or "Load Standard Preset".';
        tr.appendChild(td);
        tbody.appendChild(tr);
        return;
    }

    draftHeaders.forEach((rule, index) => {
        const tr = document.createElement('tr');
        if (!rule.enabled) tr.classList.add('row-disabled');

        // Column 1: Enable checkbox
        const tdUse = document.createElement('td');
        tdUse.className = 'col-use';
        const cb = document.createElement('input');
        cb.type = 'checkbox';
        cb.checked = Boolean(rule.enabled);
        cb.addEventListener('change', e => {
            rule.enabled = e.target.checked;
            renderDraftRows();
        });
        tdUse.appendChild(cb);

        // Column 2: Header Name input
        const tdName = document.createElement('td');
        tdName.className = 'col-field';
        const nameInput = document.createElement('input');
        nameInput.type = 'text';
        nameInput.value = rule.name || '';
        nameInput.placeholder = 'e.g. messageId, traceparent, tenant_id';
        nameInput.style.width = '100%';
        nameInput.style.fontFamily = 'ui-monospace, SFMono-Regular, Menlo, Consolas, monospace';
        nameInput.addEventListener('input', () => {
            rule.name = nameInput.value;
        });
        tdName.appendChild(nameInput);

        // Column 3: Preset dropdown + Custom value input + Remove button
        const tdVal = document.createElement('td');
        tdVal.className = 'col-val';

        const combo = document.createElement('div');
        combo.className = 'env-val-combo';

        const presetSelect = document.createElement('select');
        presetSelect.disabled = !rule.enabled;

        const customOpt = document.createElement('option');
        customOpt.value = '__custom__';
        customOpt.textContent = 'Fixed / Custom value';
        presetSelect.appendChild(customOpt);

        HEADER_PRESETS.forEach(p => {
            const opt = document.createElement('option');
            opt.value = p.value;
            opt.textContent = p.label;
            presetSelect.appendChild(opt);
        });

        const valInput = document.createElement('input');
        valInput.type = 'text';
        valInput.value = rule.valueTemplate ?? '';
        valInput.placeholder = 'Fixed text or msg-{{seq}}...';
        valInput.disabled = !rule.enabled;

        const isKnownPreset = HEADER_PRESETS.some(p => p.value === valInput.value);
        presetSelect.value = isKnownPreset ? valInput.value : '__custom__';
        valInput.hidden = isKnownPreset;
        combo.classList.toggle('has-custom', !isKnownPreset);

        presetSelect.addEventListener('change', () => {
            const isCustom = presetSelect.value === '__custom__';
            valInput.hidden = !isCustom;
            combo.classList.toggle('has-custom', isCustom);
            if (!isCustom) {
                valInput.value = presetSelect.value;
                rule.valueTemplate = presetSelect.value;
            } else {
                valInput.focus();
                valInput.select();
            }
        });

        valInput.addEventListener('input', () => {
            rule.valueTemplate = valInput.value;
        });

        const rmBtn = document.createElement('button');
        rmBtn.type = 'button';
        rmBtn.className = 'btn-secondary-sm';
        rmBtn.textContent = '✕';
        rmBtn.title = 'Remove header';
        rmBtn.addEventListener('click', () => {
            draftHeaders.splice(index, 1);
            renderDraftRows();
        });

        combo.append(presetSelect, valInput, rmBtn);
        tdVal.appendChild(combo);

        tr.append(tdUse, tdName, tdVal);
        tbody.appendChild(tr);
    });
}

function buildCleanedDraftPayload() {
    const cleaned = draftHeaders
        .map(r => ({
            name: (r.name || '').trim(),
            valueTemplate: r.valueTemplate ?? '',
            enabled: Boolean(r.enabled)
        }))
        .filter(r => r.name.length > 0);

    const activeCount = countActiveRules(cleaned);
    const wantsEnabled = Boolean(document.getElementById('hdrModalEnabled')?.checked) && activeCount > 0;
    return {
        enabled: wantsEnabled,
        headers: cleaned
    };
}

async function runHeadersPreview() {
    hideBanner();
    const draftPayload = buildCleanedDraftPayload();
    if (countActiveRules(draftPayload.headers) === 0) {
        showBanner('Add and enable at least one named header to preview.', true);
        hidePreview();
        return;
    }

    const ctx = contextProvider();
    try {
        const res = await apiPost('/api/benchmark/headers/preview', {
            config: draftPayload,
            destination: ctx.destination || 'benchmark.q.1'
        });
        if (!res) return;
        const data = await safeJson(res);
        if (!res.ok) {
            showBanner(data.error || `Preview failed (HTTP ${res.status})`, true);
            hidePreview();
            return;
        }

        const out = document.getElementById('hdrPreviewOutput');
        if (out) {
            const lines = (data.headers || []).map(h => `${h.name} = "${h.value}"`);
            out.textContent = lines.join('\n');
            out.hidden = lines.length === 0;
        }
    } catch (err) {
        showBanner('Network error during header preview: ' + err.message, true);
    }
}

async function saveOrApplyFromModal() {
    hideBanner();
    const payload = buildCleanedDraftPayload();

    if (modalContext === 'settings') {
        try {
            const res = await apiPost('/api/benchmark/headers/save', payload);
            if (!res) return;
            const data = await safeJson(res);
            if (!res.ok) {
                showBanner(data.error || `Could not save headers (HTTP ${res.status})`, true);
                return;
            }
            orgConfig = normalizeHeadersConfig(data.config);
            renderSettingsOrgHeadersCard();
            updateBenchmarkInlineBadge();
            closeHeadersModal();
        } catch (err) {
            showBanner('Network error saving default headers: ' + err.message, true);
        }
        return;
    }

    // Benchmark Per-Run Override mode: validate via preview endpoint first
    if (payload.headers.length > 0) {
        const ctx = contextProvider();
        try {
            const res = await apiPost('/api/benchmark/headers/preview', {
                config: payload,
                destination: ctx.destination || 'benchmark.q.1'
            });
            if (!res) return;
            const data = await safeJson(res);
            if (!res.ok) {
                showBanner(data.error || 'Invalid JMS header configuration.', true);
                return;
            }
        } catch (err) {
            showBanner('Validation error: ' + err.message, true);
            return;
        }
    }

    runOverrideConfig = payload;
    runEnabledOverride = payload.enabled;
    updateBenchmarkInlineBadge();
    closeHeadersModal();
}

function normalizeHeadersConfig(raw) {
    const headers = Array.isArray(raw?.headers)
        ? raw.headers
            .filter(h => h && String(h.name || '').trim() !== '')
            .map(h => ({
                name: String(h.name).trim(),
                valueTemplate: h.valueTemplate !== undefined && h.valueTemplate !== null ? String(h.valueTemplate) : '',
                enabled: h.enabled !== undefined ? Boolean(h.enabled) : true
            }))
        : [];
    return {
        enabled: Boolean(raw?.enabled),
        headers
    };
}

function countActiveRules(headers) {
    if (!Array.isArray(headers)) return 0;
    return headers.filter(h => h && h.enabled && String(h.name || '').trim() !== '').length;
}

function showBanner(msg, isError) {
    const el = document.getElementById('hdrModalBanner');
    if (!el) return;
    el.textContent = msg;
    el.className = `settings-banner ${isError ? 'err' : 'ok'}`;
    el.hidden = false;
}

function hideBanner() {
    const el = document.getElementById('hdrModalBanner');
    if (el) el.hidden = true;
}

function hidePreview() {
    const out = document.getElementById('hdrPreviewOutput');
    if (out) {
        out.hidden = true;
        out.textContent = '';
    }
}

async function safeJson(res) {
    try {
        return await res.json();
    } catch {
        return {};
    }
}
