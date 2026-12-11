import { apiGet, apiPost } from './api.js';
import { initEnvelopeModal, isEnvelopeEnabledForRun, syncEnvelopeState } from './envelopeModal.js';
import {
    getRuntimeHeadersPayload,
    initHeadersModal,
    isHeadersEnabledForRun,
    syncOrgHeadersFromSettings
} from './headersModal.js';
import { applyProfileUriTuning, getUriTuningConfig, initUriModal, refreshUriPreview } from './uriModal.js';

const STANDARD_PAYLOAD_VALUES = new Set(['512', '1024', '2048', '4096', '8192', '16384', '65536']);
const DEFAULT_STEPPED_STEPS = '1, 5, 10, 20, 50, 100, 250, 500';
const DEFAULT_STEPPED_WARMUP_SEC = 5;
const DEFAULT_STEPPED_MEASURE_SEC = 30;

const STEPPED_MANAGED_IDS = ['maxConnections', 'producerThreads', 'consumerThreads'];
const STEPPED_TOOLTIP = 'Managed automatically by Stepped Benchmark (symmetric P/C threads per step, up to 100 connections/side)';

let pollInterval = null;
let profilesState = { authProfiles: [], brokerProfiles: [], testSets: [] };
let hasRunOnce = false;
let isEngineBusy = false;
let latestCompletedRunId = null;
let applyingTestSet = false;
let callbacks = {};

export function initBenchmarkView(navCallbacks = {}) {
    callbacks = navCallbacks;
    bindEvents();
    initEnvelopeModal(getEnvelopePreviewContext);
    initHeadersModal(getEnvelopePreviewContext);
    initUriModal();
    toggleRole();
    toggleCondition();
    togglePayload();
    toggleAuthFields();
    fetchStats(true);
}

export function syncBenchmarkProfiles(settings) {
    profilesState = settings || { authProfiles: [], brokerProfiles: [], testSets: [] };
    if (profilesState.xmlEnvelopeConfig) {
        syncEnvelopeState(profilesState.xmlEnvelopeConfig);
    }
    if (profilesState.customHeadersConfig) {
        syncOrgHeadersFromSettings(profilesState.customHeadersConfig);
    }

    const targetSelect = document.getElementById('savedTargets');
    let activeBrokerId = '';
    if (targetSelect) {
        const prevBroker = targetSelect.value;
        targetSelect.replaceChildren();

        const customOpt = document.createElement('option');
        customOpt.value = '';
        customOpt.textContent = '-- Ad-hoc / Custom --';
        targetSelect.appendChild(customOpt);

        (profilesState.brokerProfiles || []).forEach(brk => {
            const opt = document.createElement('option');
            opt.value = brk.id;
            opt.textContent = `${brk.name} (${brk.brokerUrl})`;
            targetSelect.appendChild(opt);
        });

        if (prevBroker && (profilesState.brokerProfiles || []).some(b => b.id === prevBroker)) {
            targetSelect.value = prevBroker;
            activeBrokerId = prevBroker;
        }
    }

    const testSetSelect = document.getElementById('savedTestSets');
    if (testSetSelect) {
        const preferredSet = settings?.selectedTestSetId || testSetSelect.value;
        testSetSelect.replaceChildren();

        const manualSetOpt = document.createElement('option');
        manualSetOpt.value = '';
        manualSetOpt.textContent = '-- Ad-hoc / Custom --';
        testSetSelect.appendChild(manualSetOpt);

        (profilesState.testSets || []).forEach(ts => {
            const opt = document.createElement('option');
            opt.value = ts.id;
            opt.textContent = ts.name;
            testSetSelect.appendChild(opt);
        });

        if (preferredSet && (profilesState.testSets || []).some(t => t.id === preferredSet)) {
            testSetSelect.value = preferredSet;
            applyTestSet(preferredSet);
        } else {
            syncArchitectureFieldsForMode();
        }
    }

    const authSelect = document.getElementById('authProfileSelect');
    if (authSelect) {
        const prevAuth = authSelect.value;
        authSelect.replaceChildren();

        const manualOpt = document.createElement('option');
        manualOpt.value = '';
        manualOpt.textContent = '-- Manual Credentials --';
        authSelect.appendChild(manualOpt);

        (profilesState.authProfiles || []).forEach(auth => {
            const opt = document.createElement('option');
            opt.value = auth.id;
            opt.textContent = `${auth.name} (${auth.username})`;
            authSelect.appendChild(opt);
        });

        if ((profilesState.authProfiles || []).some(a => a.id === prevAuth)) {
            authSelect.value = prevAuth;
        }
        toggleAuthFields();
    }

    if (activeBrokerId) {
        applyBrokerProfile(activeBrokerId);
    }
}

