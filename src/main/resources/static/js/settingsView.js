import { apiGet, apiPost, apiDelete } from './api.js';

let currentSettings = { authProfiles: [], brokerProfiles: [] };
let onSettingsUpdated = null;

export async function initSettingsView(onUpdateCallback) {
    onSettingsUpdated = onUpdateCallback;
    bindFormEvents();
    await refreshSettings();
}

function bindFormEvents() {
    document.getElementById('authForm')?.addEventListener('submit', saveAuthForm);
    document.getElementById('btnResetAuthForm')?.addEventListener('click', resetAuthForm);

    document.getElementById('brokerForm')?.addEventListener('submit', saveBrokerForm);
    document.getElementById('btnResetBrokerForm')?.addEventListener('click', resetBrokerForm);
    document.getElementById('cfgBrokerType')?.addEventListener('change', () => updateCfgBrokerFields(false));
}

export async function refreshSettings() {
    try {
        const data = await apiGet('/api/settings');
        if (!data) return;
        applySettingsState(data);
    } catch (err) {
        showBanner('Failed to load settings: ' + err.message, true);
    }
}

function applySettingsState(data) {
    currentSettings = {
        authProfiles: Array.isArray(data.authProfiles) ? data.authProfiles : [],
        brokerProfiles: Array.isArray(data.brokerProfiles) ? data.brokerProfiles : []
    };
    renderAuthList();
    renderAuthSelectInBrokerForm();
    renderBrokerList();
    if (typeof onSettingsUpdated === 'function') {
        onSettingsUpdated(currentSettings);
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

        const sub = document.createElement('div');
        sub.className = 'profile-sub';
        sub.textContent = `${brk.brokerUrl} • ${authLabel} • Queue: ${brk.queuePattern}`;

        meta.append(title, sub);

        const actions = document.createElement('div');
        actions.className = 'profile-actions';

        const editBtn = createTextButton('Edit', false, () => loadBrokerIntoForm(brk));
        const delBtn = createTextButton('Delete', true, () => removeBrokerProfile(brk));
        actions.append(editBtn, delBtn);

        item.append(meta, actions);
        container.appendChild(item);
    });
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
    document.getElementById('brokerFormTitle').textContent = 'Edit Broker Profile';
    document.getElementById('cfgBrokerName').focus();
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
        defaultQueues: Number(document.getElementById('cfgDefaultQueues').value) || 2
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
