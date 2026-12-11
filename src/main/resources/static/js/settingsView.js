import { apiGet, apiPost, apiDelete } from './api.js';
import {
    initSettingsHeadersControls,
    syncOrgHeadersFromSettings
} from './headersModal.js';
import {
    getSettingsUriTuningPayload,
    initSettingsUriControls,
    setSettingsUriTuningFields
} from './uriModal.js';

const STANDARD_PAYLOAD_OPTIONS = new Set(['512', '1024', '2048', '4096', '8192', '16384', '65536']);
const DEFAULT_STEPPED_STEPS = '1, 5, 10, 20, 50, 100, 250, 500';
const DEFAULT_STEPPED_STEP_COUNT = 8;
const DEFAULT_STEPPED_WARMUP_SEC = 5;
const DEFAULT_STEPPED_DURATION_SEC = 30;

let currentSettings = {
    authProfiles: [],
    brokerProfiles: [],
    xmlEnvelopeConfig: null,
    customHeadersConfig: null
};
let currentTestSets = [];
let onSettingsUpdated = null;

export async function initSettingsView(onUpdateCallback) {
    onSettingsUpdated = onUpdateCallback;
    initSettingsUriControls();
    initSettingsHeadersControls();
    normalizeStaticTestSetControls();
    bindFormEvents();
    resetTestSetForm();
    await refreshAll();
}

function normalizeStaticTestSetControls() {
    const basisBtn = document.getElementById('btnLoadBasisSweep');
    if (basisBtn) {
        basisBtn.textContent = 'Load Default Stepped (1..500)';
        basisBtn.title = 'Prefill form with the standard 8-step Stepped Benchmark (30s/step)';
    }

    // Hide the second legacy preset button so there is one clean Stepped Benchmark default
    const fullBtn = document.getElementById('btnLoadFullSweep');
    if (fullBtn) {
        fullBtn.hidden = true;
        fullBtn.style.display = 'none';
    }

    const tsSweepOpt = document.querySelector('#tsMode option[value="sweep"]');
    if (tsSweepOpt) {
        tsSweepOpt.textContent = 'Stepped Benchmark';
    }
    const mainSweepOpt = document.querySelector('#stopCondition option[value="sweep"]');
    if (mainSweepOpt) {
        mainSweepOpt.textContent = 'Stepped Benchmark';
    }
}

async function refreshAll() {
    const [settingsResult, testSetsResult] = await Promise.allSettled([
        apiGet('/api/settings'),
        apiGet('/api/test-sets')
    ]);

    if (settingsResult.status === 'fulfilled' && settingsResult.value) {
        applySettingsOnly(settingsResult.value);
    } else if (settingsResult.status === 'rejected') {
        showBanner('Failed to load settings: ' + settingsResult.reason?.message, true);
    }

    if (testSetsResult.status === 'fulfilled' && Array.isArray(testSetsResult.value)) {
        currentTestSets = testSetsResult.value;
        renderTestSetList();
    } else if (testSetsResult.status === 'rejected') {
        showBanner('Failed to load Test Sets: ' + testSetsResult.reason?.message, true);
    }

    notifyBenchmarkView();
}

export async function refreshSettings() {
    try {
        const data = await apiGet('/api/settings');
        if (!data) return;
        applySettingsOnly(data);
        notifyBenchmarkView();
    } catch (err) {
        showBanner('Failed to load settings: ' + err.message, true);
    }
}

export async function refreshTestSets() {
    try {
        const list = await apiGet('/api/test-sets');
        if (!Array.isArray(list)) return;
        currentTestSets = list;
        renderTestSetList();
        notifyBenchmarkView();
    } catch (err) {
        showBanner('Failed to load Test Sets: ' + err.message, true);
    }
}

