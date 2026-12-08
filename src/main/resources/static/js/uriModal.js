const CORE_ONLY_KEYS = new Set([
    'ha', 'reconnectAttempts', 'initialConnectAttempts', 'retryInterval',
    'retryIntervalMultiplier', 'maxRetryInterval', 'clientFailureCheckPeriod',
    'connectionTTL', 'confirmationWindowSize', 'useTopologyForLoadBalancing',
    'consumerWindowSize', 'producerWindowSize', 'blockOnDurableSend',
    'blockOnNonDurableSend', 'blockOnAcknowledge', 'sslEnabled', 'tcpNoDelay'
]);

const DEFAULT_STATE = {
    enabled: false,
    haEnabled: false,
    additionalNodes: '',
    initialConnectAttempts: '',
    reconnectAttempts: '',
    retryIntervalMs: '',
    retryIntervalMultiplier: '',
    maxRetryIntervalMs: '',
    clientFailureCheckPeriodMs: '',
    connectionTtlMs: '',
    confirmationWindowSize: '',
    topologyDiscovery: 'true',
    randomizeNodes: 'false',
    sendMode: 'DEFAULT',
    consumerWindowSize: '',
    producerWindowSize: '',
    amqpPrefetch: '',
    asyncAcks: 'false',
    tcpNoDelay: '',
    verifyHost: '',
    customParams: ''
};

const PRODUCTION_GUIDANCE_PRESET = {
    enabled: true,
    haEnabled: true,
    initialConnectAttempts: '5',
    reconnectAttempts: '-1',
    retryIntervalMs: '1000',
    retryIntervalMultiplier: '2.0',
    maxRetryIntervalMs: '30000',
    clientFailureCheckPeriodMs: '15000',
    connectionTtlMs: '60000',
    confirmationWindowSize: '1048576'
};

const MODAL_FIELD_SUFFIXES = [
    'HaEnabled', 'AdditionalNodes', 'InitialConnectAttempts', 'ReconnectAttempts',
    'RetryInterval', 'RetryMultiplier', 'MaxRetryInterval', 'FailureCheckPeriod',
    'ConnectionTtl', 'ConfirmationWindow', 'TopologyDiscovery', 'RandomizeNodes',
    'ConsumerWindow', 'ProducerWindow', 'AmqpPrefetch', 'SendMode',
    'AsyncAcks', 'TcpNoDelay', 'VerifyHost', 'CustomParams'
];

let benchmarkState = { ...DEFAULT_STATE };
let settingsState = { ...DEFAULT_STATE };
let modalContext = 'benchmark'; // 'benchmark' | 'settings'
let settingsBound = false;

export function initUriModal() {
    const on = (id, evt, fn) => {
        const el = document.getElementById(id);
        if (el) el.addEventListener(evt, fn);
    };

    on('uriTuningEnabled', 'change', e => handleInlineCheckboxToggle('benchmark', e));
    on('btnConfigUri', 'click', () => openUriModal('benchmark', false));

    on('btnCloseUriModal', 'click', closeUriModal);
    on('btnApplyUriTuning', 'click', applyFromModal);
    on('btnResetUriTuning', 'click', () => {
        populateModalFields({ ...DEFAULT_STATE, enabled: false });
        updateModalLivePreview();
    });
    on('btnUriProdPreset', 'click', () => {
        const current = readModalFields();
        populateModalFields({ ...current, ...PRODUCTION_GUIDANCE_PRESET });
        updateModalLivePreview();
    });
    on('btnCopyEffectiveUri', 'click', copyEffectiveUri);

    on('uriModalActive', 'change', updateModalLivePreview);
    on('uriModalProtocol', 'change', () => {
        const proto = (document.getElementById('uriModalProtocol')?.value || 'CORE').toUpperCase();
        toggleModalProtocolRows(proto === 'CORE');
        updateModalLivePreview();
    });

    MODAL_FIELD_SUFFIXES.forEach(suffix => {
        on(`uri${suffix}`, 'input', updateModalLivePreview);
        on(`uri${suffix}`, 'change', updateModalLivePreview);
    });

    const modal = document.getElementById('uriTuningModal');
    if (modal) {
        modal.addEventListener('click', e => {
            if (e.target === modal) closeUriModal();
        });
    }

    initSettingsUriControls();
    refreshUriPreview();
}

