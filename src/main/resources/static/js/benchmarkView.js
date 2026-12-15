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
const DEFAULT_STEPPED_STEPS_ARRAY = [1, 5, 10, 20, 50, 100, 250, 500];
const DEFAULT_STEPPED_WARMUP_SEC = 5;
const DEFAULT_STEPPED_MEASURE_SEC = 30;
const DEFAULT_MAX_CONNECTIONS = 100;
const MAX_CONFIGURED_CONNECTIONS = 5000;

// Max Connections remains user-configurable in both Single Run and Stepped Benchmark modes
const STEPPED_MANAGED_IDS = ['producerThreads', 'consumerThreads'];
const STEPPED_THREADS_TOOLTIP = 'Managed automatically by Stepped Benchmark (symmetric P/C threads per step from Thread Steps)';

const SHORT_SEND_MODE_LABELS = {
    SYNC_BROKER_ACK: 'Sync ack',
    SYNC_TX_COMMIT: 'Sync TX',
    ASYNC_CONFIRMATION_WINDOW: 'Async win',
    ASYNC_SOCKET_BUFFER: 'Async buf'
};

let pollInterval = null;
let countdownTicker = null;
let profilesState = { authProfiles: [], brokerProfiles: [], testSets: [] };
let hasRunOnce = false;
let isEngineBusy = false;
let latestCompletedRunId = null;
let applyingTestSet = false;
let callbacks = {};

const liveTimerState = {
    active: false,
    lifecycleState: 'IDLE',
    phase: 'IDLE',
    purging: false,
    stopping: false,
    reconnecting: false,
    runMode: 'SINGLE_RUN',
    role: 'BOTH',
    countBased: false,
    targetMessageCount: 0,
    produced: 0,
    consumed: 0,
    stepIndex: 0,
    totalSteps: 0,
    timeRemaining: 0,
    totalPlannedSec: 0,
    elapsedSec: 0,
    phaseRemainingSec: 0,
    purgedMessages: 0,
    purgeElapsedSec: 0,
    syncedAtMs: 0
};