function bindFormEvents() {
    document.getElementById('authForm')?.addEventListener('submit', saveAuthForm);
    document.getElementById('btnResetAuthForm')?.addEventListener('click', resetAuthForm);

    document.getElementById('brokerForm')?.addEventListener('submit', saveBrokerForm);
    document.getElementById('btnResetBrokerForm')?.addEventListener('click', resetBrokerForm);
    document.getElementById('cfgBrokerType')?.addEventListener('change', () => updateCfgBrokerFields(false));

    document.getElementById('testSetForm')?.addEventListener('submit', saveTestSetForm);
    document.getElementById('btnResetTestSetForm')?.addEventListener('click', resetTestSetForm);
    document.getElementById('tsMode')?.addEventListener('change', () => {
        toggleTestSetModeFields();
        updateTestSetDurationSummary();
    });
    document.getElementById('tsPayloadPreset')?.addEventListener('change', toggleTestSetPayloadFields);
    document.getElementById('tsSweepSteps')?.addEventListener('input', updateTestSetDurationSummary);
    document.getElementById('tsWarmupSec')?.addEventListener('input', updateTestSetDurationSummary);
    document.getElementById('tsStepDurationSec')?.addEventListener('input', updateTestSetDurationSummary);
    document.getElementById('tsSingleDurationSec')?.addEventListener('input', updateTestSetDurationSummary);

    const loadDefaultSteppedDraft = () => {
        prefillTestSetFromDraft({
            name: 'Stepped Benchmark (4 KB)',
            mode: 'sweep',
            sweepSteps: DEFAULT_STEPPED_STEPS,
            warmupSec: DEFAULT_STEPPED_WARMUP_SEC,
            durationSec: DEFAULT_STEPPED_DURATION_SEC,
            payloadSize: 4096,
            role: 'KEEP',
            persistent: true,
            txEnabled: false,
            purgeQueues: false
        }, 'New Stepped Benchmark Set');
    };

    document.getElementById('btnLoadBasisSweep')?.addEventListener('click', loadDefaultSteppedDraft);
    document.getElementById('btnLoadFullSweep')?.addEventListener('click', loadDefaultSteppedDraft);

    document.getElementById('btnExportTestSets')?.addEventListener('click', () => {
        window.location.href = '/api/test-sets/export';
    });

    document.getElementById('btnImportTestSets')?.addEventListener('click', () => {
        document.getElementById('tsImportFileInput')?.click();
    });

    document.getElementById('tsImportFileInput')?.addEventListener('change', handleTestSetFileImport);
}

export function prefillTestSetFromDraft(draft, heading = 'Save Current Workload as Test Set') {
    loadTestSetIntoForm({ ...draft, id: '' }, heading);
    document.getElementById('testSetsCard')?.scrollIntoView({ behavior: 'smooth', block: 'start' });
    const nameInput = document.getElementById('tsName');
    if (nameInput) {
        nameInput.focus();
        nameInput.select();
    }
}

function applySettingsOnly(data) {
    currentSettings = {
        authProfiles: Array.isArray(data.authProfiles) ? data.authProfiles : [],
        brokerProfiles: Array.isArray(data.brokerProfiles) ? data.brokerProfiles : [],
        xmlEnvelopeConfig: data.xmlEnvelopeConfig || currentSettings.xmlEnvelopeConfig || null,
        customHeadersConfig: data.customHeadersConfig || currentSettings.customHeadersConfig || null
    };
    renderAuthList();
    renderAuthSelectInBrokerForm();
    renderBrokerList();
    if (currentSettings.customHeadersConfig) {
        syncOrgHeadersFromSettings(currentSettings.customHeadersConfig);
    }
}

function applySettingsState(data) {
    applySettingsOnly(data);
    notifyBenchmarkView();
}

function notifyBenchmarkView(selectedTestSetId = null) {
    if (typeof onSettingsUpdated === 'function') {
        onSettingsUpdated({
            ...currentSettings,
            testSets: currentTestSets,
            selectedTestSetId
        });
    }
}

function showBanner(message, isError = false) {
    const el = document.getElementById('settingsStatus');
    if (!el) return;
    el.textContent = message;
    el.className = 'settings-banner ' + (isError ? 'err' : 'ok');
    el.hidden = false;
    setTimeout(() => { el.hidden = true; }, 4000);
}