export function initSettingsUriControls() {
    if (settingsBound || !document.getElementById('btnCfgConfigUri')) {
        return;
    }
    settingsBound = true;

    const on = (id, evt, fn) => {
        const el = document.getElementById(id);
        if (el) el.addEventListener(evt, fn);
    };

    on('cfgUriTuningEnabled', 'change', e => handleInlineCheckboxToggle('settings', e));
    on('btnCfgConfigUri', 'click', () => openUriModal('settings', false));
    on('cfgProtocol', 'change', refreshSettingsUriPreview);
    on('cfgBrokerType', 'change', () => setTimeout(refreshSettingsUriPreview, 0));
    on('cfgBrokerUrl', 'input', refreshSettingsUriPreview);

    refreshSettingsUriPreview();
}

export function applyProfileUriTuning(rawTuning) {
    benchmarkState = normalizeState(rawTuning);
    refreshUriPreview();
}

export function setSettingsUriTuningFields(rawTuning) {
    initSettingsUriControls();
    settingsState = normalizeState(rawTuning);
    refreshSettingsUriPreview();
}

export function getSettingsUriTuningPayload() {
    if (!hasAnyConfiguration(settingsState)) {
        return {};
    }
    return serializeState(settingsState);
}

export function getUriTuningConfig() {
    if (!benchmarkState.enabled || !hasAnyConfiguration(benchmarkState)) {
        return { uriTuningEnabled: 'false' };
    }
    const payload = serializeState(benchmarkState);
    delete payload.enabled;
    return {
        uriTuningEnabled: 'true',
        ...payload
    };
}

export function refreshUriPreview() {
    const protocol = document.getElementById('protocol')?.value || 'CORE';
    const brokerUrl = document.getElementById('brokerUrl')?.value || 'tcp://localhost:61616';
    const effectiveState = (benchmarkState.enabled && hasAnyConfiguration(benchmarkState))
        ? benchmarkState
        : DEFAULT_STATE;

    const result = buildClientUri(protocol, brokerUrl, effectiveState);

    const previewEl = document.getElementById('effectiveUriPreview');
    if (previewEl) {
        previewEl.textContent = maskUriSecrets(result.effectiveUri);
    }

    const protoBadge = document.getElementById('effectiveUriProtocolBadge');
    if (protoBadge) {
        const normProto = normalizeProtocol(protocol);
        if (result.haActive) {
            protoBadge.textContent = normProto === 'AMQP' ? 'AMQP • FAILOVER' : `${normProto} • HA`;
        } else {
            protoBadge.textContent = normProto === 'AMQP' ? 'AMQP 1.0' : normProto;
        }
    }

    const warnEl = document.getElementById('effectiveUriWarning');
    if (warnEl) {
        warnEl.textContent = result.warnings[0] || '';
    }

    updateInlineStatus(
        document.getElementById('uriTuningEnabled'),
        document.getElementById('uriTuningBadge'),
        benchmarkState,
        protocol,
        brokerUrl
    );
}

function refreshSettingsUriPreview() {
    const protocol = document.getElementById('cfgProtocol')?.value || 'CORE';
    const brokerUrl = document.getElementById('cfgBrokerUrl')?.value || 'tcp://localhost:61616';
    const effectiveState = (settingsState.enabled && hasAnyConfiguration(settingsState))
        ? settingsState
        : DEFAULT_STATE;

    const result = buildClientUri(protocol, brokerUrl, effectiveState);

    const codeEl = document.getElementById('cfgUriPreviewCode');
    if (codeEl) {
        codeEl.textContent = maskUriSecrets(result.effectiveUri);
    }

    const warnEl = document.getElementById('cfgUriWarning');
    if (warnEl) {
        warnEl.textContent = result.warnings[0] || '';
    }

    updateInlineStatus(
        document.getElementById('cfgUriTuningEnabled'),
        document.getElementById('cfgUriSummaryBadge'),
        settingsState,
        protocol,
        brokerUrl
    );
}

function handleInlineCheckboxToggle(target, event) {
    const stateRef = target === 'settings' ? settingsState : benchmarkState;
    const configured = hasAnyConfiguration(stateRef);

    if (event.target.checked && !configured) {
        event.target.checked = false;
        openUriModal(target, true);
        return;
    }

    stateRef.enabled = Boolean(event.target.checked);
    if (target === 'settings') {
        refreshSettingsUriPreview();
    } else {
        refreshUriPreview();
    }
}

function updateInlineStatus(checkbox, badge, state, protocol, brokerUrl) {
    if (!checkbox || !badge) return;

    const configured = hasAnyConfiguration(state);
    const isActive = Boolean(state.enabled && configured);

    checkbox.checked = isActive;
    badge.classList.remove('active', 'ready');

    if (!configured) {
        badge.textContent = 'Default URI';
        return;
    }

    const summary = summarizeConfiguration(state, protocol, brokerUrl);
    if (isActive) {
        badge.textContent = `Active (${summary})`;
        badge.classList.add('active');
    } else {
        badge.textContent = `Off (${summary})`;
        badge.classList.add('ready');
    }
}

