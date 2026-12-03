import { apiGet, apiPost } from './api.js';

let pollInterval = null;
let loadedConfig = { servers: [] };
let hasRunOnce = false;

export function initBenchmarkView() {
    bindEvents();
    toggleRole();
    toggleCondition();
    togglePayload();
    loadSavedConfig();
    fetchStats(true);
}

function bindEvents() {
    const on = (id, event, handler) => {
        const el = document.getElementById(id);
        if (el) {
            el.addEventListener(event, handler);
        } else {
            console.warn(`Missing element #${id} in index.html`);
        }
    };

    on('savedTargets', 'change', e => applyTarget(e.target.value));
    on('brokerType', 'change', updateBrokerFields);
    on('role', 'change', toggleRole);
    on('stopCondition', 'change', toggleCondition);
    on('payloadSize', 'change', togglePayload);

    on('btnOpenSaveModal', 'click', openSaveModal);
    on('btnDeletePreset', 'click', deleteSelectedPreset);
    on('btnSavePreset', 'click', saveCurrentPreset);
    on('btnCancelPreset', 'click', closeSaveModal);

    on('startBtn', 'click', startBenchmark);
    on('stopBtn', 'click', stopBenchmark);
}

async function loadSavedConfig() {
    try {
        const cfg = await apiGet('/api/benchmark/config');
        if (!cfg) return;
        loadedConfig = cfg;
        const select = document.getElementById('savedTargets');
        select.innerHTML = '<option value="">-- Select Preset --</option>';
        if (Array.isArray(cfg.servers)) {
            cfg.servers.forEach((srv, idx) => {
                const opt = document.createElement('option');
                opt.value = String(idx);
                opt.textContent = `${srv.name} (${srv.brokerUrl})`;
                select.appendChild(opt);
            });
        }
    } catch (err) {
        console.error('Failed to load saved presets:', err);
    }
}

function applyTarget(index) {
    if (index === '') return;
    const srv = loadedConfig.servers?.[Number(index)];
    if (!srv) return;

    const brokerSelect = document.getElementById('brokerType');
    const targetType = srv.brokerType || 'ARTEMIS';
    const matchingOption = brokerSelect.querySelector(`option[value="${targetType}"]`);
    brokerSelect.value = (matchingOption && !matchingOption.disabled) ? targetType : 'ARTEMIS';

    updateBrokerFields();
    document.getElementById('brokerUrl').value = srv.brokerUrl || 'tcp://localhost:61616';
    document.getElementById('protocol').value = srv.protocol || 'CORE';
    document.getElementById('username').value = srv.username || '';
    document.getElementById('password').value = srv.password || '';
    if (srv.channel) document.getElementById('channel').value = srv.channel;
}

function openSaveModal() {
    document.getElementById('saveModal').style.display = 'block';
    document.getElementById('presetName').focus();
}

function closeSaveModal() {
    document.getElementById('saveModal').style.display = 'none';
}

async function saveCurrentPreset() {
    const name = document.getElementById('presetName').value.trim();
    if (!name) {
        alert('Please enter a preset name.');
        return;
    }

    const newServer = {
        name,
        brokerType: document.getElementById('brokerType').value,
        brokerUrl: document.getElementById('brokerUrl').value.trim(),
        protocol: document.getElementById('protocol').value,
        channel: document.getElementById('channel').value.trim(),
        username: document.getElementById('username').value,
        password: document.getElementById('password').value
    };

    if (!Array.isArray(loadedConfig.servers)) {
        loadedConfig.servers = [];
    }

    const existingIdx = loadedConfig.servers.findIndex(s => s.name === name);
    if (existingIdx >= 0) {
        loadedConfig.servers[existingIdx] = newServer;
    } else {
        loadedConfig.servers.push(newServer);
    }

    try {
        const res = await apiPost('/api/benchmark/config', loadedConfig);
        if (!res) return;
        closeSaveModal();
        document.getElementById('presetName').value = '';
        await loadSavedConfig();
    } catch (err) {
        alert('Failed to save preset: ' + err.message);
    }
}

async function deleteSelectedPreset() {
    const select = document.getElementById('savedTargets');
    if (select.value === '') {
        alert('Select a saved preset first to delete it.');
        return;
    }
    const idx = parseInt(select.value, 10);
    const srv = loadedConfig.servers?.[idx];
    if (!srv || !confirm(`Delete preset "${srv.name}"?`)) {
        return;
    }

    loadedConfig.servers.splice(idx, 1);
    try {
        const res = await apiPost('/api/benchmark/config', loadedConfig);
        if (!res) return;
        await loadSavedConfig();
    } catch (err) {
        alert('Failed to delete preset: ' + err.message);
    }
}

function updateBrokerFields() {
    const type = document.getElementById('brokerType').value;
    const protocolSelect = document.getElementById('protocol');
    const brokerUrl = document.getElementById('brokerUrl');
    const divChannel = document.getElementById('divChannel');
    const brokerBadge = document.getElementById('brokerBadge');

    protocolSelect.innerHTML = '';
    brokerBadge.textContent = type;

    if (type === 'ARTEMIS') {
        protocolSelect.innerHTML = '<option value="CORE">Artemis CORE</option><option value="AMQP">AMQP 1.0</option>';
        brokerUrl.value = 'tcp://localhost:61616';
        divChannel.style.display = 'none';
    } else if (type === 'ACTIVEMQ') {
        protocolSelect.innerHTML = '<option value="OPENWIRE">OpenWire</option><option value="AMQP">AMQP 1.0</option>';
        brokerUrl.value = 'tcp://localhost:61616';
        divChannel.style.display = 'none';
    } else if (type === 'RABBITMQ') {
        protocolSelect.innerHTML = '<option value="AMQP">AMQP 1.0</option>';
        brokerUrl.value = 'amqp://localhost:5672';
        divChannel.style.display = 'none';
    } else if (type === 'IBMMQ') {
        protocolSelect.innerHTML = '<option value="MQI">MQI (Native)</option>';
        brokerUrl.value = 'tcp://localhost:1414';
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
    terminal.innerHTML = '';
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

            row.appendChild(tsSpan);
            row.appendChild(tagSpan);
            row.appendChild(document.createTextNode(match[3]));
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

    const config = {
        brokerType: document.getElementById('brokerType').value,
        brokerUrl: document.getElementById('brokerUrl').value.trim(),
        protocol: document.getElementById('protocol').value,
        channel: document.getElementById('channel').value.trim(),
        username: document.getElementById('username').value,
        password: document.getElementById('password').value,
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
        purgeQueues: document.getElementById('purgeQueues').value
    };

    try {
        const res = await apiPost('/api/benchmark/start', { config });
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