function renderAuthList() {
    const container = document.getElementById('authProfilesList');
    if (!container) return;
    container.replaceChildren();

    if (currentSettings.authProfiles.length === 0) {
        const empty = document.createElement('div');
        empty.className = 'empty-hint';
        empty.textContent = 'No Auth Profiles saved yet.';
        container.appendChild(empty);
        return;
    }

    currentSettings.authProfiles.forEach(auth => {
        const item = document.createElement('div');
        item.className = 'profile-item';

        const meta = document.createElement('div');
        meta.className = 'profile-meta';

        const title = document.createElement('div');
        title.className = 'profile-title';
        title.textContent = auth.name;

        const sub = document.createElement('div');
        sub.className = 'profile-sub';
        sub.textContent = `User: ${auth.username} • ${auth.hasPassword ? 'Password encrypted' : 'No password'}`;

        meta.append(title, sub);

        const actions = document.createElement('div');
        actions.className = 'profile-actions';

        const editBtn = createTextButton('Edit', false, () => loadAuthIntoForm(auth));
        const delBtn = createTextButton('Delete', true, () => removeAuthProfile(auth));
        actions.append(editBtn, delBtn);

        item.append(meta, actions);
        container.appendChild(item);
    });
}

function renderAuthSelectInBrokerForm() {
    const select = document.getElementById('cfgAuthProfile');
    if (!select) return;
    const previous = select.value;
    select.replaceChildren();

    const manualOpt = document.createElement('option');
    manualOpt.value = '';
    manualOpt.textContent = '-- Manual Credentials at Runtime --';
    select.appendChild(manualOpt);

    currentSettings.authProfiles.forEach(auth => {
        const opt = document.createElement('option');
        opt.value = auth.id;
        opt.textContent = `${auth.name} (${auth.username})`;
        select.appendChild(opt);
    });

    if (currentSettings.authProfiles.some(a => a.id === previous)) {
        select.value = previous;
    }
}

function renderBrokerList() {
    const container = document.getElementById('brokerProfilesList');
    if (!container) return;
    container.replaceChildren();

    if (currentSettings.brokerProfiles.length === 0) {
        const empty = document.createElement('div');
        empty.className = 'empty-hint';
        empty.textContent = 'No Broker Profiles saved yet.';
        container.appendChild(empty);
        return;
    }

    currentSettings.brokerProfiles.forEach(brk => {
        const item = document.createElement('div');
        item.className = 'profile-item';

        const meta = document.createElement('div');
        meta.className = 'profile-meta';

        const title = document.createElement('div');
        title.className = 'profile-title';
        title.textContent = `${brk.name} [${brk.protocol}]`;

        const linkedAuth = currentSettings.authProfiles.find(a => a.id === brk.authProfileId);
        const authLabel = linkedAuth ? `Auth: ${linkedAuth.name}` : 'Manual auth';
        const tuningSummary = describeUriTuning(brk.uriTuning);

        const sub = document.createElement('div');
        sub.className = 'profile-sub';
        sub.textContent = `${brk.brokerUrl} • ${authLabel} • Queue: ${brk.queuePattern}${tuningSummary}`;

        meta.append(title, sub);

        const actions = document.createElement('div');
        actions.className = 'profile-actions';

        const editBtn = createTextButton('Edit', false, () => loadBrokerIntoForm(brk));
        const cloneBtn = createTextButton('Clone', false, () => cloneBrokerIntoForm(brk));
        const delBtn = createTextButton('Delete', true, () => removeBrokerProfile(brk));
        actions.append(editBtn, cloneBtn, delBtn);

        item.append(meta, actions);
        container.appendChild(item);
    });
}