function summarizeConfiguration(state, protocol, brokerUrl) {
    const simulated = buildClientUri(protocol, brokerUrl, { ...state, enabled: true });
    const nodeCount = simulated.endpoints.length;
    const tuned = hasCustomTuning(state, protocol);
    const parts = [];

    if (simulated.haActive) {
        parts.push(nodeCount > 1 ? `HA • ${nodeCount} nodes` : 'HA');
    } else if (nodeCount > 1) {
        parts.push(`${nodeCount} nodes`);
    }
    if (tuned) {
        parts.push(parts.length > 0 ? 'Custom' : 'Custom URI');
    }
    return parts.length > 0 ? parts.join(' • ') : 'Default URI';
}

function openUriModal(target, defaultActiveOnOpen) {
    modalContext = target;
    const isSettings = target === 'settings';
    const sourceProtocolSelect = document.getElementById(isSettings ? 'cfgProtocol' : 'protocol');
    const currentProtocol = sourceProtocolSelect?.value || 'CORE';
    const currentState = isSettings ? settingsState : benchmarkState;

    const tag = document.getElementById('uriModalContextTag');
    if (tag) {
        tag.textContent = isSettings ? 'BROKER PROFILE' : 'BENCHMARK';
    }

    const modalProtoSelect = document.getElementById('uriModalProtocol');
    if (modalProtoSelect && sourceProtocolSelect) {
        modalProtoSelect.replaceChildren();
        Array.from(sourceProtocolSelect.options).forEach(opt => {
            const clone = document.createElement('option');
            clone.value = opt.value;
            clone.textContent = opt.textContent;
            modalProtoSelect.appendChild(clone);
        });
        modalProtoSelect.value = currentProtocol;
    }

    const configured = hasAnyConfiguration(currentState);
    const initialActive = defaultActiveOnOpen ? true : (configured ? currentState.enabled : true);

    toggleModalProtocolRows(currentProtocol.toUpperCase() === 'CORE');
    populateModalFields({ ...currentState, enabled: initialActive });
    updateModalLivePreview();

    document.getElementById('uriTuningModal').hidden = false;
}

function closeUriModal() {
    document.getElementById('uriTuningModal').hidden = true;
}

function applyFromModal() {
    const draft = readModalFields();
    if (!hasAnyConfiguration(draft)) {
        draft.enabled = false;
    }

    const selectedProtocol = document.getElementById('uriModalProtocol')?.value;
    if (modalContext === 'settings') {
        settingsState = draft;
        const cfgProto = document.getElementById('cfgProtocol');
        if (cfgProto && selectedProtocol) {
            cfgProto.value = selectedProtocol;
        }
        closeUriModal();
        refreshSettingsUriPreview();
    } else {
        benchmarkState = draft;
        const mainProto = document.getElementById('protocol');
        if (mainProto && selectedProtocol) {
            mainProto.value = selectedProtocol;
        }
        closeUriModal();
        refreshUriPreview();
    }
}

function toggleModalProtocolRows(isCore) {
    const setHidden = (id, hidden) => {
        const el = document.getElementById(id);
        if (el) el.hidden = hidden;
    };
    setHidden('rowCoreFailureCheck', !isCore);
    setHidden('rowCoreConfirmationWindow', !isCore);
    setHidden('rowCoreTopology', !isCore);
    setHidden('rowCoreConsumerWindow', !isCore);
    setHidden('rowCoreProducerWindow', !isCore);
    setHidden('rowAmqpRandomize', isCore);
    setHidden('rowAmqpPrefetch', isCore);
}

function populateModalFields(state) {
    const setVal = (suffix, val) => {
        const el = document.getElementById(`uri${suffix}`);
        if (el) el.value = val ?? '';
    };
    const activeEl = document.getElementById('uriModalActive');
    if (activeEl) activeEl.checked = Boolean(state.enabled);

    const haEl = document.getElementById('uriHaEnabled');
    if (haEl) haEl.checked = Boolean(state.haEnabled);

    setVal('AdditionalNodes', state.additionalNodes);
    setVal('InitialConnectAttempts', state.initialConnectAttempts);
    setVal('ReconnectAttempts', state.reconnectAttempts);
    setVal('RetryInterval', state.retryIntervalMs);
    setVal('RetryMultiplier', state.retryIntervalMultiplier);
    setVal('MaxRetryInterval', state.maxRetryIntervalMs);
    setVal('FailureCheckPeriod', state.clientFailureCheckPeriodMs);
    setVal('ConnectionTtl', state.connectionTtlMs);
    setVal('ConfirmationWindow', state.confirmationWindowSize);
    setVal('TopologyDiscovery', state.topologyDiscovery || 'true');
    setVal('RandomizeNodes', state.randomizeNodes || 'false');
    setVal('ConsumerWindow', state.consumerWindowSize);
    setVal('ProducerWindow', state.producerWindowSize);
    setVal('AmqpPrefetch', state.amqpPrefetch);
    setVal('SendMode', state.sendMode || 'DEFAULT');
    setVal('AsyncAcks', state.asyncAcks || 'false');
    setVal('TcpNoDelay', state.tcpNoDelay);
    setVal('VerifyHost', state.verifyHost);
    setVal('CustomParams', state.customParams);
}