function getEnvelopePreviewContext() {
    const selectedPayload = document.getElementById('payloadSize')?.value || '4096';
    const rawSize = selectedPayload === 'custom'
        ? document.getElementById('customPayloadSize')?.value
        : selectedPayload;
    const rawPattern = (document.getElementById('queuePattern')?.value || 'benchmark.q.{n}').trim();
    const destination = rawPattern.includes('{n}') ? rawPattern.replace('{n}', '1') : rawPattern;
    return {
        payloadSize: Number.parseInt(rawSize, 10) || 4096,
        destination: destination || 'benchmark.q.1'
    };
}

function bindEvents() {
    const on = (id, event, handler) => {
        const el = document.getElementById(id);
        if (el) el.addEventListener(event, handler);
    };

    on('savedTargets', 'change', e => applyBrokerProfile(e.target.value));
    on('savedTestSets', 'change', e => applyTestSet(e.target.value));
    on('authProfileSelect', 'change', toggleAuthFields);
    on('brokerType', 'change', () => {
        updateBrokerFields(false);
        refreshUriPreview();
    });
    on('brokerUrl', 'input', refreshUriPreview);
    on('protocol', 'change', refreshUriPreview);
    on('role', 'change', () => {
        toggleRole();
        syncArchitectureFieldsForMode();
    });
    on('stopCondition', 'change', () => {
        markTestSetCustomIfUserEdited();
        toggleCondition();
    });
    on('payloadSize', 'change', () => {
        markTestSetCustomIfUserEdited();
        togglePayload();
    });

    ['totalMessages', 'duration', 'sweepSteps', 'sweepWarmupSec',
     'sweepMeasureSec', 'customPayloadSize', 'persistent', 'txEnabled', 'purgeQueues'].forEach(id => {
        on(id, 'input', markTestSetCustomIfUserEdited);
        on(id, 'change', markTestSetCustomIfUserEdited);
    });

    on('btnOpenSettings', 'click', () => {
        if (typeof callbacks.onOpenSettings === 'function') callbacks.onOpenSettings();
    });

    on('btnSaveCurrentAsTestSet', 'click', () => {
        if (typeof callbacks.onSaveAsTestSet === 'function') {
            callbacks.onSaveAsTestSet(captureCurrentWorkloadAsTestSetDraft());
        }
    });

    on('btnViewLatestReport', 'click', () => {
        if (latestCompletedRunId && typeof callbacks.onOpenReport === 'function') {
            callbacks.onOpenReport(latestCompletedRunId);
        }
    });

    on('startBtn', 'click', startBenchmark);
    on('stopBtn', 'click', stopBenchmark);
}

function markTestSetCustomIfUserEdited() {
    if (applyingTestSet) return;
    const select = document.getElementById('savedTestSets');
    if (select && select.value) {
        select.value = '';
    }
}

function applyTestSet(testSetId) {
    if (!testSetId) {
        syncArchitectureFieldsForMode();
        return;
    }
    const ts = (profilesState.testSets || []).find(t => t.id === testSetId);
    if (!ts) return;

    applyingTestSet = true;
    try {
        if (ts.role && ts.role !== 'KEEP') {
            document.getElementById('role').value = ts.role;
            toggleRole();
        }

        const mode = ts.mode || 'sweep';
        document.getElementById('stopCondition').value = mode;

        if (ts.sweepSteps) {
            document.getElementById('sweepSteps').value = ts.sweepSteps;
        }
        if (ts.warmupSec !== undefined) {
            document.getElementById('sweepWarmupSec').value = ts.warmupSec;
        }
        if (ts.durationSec !== undefined) {
            if (mode === 'sweep') {
                document.getElementById('sweepMeasureSec').value = ts.durationSec;
            } else {
                document.getElementById('duration').value = ts.durationSec;
            }
        }
        if (ts.totalMessages !== undefined) {
            document.getElementById('totalMessages').value = ts.totalMessages;
        }

        const sizeStr = String(ts.payloadSize || 4096);
        const payloadSelect = document.getElementById('payloadSize');
        if (STANDARD_PAYLOAD_VALUES.has(sizeStr)) {
            payloadSelect.value = sizeStr;
        } else {
            payloadSelect.value = 'custom';
            document.getElementById('customPayloadSize').value = sizeStr;
        }

        document.getElementById('persistent').value = String(ts.persistent !== false);
        document.getElementById('txEnabled').value = String(Boolean(ts.txEnabled));
        document.getElementById('purgeQueues').value = String(Boolean(ts.purgeQueues));

        toggleCondition();
        togglePayload();
    } finally {
        applyingTestSet = false;
    }
}