function renderTestSetList() {
    const container = document.getElementById('testSetsList');
    if (!container) return;
    container.replaceChildren();

    if (currentTestSets.length === 0) {
        const empty = document.createElement('div');
        empty.className = 'empty-hint';
        empty.textContent = 'No Test Sets in test-sets.json yet. Click "Load Default Stepped (1..500)" to create a starting set.';
        container.appendChild(empty);
        return;
    }

    currentTestSets.forEach(ts => {
        const item = document.createElement('div');
        item.className = 'profile-item';

        const meta = document.createElement('div');
        meta.className = 'profile-meta';

        const modeTag = ts.mode === 'sweep' ? 'STEPPED' : (ts.mode === 'messages' ? 'COUNT' : 'TIME');
        const title = document.createElement('div');
        title.className = 'profile-title';
        title.textContent = `${ts.name} [${modeTag}]`;

        const sizeStr = formatPayloadBytes(ts.payloadSize);
        let scheduleStr;
        if (ts.mode === 'sweep') {
            scheduleStr = `Steps: [${ts.sweepSteps}] (P/C per step, 1 queue) • ${ts.warmupSec}s warmup + ${ts.durationSec}s/step`;
        } else if (ts.mode === 'messages') {
            scheduleStr = `${Number(ts.totalMessages || 0).toLocaleString()} messages`;
        } else {
            scheduleStr = `${ts.durationSec}s duration`;
        }
        const roleTag = ts.role && ts.role !== 'KEEP' ? ` • Role: ${ts.role}` : '';
        const deliveryTag = `${ts.persistent ? 'Persistent' : 'Non-Persistent'}${ts.txEnabled ? ', TX' : ''}`;

        const sub = document.createElement('div');
        sub.className = 'profile-sub';
        sub.textContent = `${scheduleStr} • ${sizeStr} • ${deliveryTag}${roleTag}`;

        meta.append(title, sub);

        const actions = document.createElement('div');
        actions.className = 'profile-actions';

        const editBtn = createTextButton('Edit', false, () => loadTestSetIntoForm(ts, 'Edit Test Set'));
        const cloneBtn = createTextButton('Clone', false, () => cloneTestSetIntoForm(ts));
        const delBtn = createTextButton('Delete', true, () => removeTestSet(ts));
        actions.append(editBtn, cloneBtn, delBtn);

        item.append(meta, actions);
        container.appendChild(item);
    });
}

function formatPayloadBytes(bytes) {
    const n = Number(bytes) || 4096;
    if (n >= 1024 && n % 1024 === 0) return `${n / 1024} KB`;
    return `${n} B`;
}

function describeUriTuning(t) {
    if (!t || typeof t !== 'object') return '';
    const isOff = String(t.enabled).toLowerCase() === 'false';
    const ha = String(t.haEnabled).toLowerCase() === 'true';
    const extraNodes = (t.additionalNodes || '')
        .split(/[,\r\n]+/)
        .map(s => s.trim())
        .filter(Boolean).length;

    const tunedKeys = [
        'initialConnectAttempts', 'reconnectAttempts', 'retryIntervalMs',
        'retryIntervalMultiplier', 'maxRetryIntervalMs', 'clientFailureCheckPeriodMs',
        'connectionTtlMs', 'confirmationWindowSize', 'consumerWindowSize',
        'producerWindowSize', 'amqpPrefetch', 'tcpNoDelay', 'verifyHost', 'customParams'
    ];
    const hasTuning = tunedKeys.some(k => t[k] !== undefined && String(t[k]).trim() !== '')
        || (t.sendMode && t.sendMode !== 'DEFAULT')
        || String(t.asyncAcks) === 'true'
        || String(t.topologyDiscovery) === 'false'
        || String(t.randomizeNodes) === 'true';

    const tags = [];
    if (ha) {
        tags.push(extraNodes > 0 ? `HA (+${extraNodes} backup)` : 'HA');
    } else if (extraNodes > 0) {
        tags.push(`+${extraNodes} node(s)`);
    }
    if (hasTuning) {
        tags.push('URI options');
    }
    if (tags.length === 0) {
        return '';
    }
    return isOff ? ` • ${tags.join(', ')} (off)` : ` • ${tags.join(', ')}`;
}

function createTextButton(label, danger, onClick) {
    const btn = document.createElement('button');
    btn.type = 'button';
    btn.className = danger ? 'btn-icon danger' : 'btn-icon';
    btn.style.width = 'auto';
    btn.style.padding = '4px 9px';
    btn.style.fontSize = '0.76em';
    btn.textContent = label;
    btn.addEventListener('click', onClick);
    return btn;
}

function loadAuthIntoForm(auth) {
    document.getElementById('authId').value = auth.id;
    document.getElementById('authName').value = auth.name;
    document.getElementById('authUsername').value = auth.username;
    document.getElementById('authPassword').value = '';
    document.getElementById('authFormTitle').textContent = 'Edit Auth Profile';
    document.getElementById('authPasswordHint').hidden = !auth.hasPassword;
    document.getElementById('authName').focus();
}

function resetAuthForm() {
    document.getElementById('authId').value = '';
    document.getElementById('authName').value = '';
    document.getElementById('authUsername').value = '';
    document.getElementById('authPassword').value = '';
    document.getElementById('authFormTitle').textContent = 'New Auth Profile';
    document.getElementById('authPasswordHint').hidden = true;
}

