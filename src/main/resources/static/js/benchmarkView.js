import { apiGet, apiPost } from './api.js';
import { initEnvelopeModal, isEnvelopeEnabledForRun, syncEnvelopeState } from './envelopeModal.js';
import {
    getRuntimeHeadersPayload,
    initHeadersModal,
    isHeadersEnabledForRun,
    syncOrgHeadersFromSettings
} from './headersModal.js';
import { applyProfileUriTuning, getUriTuningConfig, initUriModal, refreshUriPreview } from './uriModal.js';

let pollInterval = null;
let profilesState = { authProfiles: [], brokerProfiles: [] };
let hasRunOnce = false;

export function initBenchmarkView(openSettingsCallback) {
    bindEvents(openSettingsCallback);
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
    profilesState = settings || { authProfiles: [], brokerProfiles: [] };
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

function bindEvents(openSettingsCallback) {
    const on = (id, event, handler) => {
        const el = document.getElementById(id);
        if (el) el.addEventListener(event, handler);
    };

    on('savedTargets', 'change', e => applyBrokerProfile(e.target.value));
    on('authProfileSelect', 'change', toggleAuthFields);
    on('brokerType', 'change', () => {
        updateBrokerFields(false);
        refreshUriPreview();
    });
    on('brokerUrl', 'input', refreshUriPreview);
    on('protocol', 'change', refreshUriPreview);
    on('role', 'change', toggleRole);
    on('stopCondition', 'change', toggleCondition);
    on('payloadSize', 'change', togglePayload);

    on('btnOpenSettings', 'click', () => {
        if (typeof openSettingsCallback === 'function') openSettingsCallback();
    });

    on('startBtn', 'click', startBenchmark);
    on('stopBtn', 'click', stopBenchmark);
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
    const isTime = document.getElementById('stopCondition').value === 'time';
    document.getElementById('divTime').style.display = isTime ? 'flex' : 'none';
    document.getElementById('divMessages').style.display = isTime ? 'none' : 'flex';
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
    const startBtn = document.getElementById('startBtn');
    const stopBtn = document.getElementById('stopBtn');
    const stopBtnLabel = document.getElementById('stopBtnLabel');
    if (active || stopping) {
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
            if (tag === '[OK]' || tag === '[DONE]' || tag === '[READY]') {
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

    const config = {
        brokerProfileId,
        authProfileId,
        brokerType: document.getElementById('brokerType').value,
        brokerUrl: document.getElementById('brokerUrl').value.trim(),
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
        stopCondition: document.getElementById('stopCondition').value,
        totalMessages: document.getElementById('totalMessages').value,
        duration: document.getElementById('duration').value,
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

async function fetchStats(isInitialCheck) {
    try {
        const data = await apiGet('/api/benchmark/stats');
        if (!data) return;

        const isActive = Boolean(data.running || data.purging);
        const isStopping = Boolean(data.stopping);
        const statusEl = document.getElementById('valStatus');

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
            statusEl.textContent = 'RUNNING';
            statusEl.style.color = '#22c55e';
            hasRunOnce = true;
        } else {
            statusEl.textContent = (hasRunOnce || data.produced > 0 || data.consumed > 0) ? 'STOPPED' : 'IDLE';
            statusEl.style.color = '#f59e0b';
        }

        document.getElementById('valProduced').textContent = (data.produced || 0).toLocaleString();
        document.getElementById('valConsumed').textContent = (data.consumed || 0).toLocaleString();
        document.getElementById('rateProduced').textContent = (data.producedRate || 0).toLocaleString() + ' msg/s';
        document.getElementById('rateConsumed').textContent = (data.consumedRate || 0).toLocaleString() + ' msg/s';

        const timeEl = document.getElementById('timeRemaining');
        timeEl.textContent = (data.timeRemaining !== undefined && data.timeRemaining > 0)
            ? `${data.timeRemaining}s remaining`
            : '';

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