export function initBenchmarkView(navCallbacks = {}) {
    callbacks = navCallbacks;
    bindEvents();
    initEnvelopeModal(getEnvelopePreviewContext);
    initHeadersModal(getEnvelopePreviewContext);
    initUriModal();
    toggleRole();
    toggleCondition();
    togglePayload();
    syncAuthSelectForBrokerProfile('');
    updateMaxConnectionsHint();
    updateSweepDurationHint();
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
    }

    if (activeBrokerId) {
        applyBrokerProfile(activeBrokerId);
    } else {
        syncAuthSelectForBrokerProfile('');
    }
    updateMaxConnectionsHint();
    updateSweepDurationHint();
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
        detachSavedBrokerIfTargetEdited();
        updateBrokerFields(false);
        refreshUriPreview();
        updateMaxConnectionsHint();
    });
    on('brokerUrl', 'input', () => {
        detachSavedBrokerIfTargetEdited();
        refreshUriPreview();
    });
    on('protocol', 'change', () => {
        detachSavedBrokerIfTargetEdited();
        refreshUriPreview();
        updateMaxConnectionsHint();
    });
    on('role', 'change', () => {
        toggleRole();
        syncArchitectureFieldsForMode();
        updateMaxConnectionsHint();
    });
    on('stopCondition', 'change', () => {
        markTestSetCustomIfUserEdited();
        toggleCondition();
    });
    on('payloadSize', 'change', () => {
        markTestSetCustomIfUserEdited();
        togglePayload();
    });

    ['maxConnections', 'producerThreads', 'consumerThreads', 'queues'].forEach(id => {
        on(id, 'input', updateMaxConnectionsHint);
        on(id, 'change', updateMaxConnectionsHint);
    });

    ['sweepSteps', 'sweepWarmupSec', 'sweepMeasureSec'].forEach(id => {
        on(id, 'input', () => {
            updateMaxConnectionsHint();
            updateSweepDurationHint();
        });
        on(id, 'change', () => {
            updateMaxConnectionsHint();
            updateSweepDurationHint();
        });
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

/**
 * Stored credentials are strictly bound to saved Broker Profiles (Finding 4).
 * If the user edits the endpoint URL or protocol away from the saved Broker Profile,
 * switch cleanly to Ad-hoc / Manual Credentials mode rather than leaking or failing unexpectedly.
 */
function detachSavedBrokerIfTargetEdited() {
    const targetSelect = document.getElementById('savedTargets');
    if (!targetSelect || !targetSelect.value) return;

    const brk = (profilesState.brokerProfiles || []).find(b => b.id === targetSelect.value);
    if (!brk) return;

    const currentUrl = (document.getElementById('brokerUrl')?.value || '').trim();
    const currentProto = (document.getElementById('protocol')?.value || '').trim().toUpperCase();
    const currentType = (document.getElementById('brokerType')?.value || '').trim().toUpperCase();

    const savedUrl = String(brk.brokerUrl || '').trim();
    const savedProto = String(brk.protocol || 'CORE').trim().toUpperCase();
    const savedType = String(brk.brokerType || 'ARTEMIS').trim().toUpperCase();

    if (currentUrl !== savedUrl || currentProto !== savedProto || currentType !== savedType) {
        targetSelect.value = '';
        syncAuthSelectForBrokerProfile('');
    }
}

function syncAuthSelectForBrokerProfile(brokerProfileId) {
    const authSelect = document.getElementById('authProfileSelect');
    if (!authSelect) return;

    const brk = brokerProfileId
        ? (profilesState.brokerProfiles || []).find(b => b.id === brokerProfileId)
        : null;
    const boundAuthId = brk?.authProfileId || '';

    Array.from(authSelect.options).forEach(opt => {
        if (!opt.value) {
            opt.disabled = false;
            return;
        }
        opt.disabled = opt.value !== boundAuthId;
    });

    if (boundAuthId && (profilesState.authProfiles || []).some(a => a.id === boundAuthId)) {
        authSelect.value = boundAuthId;
        authSelect.title = 'Bound to selected Broker Profile (or switch to Manual Credentials)';
    } else {
        authSelect.value = '';
        authSelect.title = brokerProfileId
            ? 'No stored Auth Profile is linked to this Broker Profile in Settings'
            : 'Select a saved Broker Profile to use stored encrypted credentials';
    }
    toggleAuthFields();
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
        updateMaxConnectionsHint();
        updateSweepDurationHint();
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
        if (ts.maxConnections !== undefined && Number(ts.maxConnections) >= 1) {
            document.getElementById('maxConnections').value = ts.maxConnections;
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

        const targetRateInput = document.getElementById('targetRateMsgPerSec');
        if (targetRateInput && ts.targetRateMsgPerSec !== undefined) {
            targetRateInput.value = String(ts.targetRateMsgPerSec || 0);
        }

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
        maxConnections: Number(document.getElementById('maxConnections')?.value) || DEFAULT_MAX_CONNECTIONS,
        payloadSize,
        role: document.getElementById('role').value || 'KEEP',
        persistent: document.getElementById('persistent').value === 'true',
        txEnabled: document.getElementById('txEnabled').value === 'true',
        purgeQueues: document.getElementById('purgeQueues').value === 'true'
    };
}

function applyBrokerProfile(profileId) {
    if (!profileId) {
        syncAuthSelectForBrokerProfile('');
        applyProfileUriTuning(null);
        updateMaxConnectionsHint();
        return;
    }
    const brk = (profilesState.brokerProfiles || []).find(b => b.id === profileId);
    if (!brk) {
        syncAuthSelectForBrokerProfile('');
        return;
    }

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

    syncAuthSelectForBrokerProfile(profileId);
    applyProfileUriTuning(brk.uriTuning);
    updateMaxConnectionsHint();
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

    const isStepped = cond === 'sweep';
    const stepsRow = document.getElementById('divSweepSteps');
    const timingRow = document.getElementById('divSweepTiming');
    if (stepsRow) stepsRow.style.display = isStepped ? 'flex' : 'none';
    if (timingRow) timingRow.style.display = isStepped ? 'flex' : 'none';

    syncArchitectureFieldsForMode();
    updateMaxConnectionsHint();
    updateSweepDurationHint();
}

function syncArchitectureFieldsForMode() {
    const stopCond = document.getElementById('stopCondition')?.value || 'time';
    const role = (document.getElementById('role')?.value || 'BOTH').toUpperCase();
    const isStepped = stopCond === 'sweep';

    const maxConnInput = document.getElementById('maxConnections');
    const maxConnLabel = document.getElementById('lblMaxConnections');
    if (maxConnInput) {
        maxConnInput.disabled = isEngineBusy;
        const maxConnRow = maxConnInput.closest('.form-row');
        if (maxConnRow) {
            maxConnRow.classList.remove('managed-by-stepped');
            maxConnRow.removeAttribute('title');
        }
    }
    if (maxConnLabel) {
        maxConnLabel.textContent = isStepped ? 'Max Conn Cap' : 'Max Connections';
    }

    STEPPED_MANAGED_IDS.forEach(id => {
        const input = document.getElementById(id);
        if (!input) return;
        const row = input.closest('.form-row');

        if (isStepped) {
            input.disabled = true;
            input.title = STEPPED_THREADS_TOOLTIP;
            if (row) {
                row.classList.add('managed-by-stepped');
                row.title = STEPPED_THREADS_TOOLTIP;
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
            if (row) {
                row.classList.remove('managed-by-stepped');
                row.removeAttribute('title');
            }
        }
    });
}

function parsePreviewSteps(raw) {
    if (!raw || !String(raw).trim()) {
        return DEFAULT_STEPPED_STEPS_ARRAY;
    }
    const set = new Set();
    for (const token of String(raw).split(/[,;\s]+/)) {
        if (!token) continue;
        const val = Number.parseInt(token, 10);
        if (Number.isFinite(val) && val >= 1 && val <= 1000) {
            set.add(val);
        }
        if (set.size >= 15) break;
    }
    return set.size > 0 ? Array.from(set).sort((a, b) => a - b) : DEFAULT_STEPPED_STEPS_ARRAY;
}

function updateMaxConnectionsHint() {
    const hintEl = document.getElementById('maxConnectionsHint');
    const maxConnInput = document.getElementById('maxConnections');
    if (!hintEl || !maxConnInput) return;

    const rawCap = Number.parseInt(maxConnInput.value, 10);
    const maxConns = Number.isFinite(rawCap)
        ? Math.max(1, Math.min(MAX_CONFIGURED_CONNECTIONS, rawCap))
        : DEFAULT_MAX_CONNECTIONS;

    const stopCond = document.getElementById('stopCondition')?.value || 'time';
    const role = (document.getElementById('role')?.value || 'BOTH').toUpperCase();
    const protocol = (document.getElementById('protocol')?.value || 'CORE').toUpperCase();
    const twoSided = role === 'BOTH' || role === 'REQUESTER';

    let text = '';
    let warn = false;

    if (stopCond === 'sweep') {
        const steps = parsePreviewSteps(document.getElementById('sweepSteps')?.value);
        const maxStep = steps[steps.length - 1] || 1;
        const peakPerSide = Math.min(maxConns, maxStep);
        const peakTotalSockets = twoSided ? peakPerSide * 2 : peakPerSide;

        if (maxStep > maxConns) {
            const muxRatio = maxStep / maxConns;
            const muxLabel = Number.isInteger(muxRatio) ? `${muxRatio}:1` : `${muxRatio.toFixed(1)}:1`;
            text = `1:1 up to ${maxConns}/side (${peakTotalSockets} TCP), then ${muxLabel} session mux at ${maxStep} threads`;
        } else {
            text = `Pure 1:1 sockets across all steps (up to ${peakPerSide}/side · ${peakTotalSockets} TCP total)`;
        }

        if (protocol === 'AMQP' && peakPerSide > 250) {
            warn = true;
            text += ` • AMQP >250/side spawns ~${peakTotalSockets * 2} OS threads`;
        }
    } else {
        const queues = Math.max(1, Number.parseInt(document.getElementById('queues')?.value, 10) || 1);
        const pPerQ = Math.max(1, Number.parseInt(document.getElementById('producerThreads')?.value, 10) || 1);
        const cPerQ = Math.max(1, Number.parseInt(document.getElementById('consumerThreads')?.value, 10) || 1);

        const pThreads = (role === 'RECEIVER' || role === 'RESPONDER') ? 0 : queues * pPerQ;
        const cThreads = role === 'SENDER' ? 0 : queues * cPerQ;
        const pConns = pThreads > 0 ? Math.min(maxConns, pThreads) : 0;
        const cConns = cThreads > 0 ? Math.min(maxConns, cThreads) : 0;
        const totalSockets = pConns + cConns;

        if (pThreads > maxConns || cThreads > maxConns) {
            text = `Active pool: ${totalSockets} TCP sockets (capped at ${maxConns}/side, session mux active)`;
        } else {
            text = `Active pool: ${totalSockets} dedicated 1:1 TCP ${totalSockets === 1 ? 'socket' : 'sockets'} (cap ${maxConns}/side)`;
        }

        if (protocol === 'AMQP' && Math.max(pConns, cConns) > 250) {
            warn = true;
            text += ` • AMQP >250/side spawns ~${totalSockets * 2} OS threads`;
        }
    }

    hintEl.textContent = text;
    hintEl.classList.toggle('field-hint-warn', warn);
}

function updateSweepDurationHint() {
    const el = document.getElementById('sweepDurationHint');
    if (!el) return;

    const isStepped = (document.getElementById('stopCondition')?.value || 'time') === 'sweep';
    if (!isStepped) {
        el.hidden = true;
        return;
    }

    const steps = parsePreviewSteps(document.getElementById('sweepSteps')?.value);
    const rawWarmup = Number.parseInt(document.getElementById('sweepWarmupSec')?.value, 10);
    const warmup = Number.isFinite(rawWarmup) ? Math.max(0, Math.min(120, rawWarmup)) : DEFAULT_STEPPED_WARMUP_SEC;
    const rawMeasure = Number.parseInt(document.getElementById('sweepMeasureSec')?.value, 10);
    const measure = Number.isFinite(rawMeasure) ? Math.max(5, Math.min(3600, rawMeasure)) : DEFAULT_STEPPED_MEASURE_SEC;

    const totalSec = steps.length * (warmup + measure);
    el.textContent = `${steps.length} ${steps.length === 1 ? 'step' : 'steps'} × (${warmup}s warmup + ${measure}s measure) = ${formatMmSs(totalSec)} (${totalSec}s) + setup`;
    el.hidden = false;
}

function togglePayload() {
    const isCustom = document.getElementById('payloadSize').value === 'custom';
    document.getElementById('divCustomPayload').style.display = isCustom ? 'flex' : 'none';
}

function startPolling() {
    if (!pollInterval) {
        pollInterval = setInterval(() => fetchStats(false), 1000);
    }
    if (!countdownTicker) {
        countdownTicker = setInterval(renderLiveTimerBadge, 500);
    }
}

function stopPolling() {
    if (pollInterval) {
        clearInterval(pollInterval);
        pollInterval = null;
    }
    if (countdownTicker) {
        clearInterval(countdownTicker);
        countdownTicker = null;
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
    const rawTargetRate = document.getElementById('targetRateMsgPerSec')?.value;
    const configuredMaxConns = document.getElementById('maxConnections').value || String(DEFAULT_MAX_CONNECTIONS);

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
        maxConnections: configuredMaxConns,
        sweepMaxConnections: configuredMaxConns,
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
        ...(rawTargetRate ? { targetRateMsgPerSec: rawTargetRate } : {}),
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
            let reason = `HTTP ${res.status}`;
            try {
                const body = await res.json();
                if (body && body.error) {
                    reason = body.error;
                }
            } catch {
                // Fallback to HTTP status code if body is empty
            }
            await fetchStats(false);
            alert(`Unable to start benchmark: ${reason}`);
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

function formatMmSs(totalSeconds) {
    const safe = Math.max(0, Math.floor(Number(totalSeconds) || 0));
    const hours = Math.floor(safe / 3600);
    const mins = Math.floor((safe % 3600) / 60);
    const secs = safe % 60;
    const mm = String(mins).padStart(2, '0');
    const ss = String(secs).padStart(2, '0');
    return hours > 0 ? `${hours}:${mm}:${ss}` : `${mm}:${ss}`;
}

function syncLiveTimerFromStats(data) {
    const isActive = Boolean(data.running || data.purging);
    const isStopping = Boolean(data.stopping);

    liveTimerState.active = isActive || isStopping;
    liveTimerState.lifecycleState = data.lifecycleState || 'IDLE';
    liveTimerState.phase = data.phase || 'IDLE';
    liveTimerState.purging = Boolean(data.purging);
    liveTimerState.stopping = isStopping;
    liveTimerState.reconnecting = Boolean(data.reconnecting);
    liveTimerState.runMode = data.runMode || 'SINGLE_RUN';
    liveTimerState.role = data.role || 'BOTH';
    liveTimerState.countBased = Boolean(data.countBased);
    liveTimerState.targetMessageCount = Number(data.targetMessageCount || 0);
    liveTimerState.produced = Number(data.produced || 0);
    liveTimerState.consumed = Number(data.consumed || 0);
    liveTimerState.stepIndex = Number(data.sweepStepIndex || 0);
    liveTimerState.totalSteps = Number(data.sweepTotalSteps || 0);
    liveTimerState.timeRemaining = Number(data.timeRemaining || 0);
    liveTimerState.totalPlannedSec = Number(data.totalPlannedDurationSec || 0);
    liveTimerState.elapsedSec = Number(data.elapsedSec || 0);
    liveTimerState.phaseRemainingSec = Number(data.phaseRemainingSec || 0);
    liveTimerState.purgedMessages = Number(data.purgedMessages || 0);
    liveTimerState.purgeElapsedSec = Number(data.purgeElapsedSec || 0);
    liveTimerState.syncedAtMs = performance.now();

    renderLiveTimerBadge();
}

function renderLiveTimerBadge() {
    const timeEl = document.getElementById('timeRemaining');
    if (!timeEl) return;

    if (!liveTimerState.active) {
        timeEl.hidden = true;
        timeEl.textContent = '';
        timeEl.className = 'countdown-badge';
        return;
    }

    timeEl.hidden = false;
    const s = liveTimerState;
    const subSec = Math.min(1, Math.max(0, Math.floor((performance.now() - s.syncedAtMs) / 1000)));
    const isStepped = s.runMode === 'THREAD_SWEEP' && s.totalSteps > 0;
    const stepPrefix = isStepped ? `Step ${Math.max(1, s.stepIndex)}/${s.totalSteps} · ` : '';

    if (s.stopping || s.phase === 'STOPPING') {
        timeEl.className = 'countdown-badge warn';
        timeEl.textContent = 'Closing connections & saving report…';
        return;
    }

    if (s.purging || s.phase === 'PURGING') {
        const purgeSec = s.purgeElapsedSec + subSec;
        const drained = s.purgedMessages.toLocaleString();
        const queuedSuffix = (!s.countBased && s.totalPlannedSec > 0)
            ? ` • ${formatMmSs(s.totalPlannedSec)} benchmark queued`
            : '';
        timeEl.className = 'countdown-badge info';
        timeEl.textContent = `Purging queues… ${drained} drained (${formatMmSs(purgeSec)})${queuedSuffix}`;
        return;
    }

    if (s.phase === 'CONNECTING' || s.phase === 'INIT' || s.lifecycleState === 'STARTING') {
        const plannedSuffix = (!s.countBased && s.totalPlannedSec > 0)
            ? ` (${formatMmSs(s.totalPlannedSec)} planned)`
            : '';
        timeEl.className = 'countdown-badge info';
        timeEl.textContent = `Connecting to broker…${plannedSuffix}`;
        return;
    }

    // During connection & thread scaling between steps, SweepOrchestrator's clock pauses -> never drift
    if (s.phase === 'SCALING') {
        const leftSuffix = (!s.countBased && s.totalPlannedSec > 0)
            ? ` • ${formatMmSs(s.timeRemaining)} left`
            : '';
        timeEl.className = 'countdown-badge info';
        timeEl.textContent = `${stepPrefix}Scaling connections…${leftSuffix}`;
        return;
    }

    if (s.countBased) {
        const done = (s.role === 'RECEIVER' || s.role === 'RESPONDER') ? s.consumed : s.produced;
        const pct = s.targetMessageCount > 0
            ? Math.min(100, (done / s.targetMessageCount) * 100).toFixed(1)
            : '0.0';
        timeEl.className = 'countdown-badge active';
        timeEl.textContent = `${done.toLocaleString()} / ${s.targetMessageCount.toLocaleString()} msgs (${pct}%) • ${formatMmSs(s.elapsedSec + subSec)} elapsed`;
        return;
    }

    const displayTotalRem = Math.max(0, s.timeRemaining - subSec);
    const displayPhaseRem = Math.max(0, s.phaseRemainingSec - subSec);

    if (s.phase === 'WARMUP') {
        timeEl.className = 'countdown-badge info';
        timeEl.textContent = `${stepPrefix}Warmup ${displayPhaseRem}s • ${formatMmSs(displayTotalRem)} total left`;
        return;
    }

    timeEl.className = 'countdown-badge active';
    if (displayTotalRem <= 0) {
        timeEl.textContent = `${stepPrefix}Finalizing step… (00:00)`;
    } else if (isStepped) {
        timeEl.textContent = `${stepPrefix}Measure ${displayPhaseRem}s • ${formatMmSs(displayTotalRem)} total left`;
    } else {
        timeEl.textContent = `Measuring • ${formatMmSs(displayTotalRem)} remaining`;
    }
}

function formatLiveLatency(micros, wallClockMs, hasSamples) {
    if (micros === null || micros === undefined || Number.isNaN(Number(micros))) {
        return '—';
    }
    const num = Number(micros);
    if (wallClockMs) {
        if (!hasSamples && num <= 0) return '—';
        if (num < 0) return '—';
        return `${Math.round(num / 1000.0)} ms`;
    }
    if (num <= 0) return '—';
    return `${(num / 1000.0).toFixed(2)} ms`;
}

function describeLiveLatencyContext(data) {
    if (data.latencyUnit === 'ms' || data.role === 'RECEIVER') {
        return 'transit (ms, clock-dep.)';
    }
    if (data.latencyMetric === 'REQUEST_REPLY_RTT_US') {
        return 'RTT';
    }
    if (data.latencyMetric === 'RESPONDER_REPLY_SEND_US') {
        return 'Reply send';
    }
    if (data.latencyMetric === 'IN_JVM_TRANSIT_NANOTIME_US') {
        return 'In-JVM E2E';
    }
    return SHORT_SEND_MODE_LABELS[data.effectiveSendMode] || 'Send';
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
            if (data.phase === 'CONNECTING') {
                statusEl.textContent = 'CONNECTING';
                statusEl.style.color = '#38bdf8';
            } else if (data.phase === 'SCALING') {
                statusEl.textContent = 'SCALING';
                statusEl.style.color = '#38bdf8';
            } else if (data.phase === 'WARMUP') {
                statusEl.textContent = 'WARMUP';
                statusEl.style.color = '#38bdf8';
            } else {
                statusEl.textContent = 'RUNNING';
                statusEl.style.color = '#22c55e';
            }
            hasRunOnce = true;
        } else {
            statusEl.textContent = (hasRunOnce || data.produced > 0 || data.consumed > 0) ? 'STOPPED' : 'IDLE';
            statusEl.style.color = '#f59e0b';
        }

        if (subStatusEl) {
            const pacingSuffix = data.pacingMode === 'OPEN_LOOP' && data.targetRateMsgPerSec > 0
                ? ` • Open-Loop (${Number(data.targetRateMsgPerSec).toLocaleString()} msg/s)`
                : '';
            if (data.purging) {
                const drained = Number(data.purgedMessages || 0).toLocaleString();
                subStatusEl.textContent = `Draining target queues (${drained} removed)`;
            } else if (isActive && data.runMode === 'THREAD_SWEEP' && data.sweepTotalSteps > 0) {
                subStatusEl.textContent = `Step ${data.sweepStepIndex || 1}/${data.sweepTotalSteps} • ${data.phase || 'INIT'}${pacingSuffix}`;
            } else if (isActive) {
                subStatusEl.textContent = `Single Run • ${data.phase || 'MEASURING'}${pacingSuffix}`;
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

        const wallClockMs = data.latencyUnit === 'ms' || data.role === 'RECEIVER';
        const hasRecvSamples = Number(data.consumedRate || 0) > 0 || Number(data.consumed || 0) > 0;
        const p99El = document.getElementById('valLatencyP99');
        const subLatEl = document.getElementById('subLatencyPercentiles');
        if (p99El) {
            p99El.textContent = formatLiveLatency(data.p99Micros, wallClockMs, hasRecvSamples);
        }
        if (subLatEl) {
            const p50Text = formatLiveLatency(data.p50Micros, wallClockMs, hasRecvSamples);
            const p95Text = formatLiveLatency(data.p95Micros, wallClockMs, hasRecvSamples);
            const p999Text = formatLiveLatency(data.p999Micros, wallClockMs, hasRecvSamples);
            const ctxBadge = describeLiveLatencyContext(data);
            subLatEl.textContent = `p50: ${p50Text} • p95: ${p95Text} • ${ctxBadge}`;
            subLatEl.title = `p50: ${p50Text} | p95: ${p95Text} | p99.9: ${p999Text} (${data.latencyMetric || 'PRODUCER_SEND_US'}, ${data.effectiveSendMode || 'DEFAULT'})`;
        }

        const concEl = document.getElementById('valActiveConcurrency');
        const poolEl = document.getElementById('subActivePool');
        const pThr = Number(data.activeProducerThreads || 0);
        const cThr = Number(data.activeConsumerThreads || 0);
        const fallbackThr = Number(data.activeThreads || 0);
        const activeConns = Number(data.activeConnections || 0);
        const connCeiling = Number(data.configuredMaxConnections || 0);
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
                const capTag = connCeiling > 0 ? ` (cap ${connCeiling})` : '';
                poolEl.textContent = `${activeConns} ${connWord}/side${capTag} • ${activeQueues} ${queueWord}`;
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

        syncLiveTimerFromStats(data);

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