async function saveAuthForm(e) {
    e.preventDefault();
    const payload = {
        id: document.getElementById('authId').value.trim(),
        name: document.getElementById('authName').value.trim(),
        username: document.getElementById('authUsername').value.trim(),
        password: document.getElementById('authPassword').value
    };

    try {
        const res = await apiPost('/api/settings/auth-profiles', payload);
        if (!res) return;
        const data = await res.json();
        if (!res.ok) {
            showBanner(data.error || 'Failed to save Auth Profile.', true);
            return;
        }
        applySettingsState(data);
        resetAuthForm();
        showBanner('Auth Profile saved and encrypted.');
    } catch (err) {
        showBanner('Error saving Auth Profile: ' + err.message, true);
    }
}

async function removeAuthProfile(auth) {
    if (!confirm(`Delete Auth Profile "${auth.name}"?`)) return;
    try {
        const res = await apiDelete(`/api/settings/auth-profiles/${encodeURIComponent(auth.id)}`);
        if (!res) return;
        const data = await res.json();
        if (!res.ok) {
            showBanner(data.error || 'Cannot delete Auth Profile.', true);
            return;
        }
        applySettingsState(data);
        resetAuthForm();
        showBanner(`Deleted Auth Profile "${auth.name}".`);
    } catch (err) {
        showBanner('Error deleting Auth Profile: ' + err.message, true);
    }
}

function updateCfgBrokerFields(preserveUrl) {
    const type = document.getElementById('cfgBrokerType').value;
    const protocolSelect = document.getElementById('cfgProtocol');
    const urlInput = document.getElementById('cfgBrokerUrl');
    const divChannel = document.getElementById('cfgDivChannel');

    protocolSelect.replaceChildren();
    const addOpt = (val, text) => {
        const o = document.createElement('option');
        o.value = val;
        o.textContent = text;
        protocolSelect.appendChild(o);
    };

    if (type === 'ARTEMIS' || type === 'REDHAT_AMQ') {
        addOpt('CORE', type === 'REDHAT_AMQ' ? 'AMQ CORE' : 'Artemis CORE');
        addOpt('AMQP', 'AMQP 1.0');
        if (!preserveUrl) urlInput.value = 'tcp://localhost:61616';
        divChannel.style.display = 'none';
    } else if (type === 'ACTIVEMQ') {
        addOpt('OPENWIRE', 'OpenWire');
        addOpt('AMQP', 'AMQP 1.0');
        if (!preserveUrl) urlInput.value = 'tcp://localhost:61616';
        divChannel.style.display = 'none';
    } else if (type === 'RABBITMQ') {
        addOpt('AMQP', 'AMQP 1.0');
        if (!preserveUrl) urlInput.value = 'amqp://localhost:5672';
        divChannel.style.display = 'none';
    } else if (type === 'IBMMQ') {
        addOpt('MQI', 'MQI (Native)');
        if (!preserveUrl) urlInput.value = 'tcp://localhost:1414';
        divChannel.style.display = 'flex';
    }
}

function loadBrokerIntoForm(brk) {
    document.getElementById('cfgBrokerId').value = brk.id;
    document.getElementById('cfgBrokerName').value = brk.name;
    document.getElementById('cfgBrokerType').value = brk.brokerType || 'ARTEMIS';
    updateCfgBrokerFields(true);
    document.getElementById('cfgProtocol').value = brk.protocol || 'CORE';
    document.getElementById('cfgBrokerUrl').value = brk.brokerUrl || 'tcp://localhost:61616';
    document.getElementById('cfgChannel').value = brk.channel || 'DEV.APP.SVRCONN';
    document.getElementById('cfgAuthProfile').value = brk.authProfileId || '';
    document.getElementById('cfgQueuePattern').value = brk.queuePattern || 'benchmark.q.{n}';
    document.getElementById('cfgReplyPattern').value = brk.replyQueuePattern || 'benchmark.q.{n}.REPLY';
    document.getElementById('cfgDefaultQueues').value = brk.defaultQueues || 2;
    setSettingsUriTuningFields(brk.uriTuning);
    document.getElementById('brokerFormTitle').textContent = 'Edit Broker Profile';
    document.getElementById('cfgBrokerName').focus();
}