function readModalFields() {
    const val = suffix => (document.getElementById(`uri${suffix}`)?.value ?? '').trim();
    return {
        enabled: Boolean(document.getElementById('uriModalActive')?.checked),
        haEnabled: Boolean(document.getElementById('uriHaEnabled')?.checked),
        additionalNodes: val('AdditionalNodes'),
        initialConnectAttempts: val('InitialConnectAttempts'),
        reconnectAttempts: val('ReconnectAttempts'),
        retryIntervalMs: val('RetryInterval'),
        retryIntervalMultiplier: val('RetryMultiplier'),
        maxRetryIntervalMs: val('MaxRetryInterval'),
        clientFailureCheckPeriodMs: val('FailureCheckPeriod'),
        connectionTtlMs: val('ConnectionTtl'),
        confirmationWindowSize: val('ConfirmationWindow'),
        topologyDiscovery: val('TopologyDiscovery') || 'true',
        randomizeNodes: val('RandomizeNodes') || 'false',
        consumerWindowSize: val('ConsumerWindow'),
        producerWindowSize: val('ProducerWindow'),
        amqpPrefetch: val('AmqpPrefetch'),
        sendMode: val('SendMode') || 'DEFAULT',
        asyncAcks: val('AsyncAcks') || 'false',
        tcpNoDelay: val('TcpNoDelay'),
        verifyHost: val('VerifyHost'),
        customParams: val('CustomParams')
    };
}

function updateModalLivePreview() {
    const isSettings = modalContext === 'settings';
    const protocol = document.getElementById('uriModalProtocol')?.value
        || document.getElementById(isSettings ? 'cfgProtocol' : 'protocol')?.value
        || 'CORE';
    const brokerUrl = document.getElementById(isSettings ? 'cfgBrokerUrl' : 'brokerUrl')?.value
        || 'tcp://localhost:61616';

    const draft = readModalFields();
    const effective = (draft.enabled && hasAnyConfiguration(draft)) ? draft : DEFAULT_STATE;
    const built = buildClientUri(protocol, brokerUrl, effective);

    document.getElementById('uriModalPreviewCode').textContent = maskUriSecrets(built.effectiveUri);
    document.getElementById('uriModalWarning').textContent = built.warnings[0] || '';
}

async function copyEffectiveUri() {
    const code = document.getElementById('effectiveUriPreview')?.textContent || '';
    const btn = document.getElementById('btnCopyEffectiveUri');
    if (!code || !navigator.clipboard) return;
    try {
        await navigator.clipboard.writeText(code);
        if (btn) {
            btn.textContent = 'Copied!';
            setTimeout(() => { btn.textContent = 'Copy'; }, 1400);
        }
    } catch {
        // Ignore clipboard errors
    }
}

function normalizeState(raw) {
    if (!raw || typeof raw !== 'object') {
        return { ...DEFAULT_STATE };
    }
    const str = key => (raw[key] !== undefined && raw[key] !== null) ? String(raw[key]).trim() : '';
    const normalized = {
        enabled: false,
        haEnabled: String(raw.haEnabled).toLowerCase() === 'true',
        additionalNodes: str('additionalNodes'),
        initialConnectAttempts: str('initialConnectAttempts'),
        reconnectAttempts: str('reconnectAttempts'),
        retryIntervalMs: str('retryIntervalMs'),
        retryIntervalMultiplier: str('retryIntervalMultiplier'),
        maxRetryIntervalMs: str('maxRetryIntervalMs'),
        clientFailureCheckPeriodMs: str('clientFailureCheckPeriodMs'),
        connectionTtlMs: str('connectionTtlMs'),
        confirmationWindowSize: str('confirmationWindowSize'),
        topologyDiscovery: str('topologyDiscovery') || 'true',
        randomizeNodes: str('randomizeNodes') || 'false',
        sendMode: str('sendMode') || 'DEFAULT',
        consumerWindowSize: str('consumerWindowSize'),
        producerWindowSize: str('producerWindowSize'),
        amqpPrefetch: str('amqpPrefetch'),
        asyncAcks: str('asyncAcks') || 'false',
        tcpNoDelay: str('tcpNoDelay'),
        verifyHost: str('verifyHost'),
        customParams: str('customParams')
    };

    const configured = hasAnyConfiguration(normalized);
    if (raw.enabled !== undefined && raw.enabled !== null && String(raw.enabled).trim() !== '') {
        normalized.enabled = configured && String(raw.enabled).toLowerCase() !== 'false';
    } else {
        normalized.enabled = configured;
    }
    return normalized;
}