function captureCurrentWorkloadAsTestSetDraft() {
    const mode = document.getElementById('stopCondition').value;
    const selectedPayload = document.getElementById('payloadSize').value;
    const payloadSize = selectedPayload === 'custom'
        ? Number(document.getElementById('customPayloadSize').value) || 4096
        : Number(selectedPayload) || 4096;

    const sizeLabel = payloadSize >= 1024 && payloadSize % 1024 === 0
        ? `${payloadSize / 1024} KB`
        : `${payloadSize} B`;
    const steps = document.getElementById('sweepSteps')?.value.trim() || DEFAULT_STEPPED_STEPS;
    const suggestedName = mode === 'sweep'
        ? `Stepped [${steps}] (${sizeLabel})`
        : `Single Run (${sizeLabel})`;

    const parsedWarmup = Number.parseInt(document.getElementById('sweepWarmupSec')?.value, 10);
    const warmupSec = Number.isFinite(parsedWarmup) && parsedWarmup >= 0
        ? parsedWarmup
        : DEFAULT_STEPPED_WARMUP_SEC;

    return {
        name: suggestedName,
        mode,
        sweepSteps: steps,
        warmupSec,
        durationSec: mode === 'sweep'
            ? Number(document.getElementById('sweepMeasureSec')?.value) || DEFAULT_STEPPED_MEASURE_SEC
            : Number(document.getElementById('duration')?.value) || 60,
        totalMessages: Number(document.getElementById('totalMessages')?.value) || 500000,
        payloadSize,
        role: document.getElementById('role').value || 'KEEP',
        persistent: document.getElementById('persistent').value === 'true',
        txEnabled: document.getElementById('txEnabled').value === 'true',
        purgeQueues: document.getElementById('purgeQueues').value === 'true'
    };
}

function applyBrokerProfile(profileId) {
    if (!profileId) {
        applyProfileUriTuning(null);
        return;
    }
    const brk = (profilesState.brokerProfiles || []).find(b => b.id === profileId);
    if (!brk) return;

    const brokerSelect = document.getElementById('brokerType');
    const targetType = brk.brokerType || 'ARTEMIS';
    const matchingOption = brokerSelect.querySelector(`option[value="${targetType}"]`);
    brokerSelect.value = (matchingOption && !matchingOption.disabled) ? targetType : 'ARTEMIS';

    updateBrokerFields(true);
    if (targetType === 'REDHAT_AMQ') {
        const badge = document.getElementById('brokerBadge');
        if (badge) badge.textContent = 'RED HAT AMQ';
    }

    document.getElementById('brokerUrl').value = brk.brokerUrl || 'tcp://localhost:61616';
    document.getElementById('protocol').value = brk.protocol || 'CORE';
    if (brk.channel) document.getElementById('channel').value = brk.channel;

    if (brk.queuePattern) document.getElementById('queuePattern').value = brk.queuePattern;
    if (brk.replyQueuePattern) document.getElementById('replyQueuePattern').value = brk.replyQueuePattern;
    if (brk.defaultQueues) document.getElementById('queues').value = brk.defaultQueues;

    const authSelect = document.getElementById('authProfileSelect');
    if (authSelect) {
        const exists = (profilesState.authProfiles || []).some(a => a.id === brk.authProfileId);
        authSelect.value = exists ? brk.authProfileId : '';
        toggleAuthFields();
    }

    applyProfileUriTuning(brk.uriTuning);
}