function cloneBrokerIntoForm(brk) {
    loadBrokerIntoForm(brk);
    document.getElementById('cfgBrokerId').value = '';
    const nameInput = document.getElementById('cfgBrokerName');
    nameInput.value = `${brk.name} (Copy)`;
    document.getElementById('brokerFormTitle').textContent = 'Clone Broker Profile';
    nameInput.focus();
    nameInput.select();
}

function resetBrokerForm() {
    document.getElementById('cfgBrokerId').value = '';
    document.getElementById('cfgBrokerName').value = '';
    document.getElementById('cfgBrokerType').value = 'ARTEMIS';
    updateCfgBrokerFields(false);
    document.getElementById('cfgAuthProfile').value = '';
    document.getElementById('cfgQueuePattern').value = 'benchmark.q.{n}';
    document.getElementById('cfgReplyPattern').value = 'benchmark.q.{n}.REPLY';
    document.getElementById('cfgDefaultQueues').value = 2;
    setSettingsUriTuningFields(null);
    document.getElementById('brokerFormTitle').textContent = 'New Broker Profile';
}

async function saveBrokerForm(e) {
    e.preventDefault();
    const payload = {
        id: document.getElementById('cfgBrokerId').value.trim(),
        name: document.getElementById('cfgBrokerName').value.trim(),
        brokerType: document.getElementById('cfgBrokerType').value,
        protocol: document.getElementById('cfgProtocol').value,
        brokerUrl: document.getElementById('cfgBrokerUrl').value.trim(),
        channel: document.getElementById('cfgChannel').value.trim(),
        authProfileId: document.getElementById('cfgAuthProfile').value,
        queuePattern: document.getElementById('cfgQueuePattern').value.trim(),
        replyQueuePattern: document.getElementById('cfgReplyPattern').value.trim(),
        defaultQueues: Number(document.getElementById('cfgDefaultQueues').value) || 2,
        uriTuning: getSettingsUriTuningPayload()
    };

    try {
        const res = await apiPost('/api/settings/broker-profiles', payload);
        if (!res) return;
        const data = await res.json();
        if (!res.ok) {
            showBanner(data.error || 'Failed to save Broker Profile.', true);
            return;
        }
        applySettingsState(data);
        resetBrokerForm();
        showBanner('Broker Profile saved.');
    } catch (err) {
        showBanner('Error saving Broker Profile: ' + err.message, true);
    }
}

async function removeBrokerProfile(brk) {
    if (!confirm(`Delete Broker Profile "${brk.name}"?`)) return;
    try {
        const res = await apiDelete(`/api/settings/broker-profiles/${encodeURIComponent(brk.id)}`);
        if (!res) return;
        const data = await res.json();
        applySettingsState(data);
        resetBrokerForm();
        showBanner(`Deleted Broker Profile "${brk.name}".`);
    } catch (err) {
        showBanner('Error deleting Broker Profile: ' + err.message, true);
    }
}

function toggleTestSetModeFields() {
    const mode = document.getElementById('tsMode')?.value || 'sweep';
    const setDisplay = (id, show) => {
        const el = document.getElementById(id);
        if (el) el.style.display = show ? 'flex' : 'none';
    };
    setDisplay('tsRowSteps', mode === 'sweep');
    setDisplay('tsRowSweepTiming', mode === 'sweep');
    setDisplay('tsRowSingleDuration', mode === 'time');
    setDisplay('tsRowMessages', mode === 'messages');
}

function toggleTestSetPayloadFields() {
    const isCustom = document.getElementById('tsPayloadPreset')?.value === 'custom';
    const row = document.getElementById('tsRowCustomPayload');
    if (row) row.style.display = isCustom ? 'flex' : 'none';
}