function serializeState(state) {
    return {
        enabled: String(Boolean(state.enabled && hasAnyConfiguration(state))),
        haEnabled: String(Boolean(state.haEnabled)),
        additionalNodes: state.additionalNodes || '',
        initialConnectAttempts: state.initialConnectAttempts || '',
        reconnectAttempts: state.reconnectAttempts || '',
        retryIntervalMs: state.retryIntervalMs || '',
        retryIntervalMultiplier: state.retryIntervalMultiplier || '',
        maxRetryIntervalMs: state.maxRetryIntervalMs || '',
        clientFailureCheckPeriodMs: state.clientFailureCheckPeriodMs || '',
        connectionTtlMs: state.connectionTtlMs || '',
        confirmationWindowSize: state.confirmationWindowSize || '',
        topologyDiscovery: state.topologyDiscovery || 'true',
        randomizeNodes: state.randomizeNodes || 'false',
        sendMode: state.sendMode || 'DEFAULT',
        consumerWindowSize: state.consumerWindowSize || '',
        producerWindowSize: state.producerWindowSize || '',
        amqpPrefetch: state.amqpPrefetch || '',
        asyncAcks: state.asyncAcks || 'false',
        tcpNoDelay: state.tcpNoDelay || '',
        verifyHost: state.verifyHost || '',
        customParams: state.customParams || ''
    };
}

function hasAnyConfiguration(state) {
    if (!state) return false;
    return Boolean(state.haEnabled)
        || Boolean(state.additionalNodes)
        || hasCustomTuning(state, 'CORE')
        || hasCustomTuning(state, 'AMQP');
}

function hasCustomTuning(state, protocol) {
    const isCore = (protocol || 'CORE').toUpperCase() === 'CORE';
    return Boolean(state.initialConnectAttempts)
        || Boolean(state.reconnectAttempts)
        || Boolean(state.retryIntervalMs)
        || Boolean(state.retryIntervalMultiplier)
        || Boolean(state.maxRetryIntervalMs)
        || state.sendMode !== 'DEFAULT'
        || state.asyncAcks === 'true'
        || Boolean(state.tcpNoDelay)
        || state.verifyHost === 'false'
        || Boolean(state.customParams)
        || (isCore && (
            Boolean(state.clientFailureCheckPeriodMs)
            || Boolean(state.connectionTtlMs)
            || Boolean(state.confirmationWindowSize)
            || Boolean(state.consumerWindowSize)
            || Boolean(state.producerWindowSize)
            || state.topologyDiscovery === 'false'
        ))
        || (!isCore && (Boolean(state.amqpPrefetch) || state.randomizeNodes === 'true'));
}