function resolveBrokerProfileName(brokerProfileId, brokerType, brokerUrl) {
    if (brokerProfileId) {
        const found = (profilesState.brokerProfiles || []).find(b => b.id === brokerProfileId);
        if (found && found.name) {
            return found.name;
        }
    }
    const typeLabels = {
        ARTEMIS: 'Artemis',
        REDHAT_AMQ: 'Red Hat AMQ',
        ACTIVEMQ: 'ActiveMQ',
        RABBITMQ: 'RabbitMQ',
        IBMMQ: 'IBM MQ'
    };
    const typeName = typeLabels[brokerType] || brokerType || 'Broker';
    const cleanHost = String(brokerUrl || '')
        .replace(/^\(+|\)+$/g, '')
        .split(',')[0]
        .replace(/^[a-zA-Z0-9+.-]+:\/\//, '')
        .split(/[/?#)]/)[0]
        .trim();
    return cleanHost ? `Custom ${typeName} (${cleanHost})` : `Custom ${typeName}`;
}

function toggleAuthFields() {
    const usingProfile = Boolean(document.getElementById('authProfileSelect')?.value);
    const divUser = document.getElementById('divManualUser');
    const divPass = document.getElementById('divManualPass');
    if (divUser) divUser.style.display = usingProfile ? 'none' : 'flex';
    if (divPass) divPass.style.display = usingProfile ? 'none' : 'flex';
}

function updateBrokerFields(preserveUrl = false) {
    const type = document.getElementById('brokerType').value;
    const protocolSelect = document.getElementById('protocol');
    const brokerUrl = document.getElementById('brokerUrl');
    const divChannel = document.getElementById('divChannel');
    const brokerBadge = document.getElementById('brokerBadge');

    protocolSelect.replaceChildren();
    brokerBadge.textContent = type === 'REDHAT_AMQ' ? 'RED HAT AMQ' : type;

    const addOpt = (val, text) => {
        const o = document.createElement('option');
        o.value = val;
        o.textContent = text;
        protocolSelect.appendChild(o);
    };

    if (type === 'ARTEMIS' || type === 'REDHAT_AMQ') {
        addOpt('CORE', type === 'REDHAT_AMQ' ? 'AMQ CORE' : 'Artemis CORE');
        addOpt('AMQP', 'AMQP 1.0');
        if (!preserveUrl) brokerUrl.value = 'tcp://localhost:61616';
        divChannel.style.display = 'none';
    } else if (type === 'ACTIVEMQ') {
        addOpt('OPENWIRE', 'OpenWire');
        addOpt('AMQP', 'AMQP 1.0');
        if (!preserveUrl) brokerUrl.value = 'tcp://localhost:61616';
        divChannel.style.display = 'none';
    } else if (type === 'RABBITMQ') {
        addOpt('AMQP', 'AMQP 1.0');
        if (!preserveUrl) brokerUrl.value = 'amqp://localhost:5672';
        divChannel.style.display = 'none';
    } else if (type === 'IBMMQ') {
        addOpt('MQI', 'MQI (Native)');
        if (!preserveUrl) brokerUrl.value = 'tcp://localhost:1414';
        divChannel.style.display = 'flex';
    }
}

function toggleRole() {
    const role = document.getElementById('role').value;
    const needsReply = role === 'REQUESTER' || role === 'RESPONDER' || role === 'BOTH';
    document.getElementById('divReplyPattern').style.display = needsReply ? 'flex' : 'none';
}

function toggleCondition() {
    const cond = document.getElementById('stopCondition').value;
    document.getElementById('divTime').style.display = cond === 'time' ? 'flex' : 'none';
    document.getElementById('divMessages').style.display = cond === 'messages' ? 'flex' : 'none';

    const stepsRow = document.getElementById('divSweepSteps');
    const timingRow = document.getElementById('divSweepTiming');
    if (stepsRow) stepsRow.style.display = cond === 'sweep' ? 'flex' : 'none';
    if (timingRow) timingRow.style.display = cond === 'sweep' ? 'flex' : 'none';

    syncArchitectureFieldsForMode();
}

function syncArchitectureFieldsForMode() {
    const stopCond = document.getElementById('stopCondition')?.value || 'time';
    const role = (document.getElementById('role')?.value || 'BOTH').toUpperCase();
    const isStepped = stopCond === 'sweep';

    STEPPED_MANAGED_IDS.forEach(id => {
        const input = document.getElementById(id);
        if (!input) return;
        const row = input.closest('.form-row');

        if (isStepped) {
            input.disabled = true;
            input.title = STEPPED_TOOLTIP;
            if (row) {
                row.classList.add('managed-by-stepped');
                row.title = STEPPED_TOOLTIP;
            }
            return;
        }

        const unusedByRole = (id === 'producerThreads' && (role === 'RECEIVER' || role === 'RESPONDER'))
            || (id === 'consumerThreads' && role === 'SENDER');

        input.disabled = isEngineBusy || unusedByRole;

        if (unusedByRole) {
            const roleNote = id === 'producerThreads'
                ? 'Not used for consumer-only roles'
                : 'Not used for producer-only SENDER role';
            input.title = roleNote;
            if (row) {
                row.classList.add('managed-by-stepped');
                row.title = roleNote;
            }
        } else {
            input.removeAttribute('title');
            if (row) {
                row.classList.remove('managed-by-stepped');
                row.removeAttribute('title');
            }
        }
    });
}

function togglePayload() {
    const isCustom = document.getElementById('payloadSize').value === 'custom';
    document.getElementById('divCustomPayload').style.display = isCustom ? 'flex' : 'none';
}

function startPolling() {
    if (!pollInterval) {
        pollInterval = setInterval(() => fetchStats(false), 1000);
    }
}

function stopPolling() {
    if (pollInterval) {
        clearInterval(pollInterval);
        pollInterval = null;
    }
}

function setControlsRunning(active, stopping) {
    isEngineBusy = Boolean(active || stopping);
    const startBtn = document.getElementById('startBtn');
    const stopBtn = document.getElementById('stopBtn');
    const stopBtnLabel = document.getElementById('stopBtnLabel');
    if (isEngineBusy) {
        startBtn.style.display = 'none';
        stopBtn.style.display = 'flex';
        stopBtn.disabled = Boolean(stopping);
        stopBtnLabel.textContent = stopping ? 'Stopping Benchmark...' : 'Stop Benchmark';
    } else {
        startBtn.style.display = 'flex';
        stopBtn.style.display = 'none';
        stopBtn.disabled = false;
        stopBtnLabel.textContent = 'Stop Benchmark';
    }
    syncArchitectureFieldsForMode();
}

function renderConsoleLogs(logs) {
    const terminal = document.getElementById('terminal');
    terminal.replaceChildren();
    logs.forEach(rawLine => {
        const row = document.createElement('div');
        row.className = 'log-line';

        const match = String(rawLine).match(/^(\[\d{2}:\d{2}:\d{2}\])\s+(\[[A-Z]+\])\s+(.*)$/);
        if (match) {
            const tsSpan = document.createElement('span');
            tsSpan.className = 'log-ts';
            tsSpan.textContent = match[1] + ' ';

            const tagSpan = document.createElement('span');
            const tag = match[2];
            tagSpan.textContent = tag + ' ';
            if (tag === '[OK]' || tag === '[DONE]' || tag === '[READY]' || tag === '[REPORT]') {
                tagSpan.className = 'log-tag-ok';
            } else if (tag === '[WARN]' || tag === '[STOP]' || tag === '[LIMIT]') {
                tagSpan.className = 'log-tag-warn';
            } else if (tag === '[ERR]') {
                tagSpan.className = 'log-tag-err';
            } else {
                tagSpan.className = 'log-tag-info';
            }

            row.append(tsSpan, tagSpan, document.createTextNode(match[3]));
        } else {
            row.textContent = rawLine;
        }
        terminal.appendChild(row);
    });
    terminal.scrollTop = terminal.scrollHeight;
}

async function startBenchmark() {
    const selectedPayload = document.getElementById('payloadSize').value;
    const finalPayloadSize = selectedPayload === 'custom'
        ? document.getElementById('customPayloadSize').value
        : selectedPayload;

    const authProfileId = document.getElementById('authProfileSelect')?.value || '';
    const brokerProfileId = document.getElementById('savedTargets')?.value || '';
    const brokerType = document.getElementById('brokerType').value;
    const brokerUrl = document.getElementById('brokerUrl').value.trim();
    const brokerProfileName = resolveBrokerProfileName(brokerProfileId, brokerType, brokerUrl);

    const selectedTestSetId = document.getElementById('savedTestSets')?.value || '';
    const selectedTestSet = (profilesState.testSets || []).find(t => t.id === selectedTestSetId);
    const stopCond = document.getElementById('stopCondition').value;
    const rawWarmup = document.getElementById('sweepWarmupSec')?.value;

    const config = {
        brokerProfileId,
        brokerProfileName,
        authProfileId,
        testSetName: selectedTestSet ? selectedTestSet.name : '',
        brokerType,
        brokerUrl,
        protocol: document.getElementById('protocol').value,
        channel: document.getElementById('channel').value.trim(),
        username: authProfileId ? '' : document.getElementById('username').value,
        password: authProfileId ? '' : document.getElementById('password').value,
        role: document.getElementById('role').value,
        queuePattern: document.getElementById('queuePattern').value.trim(),
        replyQueuePattern: document.getElementById('replyQueuePattern').value.trim(),
        maxConnections: document.getElementById('maxConnections').value,
        producerThreads: document.getElementById('producerThreads').value,
        consumerThreads: document.getElementById('consumerThreads').value,
        queues: document.getElementById('queues').value,
        runMode: stopCond === 'sweep' ? 'THREAD_SWEEP' : 'SINGLE_RUN',
        stopCondition: stopCond,
        totalMessages: document.getElementById('totalMessages').value,
        duration: document.getElementById('duration').value,
        sweepSteps: document.getElementById('sweepSteps')?.value.trim() || DEFAULT_STEPPED_STEPS,
        sweepWarmupSec: rawWarmup !== undefined && rawWarmup !== '' ? rawWarmup : String(DEFAULT_STEPPED_WARMUP_SEC),
        sweepMeasureSec: document.getElementById('sweepMeasureSec')?.value || String(DEFAULT_STEPPED_MEASURE_SEC),
        payloadSize: finalPayloadSize,
        txEnabled: document.getElementById('txEnabled').value,
        persistent: document.getElementById('persistent').value,
        purgeQueues: document.getElementById('purgeQueues').value,
        xmlEnvelopeEnabled: String(isEnvelopeEnabledForRun()),
        customHeadersEnabled: String(isHeadersEnabledForRun()),
        ...getUriTuningConfig()
    };

    try {
        const res = await apiPost('/api/benchmark/start', {
            config,
            ...getRuntimeHeadersPayload()
        });
        if (!res) return;
        if (res.ok) {
            hasRunOnce = true;
            setControlsRunning(true, false);
            fetchStats(false);
            startPolling();
        } else {
            alert(`Failed to start benchmark (HTTP ${res.status})`);
        }
    } catch (err) {
        alert('Network error while starting benchmark: ' + err.message);
    }
}

async function stopBenchmark() {
    setControlsRunning(true, true);
    try {
        const res = await apiPost('/api/benchmark/stop', {});
        if (!res) return;
        startPolling();
    } catch (err) {
        console.error('Error stopping benchmark:', err);
        setControlsRunning(false, false);
    }
}

function formatMicrosAsMs(micros) {
    if (!micros || micros <= 0) return '—';
    return `${(micros / 1000.0).toFixed(2)} ms`;
}

async function fetchStats(isInitialCheck) {
    try {
        const data = await apiGet('/api/benchmark/stats');
        if (!data) return;

        const isActive = Boolean(data.running || data.purging);
        const isStopping = Boolean(data.stopping);
        const statusEl = document.getElementById('valStatus');
        const subStatusEl = document.getElementById('subStatusPhase');

        if (isStopping) {
            statusEl.textContent = 'STOPPING';
            statusEl.style.color = '#f59e0b';
            hasRunOnce = true;
        } else if (data.purging) {
            statusEl.textContent = 'PURGING';
            statusEl.style.color = '#38bdf8';
            hasRunOnce = true;
        } else if (data.reconnecting) {
            statusEl.textContent = 'RECONNECTING';
            statusEl.style.color = '#f59e0b';
            hasRunOnce = true;
        } else if (data.running) {
            statusEl.textContent = data.phase === 'WARMUP' ? 'WARMUP' : 'RUNNING';
            statusEl.style.color = data.phase === 'WARMUP' ? '#38bdf8' : '#22c55e';
            hasRunOnce = true;
        } else {
            statusEl.textContent = (hasRunOnce || data.produced > 0 || data.consumed > 0) ? 'STOPPED' : 'IDLE';
            statusEl.style.color = '#f59e0b';
        }

        if (subStatusEl) {
            if (isActive && data.runMode === 'THREAD_SWEEP' && data.sweepTotalSteps > 0) {
                subStatusEl.textContent = `Step ${data.sweepStepIndex || 1}/${data.sweepTotalSteps} • ${data.phase || 'INIT'}`;
            } else if (isActive) {
                subStatusEl.textContent = `Single Run • ${data.phase || 'MEASURING'}`;
            } else if (data.lastCompletedRunId) {
                subStatusEl.textContent = `Saved: ${data.lastCompletedRunId}`;
            } else {
                subStatusEl.textContent = 'Ready';
            }
        }

        document.getElementById('valProduced').textContent = (data.produced || 0).toLocaleString();
        document.getElementById('valConsumed').textContent = (data.consumed || 0).toLocaleString();
        document.getElementById('rateProduced').textContent = (data.producedRate || 0).toLocaleString() + ' msg/s';
        document.getElementById('rateConsumed').textContent = (data.consumedRate || 0).toLocaleString() + ' msg/s';

        const p99El = document.getElementById('valLatencyP99');
        const subLatEl = document.getElementById('subLatencyPercentiles');
        if (p99El) p99El.textContent = formatMicrosAsMs(data.p99Micros);
        if (subLatEl) {
            subLatEl.textContent = `p50: ${formatMicrosAsMs(data.p50Micros)} • p99.9: ${formatMicrosAsMs(data.p999Micros)}`;
        }

        const concEl = document.getElementById('valActiveConcurrency');
        const poolEl = document.getElementById('subActivePool');
        const pThr = Number(data.activeProducerThreads || 0);
        const cThr = Number(data.activeConsumerThreads || 0);
        const fallbackThr = Number(data.activeThreads || 0);
        const activeConns = Number(data.activeConnections || 0);
        const activeQueues = Number(data.activeQueues || 0);

        if (concEl) {
            if (pThr > 0 && cThr > 0) {
                concEl.textContent = `${pThr} P / ${cThr} C`;
            } else if (pThr > 0) {
                concEl.textContent = `${pThr} ${pThr === 1 ? 'producer' : 'producers'}`;
            } else if (cThr > 0) {
                concEl.textContent = `${cThr} ${cThr === 1 ? 'consumer' : 'consumers'}`;
            } else if (fallbackThr > 0) {
                concEl.textContent = `${fallbackThr} ${fallbackThr === 1 ? 'thread' : 'threads'}`;
            } else {
                concEl.textContent = '0 threads';
            }
        }

        if (poolEl) {
            if (activeConns > 0 && activeQueues > 0) {
                const connWord = activeConns === 1 ? 'conn' : 'conns';
                const queueWord = activeQueues === 1 ? 'queue' : 'queues';
                poolEl.textContent = `${activeConns} max ${connWord} • ${activeQueues} ${queueWord}`;
            } else {
                poolEl.textContent = `${activeConns} max connections`;
            }
        }

        const cpuVal = Number(data.clientCpuPct || 0);
        const cpuEl = document.getElementById('valClientCpu');
        const cpuHintEl = document.getElementById('subClientCpuHint');
        if (cpuEl) {
            cpuEl.textContent = `${cpuVal.toFixed(1)}%`;
            cpuEl.style.color = cpuVal >= 80.0 ? '#f97316' : '';
        }
        if (cpuHintEl) {
            cpuHintEl.textContent = cpuVal >= 80.0
                ? 'Warning: Load generator CPU >= 80%'
                : 'Load generator headroom OK';
            cpuHintEl.style.color = cpuVal >= 80.0 ? '#f97316' : '';
        }

        const timeEl = document.getElementById('timeRemaining');
        timeEl.textContent = (data.timeRemaining !== undefined && data.timeRemaining > 0)
            ? `${data.timeRemaining}s remaining`
            : '';

        const reportBtn = document.getElementById('btnViewLatestReport');
        if (reportBtn) {
            latestCompletedRunId = data.lastCompletedRunId || null;
            reportBtn.hidden = !latestCompletedRunId || isActive || isStopping;
        }

        if (Array.isArray(data.logs) && data.logs.length > 0) {
            renderConsoleLogs(data.logs);
        }

        setControlsRunning(isActive, isStopping);
        if (isActive || isStopping) {
            startPolling();
        } else if (!isInitialCheck) {
            stopPolling();
        }
    } catch (err) {
        console.error('Failed to fetch stats:', err);
    }
}