function updateTestSetDurationSummary() {
    const el = document.getElementById('tsDurationSummary');
    if (!el) return;
    const mode = document.getElementById('tsMode')?.value || 'sweep';

    if (mode === 'messages') {
        el.textContent = 'Runs until target message count is completed.';
        return;
    }
    if (mode === 'time') {
        const sec = Math.max(1, Number.parseInt(document.getElementById('tsSingleDurationSec')?.value || '60', 10) || 60);
        el.textContent = `Planned duration: ${formatDurationSec(sec)}.`;
        return;
    }

    const rawSteps = document.getElementById('tsSweepSteps')?.value || '';
    const unique = new Set(
        rawSteps.split(/[,;\s]+/)
            .map(s => Number.parseInt(s.trim(), 10))
            .filter(n => !Number.isNaN(n) && n >= 1 && n <= 1000)
    );
    const stepCount = unique.size > 0 ? Math.min(unique.size, 15) : DEFAULT_STEPPED_STEP_COUNT;

    const rawWarmup = Number.parseInt(document.getElementById('tsWarmupSec')?.value, 10);
    const warmup = Number.isFinite(rawWarmup) && rawWarmup >= 0 ? rawWarmup : DEFAULT_STEPPED_WARMUP_SEC;

    const rawMeasure = Number.parseInt(document.getElementById('tsStepDurationSec')?.value, 10);
    const measure = Number.isFinite(rawMeasure) && rawMeasure >= 5 ? rawMeasure : DEFAULT_STEPPED_DURATION_SEC;

    const total = stepCount * (warmup + measure);
    el.textContent = `Planned Stepped Benchmark: ${stepCount} step(s) × (${warmup}s + ${measure}s) = ${formatDurationSec(total)} total (1 queue, symmetric P/C).`;
}

function formatDurationSec(totalSec) {
    const mins = Math.floor(totalSec / 60);
    const secs = totalSec % 60;
    return mins > 0 ? `${mins}m ${secs}s` : `${secs}s`;
}

function loadTestSetIntoForm(ts, heading = 'Edit Test Set') {
    const mode = ts.mode || 'sweep';
    document.getElementById('tsId').value = ts.id || '';
    document.getElementById('tsName').value = ts.name || '';
    document.getElementById('tsMode').value = mode;
    document.getElementById('tsSweepSteps').value = ts.sweepSteps || DEFAULT_STEPPED_STEPS;
    document.getElementById('tsWarmupSec').value = ts.warmupSec ?? DEFAULT_STEPPED_WARMUP_SEC;
    document.getElementById('tsStepDurationSec').value = mode === 'sweep'
        ? (ts.durationSec ?? DEFAULT_STEPPED_DURATION_SEC)
        : DEFAULT_STEPPED_DURATION_SEC;
    document.getElementById('tsSingleDurationSec').value = mode === 'time'
        ? (ts.durationSec ?? 60)
        : 60;
    document.getElementById('tsTotalMessages').value = ts.totalMessages ?? 500000;

    const sizeStr = String(ts.payloadSize || 4096);
    const presetSelect = document.getElementById('tsPayloadPreset');
    if (STANDARD_PAYLOAD_OPTIONS.has(sizeStr)) {
        presetSelect.value = sizeStr;
    } else {
        presetSelect.value = 'custom';
        document.getElementById('tsCustomPayloadSize').value = sizeStr;
    }

    document.getElementById('tsRole').value = ts.role || 'KEEP';
    document.getElementById('tsPersistent').value = String(ts.persistent !== false);
    document.getElementById('tsTxEnabled').value = String(Boolean(ts.txEnabled));
    document.getElementById('tsPurgeQueues').value = String(Boolean(ts.purgeQueues));

    document.getElementById('tsFormTitle').textContent = heading;
    toggleTestSetModeFields();
    toggleTestSetPayloadFields();
    updateTestSetDurationSummary();
    document.getElementById('tsName').focus();
}

function cloneTestSetIntoForm(ts) {
    loadTestSetIntoForm(ts, 'Clone Test Set');
    document.getElementById('tsId').value = '';
    const nameInput = document.getElementById('tsName');
    nameInput.value = `${ts.name} (Copy)`;
    nameInput.focus();
    nameInput.select();
}