function buildClientUri(rawProtocol, rawBrokerUrl, state) {
    const protocol = normalizeProtocol(rawProtocol);
    const unwrapped = unwrapBrokerInput(rawBrokerUrl);
    const existingParams = parseQuery(unwrapped.outerQuery);
    let anyTls = String(existingParams.get('sslEnabled') || '').toLowerCase() === 'true';

    const candidates = [
        ...splitTokens(unwrapped.endpointsPart),
        ...splitTokens(state.additionalNodes)
    ];
    if (candidates.length === 0) {
        candidates.push(protocol === 'AMQP' ? 'amqp://localhost:5672' : 'tcp://localhost:61616');
    }

    const endpointSet = new Set();
    candidates.forEach(token => {
        const ep = normalizeEndpoint(token, protocol, existingParams);
        if (ep) {
            endpointSet.add(ep.uri);
            if (ep.tls) anyTls = true;
        }
    });
    const endpoints = Array.from(endpointSet);
    const warnings = [];

    if (protocol === 'AMQP') {
        const hasRecoveryOverride = (state.reconnectAttempts !== '' && state.reconnectAttempts !== '0')
            || (positiveInt(state.initialConnectAttempts) && Number.parseInt(state.initialConnectAttempts, 10) > 1);
        const useFailover = Boolean(state.haEnabled || unwrapped.hadFailover || endpoints.length > 1 || hasRecoveryOverride);

        if (state.haEnabled && endpoints.length === 1) {
            warnings.push('Add a backup node for multi-broker AMQP failover');
        }

        const params = new Map();
        for (const [k, v] of existingParams.entries()) {
            if (!CORE_ONLY_KEYS.has(k) && k !== 'verifyHost') {
                if (!useFailover && k.startsWith('failover.nested.')) {
                    params.set(k.slice('failover.nested.'.length), v);
                } else if (useFailover || !k.startsWith('failover.')) {
                    params.set(k, v);
                }
            }
        }
        if (useFailover) {
            params.set('failover.maxReconnectAttempts', state.reconnectAttempts !== '' ? state.reconnectAttempts : '-1');
            params.set('failover.startupMaxReconnectAttempts', state.initialConnectAttempts !== '' ? state.initialConnectAttempts : '5');
            if (positiveInt(state.retryIntervalMs)) params.set('failover.reconnectDelay', state.retryIntervalMs);
            const mult = parsePositiveFloat(state.retryIntervalMultiplier);
            if (mult !== null) {
                if (mult <= 1.0) {
                    params.set('failover.useReconnectBackOff', 'false');
                } else {
                    params.set('failover.useReconnectBackOff', 'true');
                    params.set('failover.reconnectBackOffMultiplier', formatDouble(mult));
                }
            }
            if (positiveInt(state.maxRetryIntervalMs)) params.set('failover.maxReconnectDelay', state.maxRetryIntervalMs);
            if (state.randomizeNodes === 'true') params.set('failover.randomize', 'true');
        }
        if (state.sendMode === 'FORCE_ASYNC') {
            params.set('jms.forceAsyncSend', 'true');
            params.delete('jms.forceSyncSend');
        } else if (state.sendMode === 'FORCE_SYNC') {
            params.set('jms.forceSyncSend', 'true');
            params.delete('jms.forceAsyncSend');
        }
        if (state.asyncAcks === 'true') params.set('jms.forceAsyncAcks', 'true');
        if (state.amqpPrefetch !== '') params.set('jms.prefetchPolicy.all', state.amqpPrefetch);
        if (state.tcpNoDelay !== '') params.set('transport.tcpNoDelay', state.tcpNoDelay);
        if (state.verifyHost === 'false') params.set('transport.verifyHost', 'false');

        mergeCustom(params, state.customParams);
        if (!Array.from(params.keys()).some(k => k.toLowerCase() === 'jms.closetimeout')) {
            params.set('jms.closeTimeout', '5000');
        }

        const finalParams = new Map();
        for (const [k, v] of params.entries()) {
            if (useFailover && (k.startsWith('transport.') || k.startsWith('amqp.'))) {
                finalParams.set(`failover.nested.${k}`, v);
            } else {
                finalParams.set(k, v);
            }
        }
        const base = useFailover ? `failover:(${endpoints.join(',')})` : endpoints[0];
        return { effectiveUri: formatQuery(base, finalParams), endpoints, haActive: useFailover, warnings };
    }

    if (protocol === 'OPENWIRE') {
        const useFailover = Boolean(state.haEnabled || unwrapped.hadFailover || endpoints.length > 1);
        const params = new Map();
        for (const [k, v] of existingParams.entries()) {
            if (!CORE_ONLY_KEYS.has(k) && !k.startsWith('failover.') && !k.startsWith('amqp.')) {
                params.set(k, v);
            }
        }
        if (useFailover) {
            params.set('maxReconnectAttempts', state.reconnectAttempts !== '' ? state.reconnectAttempts : '-1');
            params.set('startupMaxReconnectAttempts', state.initialConnectAttempts !== '' ? state.initialConnectAttempts : '5');
            if (positiveInt(state.retryIntervalMs)) params.set('initialReconnectDelay', state.retryIntervalMs);
            const mult = parsePositiveFloat(state.retryIntervalMultiplier);
            if (mult !== null && mult > 1.0) {
                params.set('useExponentialBackOff', 'true');
                params.set('backOffMultiplier', formatDouble(mult));
            }
            if (positiveInt(state.maxRetryIntervalMs)) params.set('maxReconnectDelay', state.maxRetryIntervalMs);
            params.set('randomize', state.randomizeNodes === 'true' ? 'true' : 'false');
        }
        if (state.sendMode === 'FORCE_ASYNC') params.set('jms.useAsyncSend', 'true');
        else if (state.sendMode === 'FORCE_SYNC') params.set('jms.alwaysSyncSend', 'true');
        if (state.asyncAcks === 'true') params.set('jms.sendAcksAsync', 'true');
        if (state.amqpPrefetch !== '') params.set('jms.prefetchPolicy.all', state.amqpPrefetch);
        mergeCustom(params, state.customParams);

        const base = useFailover ? `failover:(${endpoints.join(',')})` : endpoints[0];
        return { effectiveUri: formatQuery(base, params), endpoints, haActive: useFailover, warnings };
    }

    // Default: Artemis CORE
    const params = new Map();
    for (const [k, v] of existingParams.entries()) {
        if (!k.startsWith('jms.') && !k.startsWith('failover.') && !k.startsWith('transport.') && !k.startsWith('amqp.')) {
            params.set(k, v);
        }
    }
    const multiNode = endpoints.length > 1;
    const haActive = Boolean(state.haEnabled || unwrapped.hadHa);

    if (anyTls) params.set('sslEnabled', 'true');
    if (haActive) params.set('ha', 'true');

    if (state.reconnectAttempts !== '') {
        params.set('reconnectAttempts', state.reconnectAttempts);
    } else if (haActive) {
        params.set('reconnectAttempts', '-1');
    }

    if (state.initialConnectAttempts !== '') {
        params.set('initialConnectAttempts', state.initialConnectAttempts);
    } else if (haActive || (multiNode && state.reconnectAttempts !== '' && state.reconnectAttempts !== '0')) {
        params.set('initialConnectAttempts', '5');
    }

    if (positiveInt(state.retryIntervalMs)) params.set('retryInterval', state.retryIntervalMs);
    const mult = parsePositiveFloat(state.retryIntervalMultiplier);
    if (mult !== null) params.set('retryIntervalMultiplier', formatDouble(mult));
    if (positiveInt(state.maxRetryIntervalMs)) params.set('maxRetryInterval', state.maxRetryIntervalMs);

    if (nonZeroInt(state.clientFailureCheckPeriodMs)) params.set('clientFailureCheckPeriod', state.clientFailureCheckPeriodMs);
    if (nonZeroInt(state.connectionTtlMs)) params.set('connectionTTL', state.connectionTtlMs);
    if (state.confirmationWindowSize !== '') params.set('confirmationWindowSize', state.confirmationWindowSize);

    if (state.clientFailureCheckPeriodMs !== '' || state.connectionTtlMs !== '') {
        const checkMs = state.clientFailureCheckPeriodMs !== '' ? Number.parseInt(state.clientFailureCheckPeriodMs, 10) : 30000;
        const ttlMs = state.connectionTtlMs !== '' ? Number.parseInt(state.connectionTtlMs, 10) : 60000;
        if (checkMs > 0 && ttlMs > 0 && ttlMs < checkMs * 2) {
            warnings.push(`connectionTTL (${ttlMs} ms) should be >= 2x clientFailureCheckPeriod (${checkMs} ms)`);
        }
    }
    if (positiveInt(state.confirmationWindowSize) && !haActive && (state.reconnectAttempts === '' || state.reconnectAttempts === '0')) {
        warnings.push('Set reconnectAttempts (-1 or 15..30) to use confirmationWindowSize reattachment');
    }

    if (state.topologyDiscovery === 'false') params.set('useTopologyForLoadBalancing', 'false');
    if (state.sendMode === 'FORCE_ASYNC') {
        params.set('blockOnDurableSend', 'false');
        params.set('blockOnNonDurableSend', 'false');
    } else if (state.sendMode === 'FORCE_SYNC') {
        params.set('blockOnDurableSend', 'true');
        params.set('blockOnNonDurableSend', 'true');
    }
    if (state.asyncAcks === 'true') params.set('blockOnAcknowledge', 'false');
    if (state.consumerWindowSize !== '') params.set('consumerWindowSize', state.consumerWindowSize);
    if (state.producerWindowSize !== '') params.set('producerWindowSize', state.producerWindowSize);
    if (state.tcpNoDelay !== '') params.set('tcpNoDelay', state.tcpNoDelay);
    if (state.verifyHost === 'false') params.set('verifyHost', 'false');

    mergeCustom(params, state.customParams);
    const base = multiNode ? `(${endpoints.join(',')})` : endpoints[0];
    return { effectiveUri: formatQuery(base, params), endpoints, haActive, warnings };
}

function unwrapBrokerInput(raw) {
    const trimmed = (raw || '').trim();
    if (!trimmed) return { endpointsPart: '', outerQuery: '', hadFailover: false, hadHa: false };

    if (trimmed.toLowerCase().startsWith('failover:(')) {
        const close = trimmed.lastIndexOf(')');
        if (close > 10) {
            const inner = trimmed.slice(10, close);
            const tail = trimmed.slice(close + 1).trim();
            return { endpointsPart: inner, outerQuery: tail.startsWith('?') ? tail.slice(1) : '', hadFailover: true, hadHa: true };
        }
    }
    if (trimmed.startsWith('(')) {
        const close = trimmed.lastIndexOf(')');
        if (close > 1) {
            const inner = trimmed.slice(1, close);
            const tail = trimmed.slice(close + 1).trim();
            const q = tail.startsWith('?') ? tail.slice(1) : '';
            return { endpointsPart: inner, outerQuery: q, hadFailover: false, hadHa: q.toLowerCase().includes('ha=true') };
        }
    }
    if (!trimmed.includes(',')) {
        const qIdx = trimmed.indexOf('?');
        if (qIdx >= 0) {
            const q = trimmed.slice(qIdx + 1);
            return { endpointsPart: trimmed.slice(0, qIdx), outerQuery: q, hadFailover: false, hadHa: q.toLowerCase().includes('ha=true') };
        }
    }
    return { endpointsPart: trimmed, outerQuery: '', hadFailover: false, hadHa: false };
}