function resetTestSetForm() {
    document.getElementById('tsId').value = '';
    document.getElementById('tsName').value = '';
    document.getElementById('tsMode').value = 'sweep';
    document.getElementById('tsSweepSteps').value = DEFAULT_STEPPED_STEPS;
    document.getElementById('tsWarmupSec').value = DEFAULT_STEPPED_WARMUP_SEC;
    document.getElementById('tsStepDurationSec').value = DEFAULT_STEPPED_DURATION_SEC;
    document.getElementById('tsSingleDurationSec').value = 60;
    document.getElementById('tsTotalMessages').value = 500000;
    document.getElementById('tsPayloadPreset').value = '4096';
    document.getElementById('tsCustomPayloadSize').value = 10240;
    document.getElementById('tsRole').value = 'KEEP';
    document.getElementById('tsPersistent').value = 'true';
    document.getElementById('tsTxEnabled').value = 'false';
    document.getElementById('tsPurgeQueues').value = 'false';
    document.getElementById('tsFormTitle').textContent = 'New Test Set';
    toggleTestSetModeFields();
    toggleTestSetPayloadFields();
    updateTestSetDurationSummary();
}

async function saveTestSetForm(e) {
    e.preventDefault();
    const mode = document.getElementById('tsMode').value;
    const presetSize = document.getElementById('tsPayloadPreset').value;
    const finalPayloadSize = presetSize === 'custom'
        ? Number(document.getElementById('tsCustomPayloadSize').value) || 4096
        : Number(presetSize) || 4096;

    const durationSec = mode === 'sweep'
        ? Number(document.getElementById('tsStepDurationSec').value) || DEFAULT_STEPPED_DURATION_SEC
        : Number(document.getElementById('tsSingleDurationSec').value) || 60;

    const parsedWarmup = Number.parseInt(document.getElementById('tsWarmupSec').value, 10);
    const warmupSec = Number.isFinite(parsedWarmup) && parsedWarmup >= 0
        ? parsedWarmup
        : DEFAULT_STEPPED_WARMUP_SEC;

    const payload = {
        id: document.getElementById('tsId').value.trim(),
        name: document.getElementById('tsName').value.trim(),
        mode,
        sweepSteps: document.getElementById('tsSweepSteps').value.trim() || DEFAULT_STEPPED_STEPS,
        warmupSec,
        durationSec,
        totalMessages: Number(document.getElementById('tsTotalMessages').value) || 500000,
        payloadSize: finalPayloadSize,
        role: document.getElementById('tsRole').value,
        persistent: document.getElementById('tsPersistent').value === 'true',
        txEnabled: document.getElementById('tsTxEnabled').value === 'true',
        purgeQueues: document.getElementById('tsPurgeQueues').value === 'true'
    };

    try {
        const res = await apiPost('/api/test-sets', payload);
        if (!res) return;
        const data = await res.json();
        if (!res.ok) {
            showBanner(data.error || 'Failed to save Test Set.', true);
            return;
        }
        currentTestSets = Array.isArray(data.testSets) ? data.testSets : currentTestSets;
        renderTestSetList();
        notifyBenchmarkView(data.saved?.id || null);
        resetTestSetForm();
        showBanner('Test Set saved to test-sets.json.');
    } catch (err) {
        showBanner('Error saving Test Set: ' + err.message, true);
    }
}

async function removeTestSet(ts) {
    if (!confirm(`Delete Test Set "${ts.name}"?`)) return;
    try {
        const res = await apiDelete(`/api/test-sets/${encodeURIComponent(ts.id)}`);
        if (!res) return;
        const data = await res.json();
        currentTestSets = Array.isArray(data.testSets) ? data.testSets : currentTestSets;
        renderTestSetList();
        notifyBenchmarkView();
        resetTestSetForm();
        showBanner(`Deleted Test Set "${ts.name}".`);
    } catch (err) {
        showBanner('Error deleting Test Set: ' + err.message, true);
    }
}

async function handleTestSetFileImport(e) {
    const file = e.target.files?.[0];
    if (!file) return;
    try {
        const rawText = await file.text();
        const parsed = JSON.parse(rawText);
        const res = await apiPost('/api/test-sets/import', parsed);
        if (!res) return;
        const data = await res.json();
        if (!res.ok) {
            showBanner(data.error || 'Failed to import Test Sets.', true);
            return;
        }
        currentTestSets = Array.isArray(data.testSets) ? data.testSets : currentTestSets;
        renderTestSetList();
        notifyBenchmarkView();
        showBanner(`Imported ${data.importedCount || 0} Test Set(s) into test-sets.json.`);
    } catch (err) {
        showBanner('Invalid test-sets.json file: ' + err.message, true);
    } finally {
        e.target.value = '';
    }
}