function normalizeEndpoint(rawToken, protocol, outerParams) {
    let token = (rawToken || '').trim();
    if (!token) return null;

    const qIdx = token.indexOf('?');
    if (qIdx >= 0) {
        for (const [k, v] of parseQuery(token.slice(qIdx + 1)).entries()) {
            if (!outerParams.has(k)) outerParams.set(k, v);
        }
        token = token.slice(0, qIdx).trim();
    }
    token = token.replace(/\/+$/, '');
    if (!token) return null;

    let rawScheme = '';
    let authority = token;
    const sIdx = token.indexOf('://');
    if (sIdx > 0) {
        rawScheme = token.slice(0, sIdx).toLowerCase();
        authority = token.slice(sIdx + 3).trim();
    }
    if (!authority) return null;
    if (rawScheme === 'vm' && protocol !== 'AMQP') {
        return { uri: `vm://${authority}`, tls: false };
    }

    const tls = rawScheme === 'ssl' || rawScheme === 'amqps' || rawScheme === 'amqpwss' || rawScheme === 'wss';
    const targetScheme = protocol === 'AMQP' ? (tls ? 'amqps' : 'amqp') : (protocol === 'OPENWIRE' ? (tls ? 'ssl' : 'tcp') : 'tcp');

    let hasPort = false;
    if (authority.startsWith('[')) {
        const cb = authority.indexOf(']');
        hasPort = cb > 0 && authority[cb + 1] === ':';
    } else {
        const col = authority.lastIndexOf(':');
        hasPort = col > 0 && col < authority.length - 1;
    }
    const defaultPort = protocol === 'AMQP' ? (tls ? 5671 : 5672) : 61616;
    const hostPort = hasPort ? authority : `${authority}:${defaultPort}`;
    return { uri: `${targetScheme}://${hostPort}`, tls };
}

function parseQuery(q) {
    const map = new Map();
    if (!q) return map;
    q.split(/[&;]/).forEach(part => {
        const t = part.trim();
        const eq = t.indexOf('=');
        if (eq > 0) {
            const k = t.slice(0, eq).trim();
            const v = t.slice(eq + 1).trim();
            if (k) map.set(k, v);
        }
    });
    return map;
}

function mergeCustom(target, rawCustom) {
    if (!rawCustom) return;
    const cleaned = rawCustom.startsWith('?') ? rawCustom.slice(1) : rawCustom;
    for (const [k, v] of parseQuery(cleaned).entries()) {
        target.set(k, v);
    }
}

function formatQuery(base, params) {
    if (params.size === 0) return base;
    const pairs = [];
    for (const [k, v] of params.entries()) {
        pairs.push(`${k}=${v}`);
    }
    return `${base}?${pairs.join('&')}`;
}

function splitTokens(raw) {
    if (!raw) return [];
    return raw.split(/[,\r\n]+/).map(s => s.trim()).filter(Boolean);
}

function positiveInt(val) {
    const n = Number.parseInt(val, 10);
    return !Number.isNaN(n) && n > 0;
}

function nonZeroInt(val) {
    const n = Number.parseInt(val, 10);
    return !Number.isNaN(n) && n !== 0;
}

function parsePositiveFloat(val) {
    if (val === undefined || val === null || String(val).trim() === '') return null;
    const n = Number.parseFloat(val);
    return (!Number.isNaN(n) && n > 0) ? n : null;
}

function formatDouble(num) {
    return Number.isInteger(num) ? num.toFixed(1) : String(num);
}

function normalizeProtocol(raw) {
    const p = (raw || 'CORE').trim().toUpperCase();
    if (p.startsWith('AMQP')) return 'AMQP';
    if (p === 'OPENWIRE') return 'OPENWIRE';
    return 'CORE';
}

function maskUriSecrets(uri) {
    return (uri || '').replace(/(password|passcode|secret|trustStorePassword|keyStorePassword)=([^&;]+)/gi, '$1=***');
}
