import { apiGet, apiPost } from './api.js';

const SAMPLE_ENTERPRISE_XSD = `<?xml version="1.0" encoding="UTF-8"?>
<xs:schema xmlns:xs="http://www.w3.org/2001/XMLSchema"
           xmlns="urn:mqbench:schema:enterprise-envelope:1.0"
           targetNamespace="urn:mqbench:schema:enterprise-envelope:1.0"
           elementFormDefault="qualified"
           attributeFormDefault="unqualified">
  <xs:element name="Message">
    <xs:complexType>
      <xs:sequence>
        <xs:element name="Header">
          <xs:complexType>
            <xs:sequence>
              <xs:element name="MessageId" type="xs:string"/>
              <xs:element name="ConversationId" type="xs:string"/>
              <xs:element name="ReferenceMessageId" type="xs:string" minOccurs="0"/>
              <xs:element name="Operation" type="xs:string"/>
              <xs:element name="Version" type="xs:positiveInteger"/>
              <xs:element name="Sender" type="xs:string"/>
              <xs:element name="Receiver" type="xs:string"/>
              <xs:element name="DestinationAddress" type="xs:string"/>
              <xs:element name="AllowDuplicate" type="xs:boolean" minOccurs="0"/>
              <xs:element name="CreatedAt" type="xs:dateTime"/>
              <xs:element name="Attributes" minOccurs="0">
                <xs:complexType>
                  <xs:sequence>
                    <xs:element name="Attribute" maxOccurs="unbounded">
                      <xs:complexType>
                        <xs:sequence>
                          <xs:element name="Name" type="xs:string"/>
                          <xs:element name="Value" type="xs:string"/>
                        </xs:sequence>
                      </xs:complexType>
                    </xs:element>
                  </xs:sequence>
                </xs:complexType>
              </xs:element>
            </xs:sequence>
          </xs:complexType>
        </xs:element>
        <xs:element name="Body" type="xs:string" minOccurs="0"/>
        <xs:element name="ResultStatus" minOccurs="0">
          <xs:complexType>
            <xs:sequence>
              <xs:element name="Code" type="xs:string"/>
              <xs:element name="ErrorMessage" type="xs:string" minOccurs="0"/>
            </xs:sequence>
          </xs:complexType>
        </xs:element>
      </xs:sequence>
    </xs:complexType>
  </xs:element>
</xs:schema>`;

const GENERATOR_PRESETS = [
    { label: 'UUID (per message)', value: '{{uuid}}' },
    { label: 'Run ID (per run)', value: '{{runId}}' },
    { label: 'ISO-8601 Timestamp', value: '{{timestamp}}' },
    { label: 'ISO Date (YYYY-MM-DD)', value: '{{date}}' },
    { label: 'Sequence # (1, 2, ...)', value: '{{seq}}' },
    { label: 'Epoch Milliseconds', value: '{{epochMs}}' },
    { label: 'Target Queue Name', value: '{{destination}}' },
    { label: 'Auto-pad to Payload Size', value: '{{payload}}' }
];

let savedConfig = {
    enabled: false,
    xsdContent: '',
    rootElement: '',
    jmsFormat: 'TEXT_MESSAGE',
    fieldRules: []
};
let savedSchema = null;

// Modal draft state
let draftSchema = null;
let draftRules = new Map();
let draftRepeatableIndices = new Map();
let sessionTouchedPaths = new Set();
let showOptionalFields = false;
let nextRepeatId = 100;
let previewContextProvider = () => ({ payloadSize: 4096, destination: 'benchmark.q.1' });

export function initEnvelopeModal(getPreviewContextFn) {
    if (typeof getPreviewContextFn === 'function') {
        previewContextProvider = getPreviewContextFn;
    }

    const on = (id, evt, fn) => {
        const el = document.getElementById(id);
        if (el) el.addEventListener(evt, fn);
    };

    on('btnConfigEnvelope', 'click', () => openEnvelopeModal(false));
    on('xmlEnvelopeEnabled', 'change', handleInlineToggle);
    on('btnCloseEnvelopeModal', 'click', closeEnvelopeModal);
    on('btnCancelEnvelope', 'click', closeEnvelopeModal);

    on('btnToggleSchemaEditor', 'click', toggleSchemaEditor);
    on('btnUploadXsd', 'click', () => document.getElementById('envXsdFile')?.click());
    on('envXsdFile', 'change', handleXsdFileUpload);
    on('btnLoadSampleXsd', 'click', () => {
        document.getElementById('envXsdInput').value = SAMPLE_ENTERPRISE_XSD;
        inspectXsdFromTextarea(null);
    });
    on('btnClearXsd', 'click', clearDraftXsd);
    on('btnInspectXsd', 'click', () => inspectXsdFromTextarea(null));

    on('envShowOptional', 'change', e => {
        showOptionalFields = e.target.checked;
        sessionTouchedPaths.clear();
        renderFieldsTable();
    });
    on('envShowJmsCol', 'change', e => {
        document.getElementById('envFieldsTable')?.classList.toggle('hide-jms-col', !e.target.checked);
    });

    on('envRootElement', 'change', e => inspectXsdFromTextarea(e.target.value));
    on('btnPreviewEnvelope', 'click', runEnvelopePreview);
    on('btnTogglePreviewCode', 'click', hidePreview);
    on('btnSaveEnvelope', 'click', saveEnvelopeFromModal);

    const modal = document.getElementById('envelopeModal');
    if (modal) {
        modal.addEventListener('click', e => {
            if (e.target === modal) closeEnvelopeModal();
        });
    }

    refreshSavedEnvelopeFromServer();
}

export function syncEnvelopeState(envelopeCfg) {
    if (!envelopeCfg) return;
    savedConfig = normalizeConfig(envelopeCfg);
    updateInlineIndicator();
}

export function isEnvelopeEnabledForRun() {
    return Boolean(document.getElementById('xmlEnvelopeEnabled')?.checked);
}

async function refreshSavedEnvelopeFromServer() {
    try {
        const data = await apiGet('/api/benchmark/envelope');
        if (!data) return;
        if (data.config) {
            savedConfig = normalizeConfig(data.config);
        }
        savedSchema = data.schema || null;
        updateInlineIndicator();
    } catch (err) {
        console.error('Failed to load XML envelope configuration:', err);
    }
}

async function handleInlineToggle(e) {
    const wantsEnabled = e.target.checked;
    const hasXsd = Boolean(savedConfig.xsdContent && savedConfig.xsdContent.trim());

    if (wantsEnabled && !hasXsd) {
        e.target.checked = false;
        openEnvelopeModal(true);
        return;
    }

    savedConfig = { ...savedConfig, enabled: wantsEnabled };
    updateInlineIndicator();

    try {
        const res = await apiPost('/api/benchmark/envelope/save', savedConfig);
        if (res && !res.ok) {
            const errData = await safeJson(res);
            alert(errData.error || 'Could not update XML envelope status.');
            savedConfig = { ...savedConfig, enabled: !wantsEnabled };
            updateInlineIndicator();
        }
    } catch (err) {
        console.error('Failed to toggle XML envelope:', err);
    }
}

function updateInlineIndicator() {
    const checkbox = document.getElementById('xmlEnvelopeEnabled');
    const badge = document.getElementById('xmlEnvelopeBadge');
    if (!checkbox || !badge) return;

    const hasXsd = Boolean(savedConfig.xsdContent && savedConfig.xsdContent.trim());
    const rootLabel = savedSchema?.selectedRoot || savedConfig.rootElement || 'Schema';

    checkbox.checked = Boolean(savedConfig.enabled && hasXsd);
    badge.classList.remove('active', 'ready', 'invalid');

    if (!hasXsd) {
        badge.textContent = 'Not configured';
    } else if (checkbox.checked) {
        badge.textContent = `Active (<${rootLabel}>)`;
        badge.classList.add('active');
    } else {
        badge.textContent = `Off (<${rootLabel}>)`;
        badge.classList.add('ready');
    }
}

async function openEnvelopeModal(defaultEnableOnOpen) {
    hideBanner();
    hidePreview();
    sessionTouchedPaths.clear();
    showOptionalFields = false;
    document.getElementById('envShowOptional').checked = false;

    if (savedConfig.xsdContent && !savedSchema) {
        await refreshSavedEnvelopeFromServer();
    }

    const hasXsd = Boolean(savedConfig.xsdContent && savedConfig.xsdContent.trim());
    document.getElementById('envXsdInput').value = savedConfig.xsdContent || '';
    document.getElementById('envModalEnabled').checked = defaultEnableOnOpen ? true : (hasXsd ? savedConfig.enabled : true);
    document.getElementById('envJmsFormat').value = savedConfig.jmsFormat || 'TEXT_MESSAGE';

    if (hasXsd && savedSchema) {
        loadDraftIntoUi(savedSchema, savedConfig, true);
    } else {
        draftSchema = null;
        draftRules.clear();
        draftRepeatableIndices.clear();
        document.getElementById('envMappingSection').hidden = true;
        setSchemaEditorVisible(true, false);
    }

    document.getElementById('envelopeModal').hidden = false;
}

function closeEnvelopeModal() {
    document.getElementById('envelopeModal').hidden = true;
    updateInlineIndicator();
}

function toggleSchemaEditor() {
    const editor = document.getElementById('envSchemaEditor');
    setSchemaEditorVisible(editor.hidden, Boolean(draftSchema));
}

function setSchemaEditorVisible(visible, hasLoadedSchema) {
    const summaryBar = document.getElementById('envSchemaSummaryBar');
    const editor = document.getElementById('envSchemaEditor');
    const toggleBtn = document.getElementById('btnToggleSchemaEditor');

    summaryBar.hidden = !hasLoadedSchema;
    editor.hidden = !visible;
    if (toggleBtn) {
        toggleBtn.textContent = visible ? 'Hide XSD' : 'Change XSD';
    }
}

async function handleXsdFileUpload(e) {
    const file = e.target.files?.[0];
    if (!file) return;
    try {
        const text = await file.text();
        document.getElementById('envXsdInput').value = text;
        await inspectXsdFromTextarea(null);
    } catch (err) {
        showBanner('Failed to read .xsd file: ' + err.message, true);
    } finally {
        e.target.value = '';
    }
}

function clearDraftXsd() {
    document.getElementById('envXsdInput').value = '';
    document.getElementById('envModalEnabled').checked = false;
    draftSchema = null;
    draftRules.clear();
    draftRepeatableIndices.clear();
    sessionTouchedPaths.clear();
    document.getElementById('envMappingSection').hidden = true;
    setSchemaEditorVisible(true, false);
    hidePreview();
    hideBanner();
}

async function inspectXsdFromTextarea(preferredRoot) {
    hideBanner();
    hidePreview();
    const xsdContent = document.getElementById('envXsdInput').value.trim();
    if (!xsdContent) {
        showBanner('Please paste or upload an XSD schema first.', true);
        return;
    }

    const existingPayload = draftSchema ? buildDraftConfigPayload() : savedConfig;

    try {
        const res = await apiPost('/api/benchmark/envelope/inspect', {
            xsdContent,
            rootElement: preferredRoot || '',
            existingConfig: existingPayload
        });
        if (!res) return;
        const data = await safeJson(res);
        if (!res.ok) {
            showBanner(data.error || `XSD inspection failed (HTTP ${res.status})`, true);
            return;
        }
        sessionTouchedPaths.clear();
        loadDraftIntoUi(data.schema, normalizeConfig(data.config), true);
    } catch (err) {
        showBanner('Network error while inspecting XSD: ' + err.message, true);
    }
}

function loadDraftIntoUi(schema, config, collapseSchemaEditor) {
    draftSchema = schema;
    draftRules = new Map();
    draftRepeatableIndices = new Map();

    (config.fieldRules || []).forEach(r => {
        draftRules.set(r.path, { ...r });
    });

    hydrateRepeatableIndices(schema.rootNode, schema.rootNode.path);

    const roots = schema.availableRoots || [schema.selectedRoot];
    const rootGroup = document.getElementById('envRootGroup');
    const rootSelect = document.getElementById('envRootElement');
    rootSelect.replaceChildren();
    roots.forEach(rName => {
        const opt = document.createElement('option');
        opt.value = rName;
        opt.textContent = `<${rName}>`;
        rootSelect.appendChild(opt);
    });
    rootSelect.value = schema.selectedRoot;
    rootGroup.hidden = roots.length <= 1;

    const anyMirrored = Array.from(draftRules.values()).some(r => r.enabled && r.mirrorToJmsProperty);
    document.getElementById('envShowJmsCol').checked = anyMirrored;
    document.getElementById('envFieldsTable')?.classList.toggle('hide-jms-col', !anyMirrored);

    document.getElementById('envJmsFormat').value = config.jmsFormat || 'TEXT_MESSAGE';
    const nsInfo = schema.targetNamespace ? ` • ${schema.targetNamespace}` : '';
    document.getElementById('envSchemaMeta').textContent = `<${schema.selectedRoot}>${nsInfo}`;

    setSchemaEditorVisible(!collapseSchemaEditor, true);
    document.getElementById('envMappingSection').hidden = false;
    renderFieldsTable();
}

function hydrateRepeatableIndices(node, instancePath) {
    if (!node.container) return;
    for (const child of node.children || []) {
        const childBase = `${instancePath}/${child.name}`;
        if (isRepeatable(child)) {
            const prefix = `${childBase}[`;
            const found = new Set();
            for (const [path, rule] of draftRules.entries()) {
                if (rule.enabled && path.startsWith(prefix)) {
                    const endIdx = path.indexOf(']', prefix.length);
                    if (endIdx > prefix.length) {
                        const parsed = Number.parseInt(path.slice(prefix.length, endIdx), 10);
                        if (!Number.isNaN(parsed)) found.add(parsed);
                    }
                }
            }
            if (found.size === 0 && child.minOccurs >= 1) {
                for (let i = 0; i < child.minOccurs; i++) {
                    found.add(i);
                    seedInstanceDefaults(child, `${childBase}[${i}]`, true);
                }
            }
            const sorted = Array.from(found).sort((a, b) => a - b);
            draftRepeatableIndices.set(childBase, sorted);
            sorted.forEach(idx => hydrateRepeatableIndices(child, `${childBase}[${idx}]`));
        } else {
            hydrateRepeatableIndices(child, childBase);
        }
    }
}

function seedInstanceDefaults(node, instancePath, parentActive) {
    for (const attr of node.attributes || []) {
        const attrPath = `${instancePath}/@${attr.name}`;
        draftRules.set(attrPath, {
            path: attrPath,
            enabled: Boolean(parentActive && attr.required),
            valueTemplate: attr.suggestedValue || '',
            mirrorToJmsProperty: false,
            jmsPropertyName: ''
        });
    }
    if (node.container) {
        const active = parentActive && node.minOccurs >= 1;
        for (const child of node.children || []) {
            if (!isRepeatable(child)) {
                seedInstanceDefaults(child, `${instancePath}/${child.name}`, active);
            }
        }
    } else {
        draftRules.set(instancePath, {
            path: instancePath,
            enabled: Boolean(parentActive),
            valueTemplate: node.suggestedValue || '',
            mirrorToJmsProperty: false,
            jmsPropertyName: ''
        });
    }
}

function renderFieldsTable() {
    const tbody = document.getElementById('envFieldsTbody');
    tbody.replaceChildren();
    if (!draftSchema?.rootNode) return;

    const hiddenCount = countInactiveOptionals(draftSchema.rootNode, draftSchema.rootNode.path, true, true);
    const countSpan = document.getElementById('envOptionalCount');
    if (countSpan) {
        countSpan.textContent = hiddenCount > 0 ? `(${hiddenCount})` : '';
    }

    renderElementSubtree(tbody, draftSchema.rootNode, draftSchema.rootNode.path, 0, true, true, null);
}

function countInactiveOptionals(node, instancePath, isRoot, ancestorsRequired) {
    let count = 0;
    if (!isRoot && node.container && node.minOccurs === 0
            && (node.attributes || []).length === 0
            && (node.children || []).length > 0
            && (node.children || []).every(isRepeatable)) {
        for (const repChild of node.children) {
            const indices = draftRepeatableIndices.get(`${instancePath}/${repChild.name}`) || [];
            if (indices.length === 0) count++;
        }
        return count;
    }

    if (!isRoot && node.container && node.minOccurs === 0) {
        if (!hasEnabledRuleUnder(instancePath)) {
            return 1;
        }
        for (const child of node.children || []) {
            count += countInactiveOptionals(child, `${instancePath}/${child.name}`, false, false);
        }
        return count;
    }

    if (node.container) {
        for (const attr of node.attributes || []) {
            const attrPath = `${instancePath}/@${attr.name}`;
            const locked = ancestorsRequired && attr.required;
            const rule = getOrCreateRule(attrPath, attr.path, locked, attr.suggestedValue);
            if (!locked && !rule.enabled) count++;
        }
        for (const child of node.children || []) {
            const childBase = `${instancePath}/${child.name}`;
            if (isRepeatable(child)) {
                const indices = draftRepeatableIndices.get(childBase) || [];
                if (indices.length === 0 && child.minOccurs === 0) count++;
            } else {
                const nextReq = ancestorsRequired && child.minOccurs >= 1 && !child.choiceGroupId;
                count += countInactiveOptionals(child, childBase, false, nextReq);
            }
        }
        return count;
    }

    const leafLocked = ancestorsRequired && node.minOccurs >= 1 && !node.choiceGroupId;
    const rule = getOrCreateRule(instancePath, node.path, leafLocked, node.suggestedValue);
    if (!leafLocked && !rule.enabled) {
        return 1;
    }
    for (const attr of node.attributes || []) {
        const attrPath = `${instancePath}/@${attr.name}`;
        const attrLocked = rule.enabled && attr.required;
        const attrRule = getOrCreateRule(attrPath, attr.path, attrLocked, attr.suggestedValue);
        if (!attrLocked && !attrRule.enabled) count++;
    }
    return count;
}

function renderElementSubtree(tbody, node, instancePath, depth, isRoot, ancestorsRequired, removeInstanceFn) {
    // 1. Optional wrapper around repeatable items (e.g. Attributes -> Attribute)
    if (!isRoot && node.container && node.minOccurs === 0
            && (node.attributes || []).length === 0
            && (node.children || []).length > 0
            && (node.children || []).every(isRepeatable)) {
        for (const repChild of node.children) {
            renderRepeatableGroup(tbody, repChild, `${instancePath}/${repChild.name}`, depth);
        }
        return;
    }

    // 2. Optional complex block (e.g. ResultStatus)
    if (!isRoot && node.container && node.minOccurs === 0 && !removeInstanceFn) {
        const blockActive = hasEnabledRuleUnder(instancePath);
        if (!blockActive && !showOptionalFields && !sessionTouchedPaths.has(instancePath)) {
            return;
        }
        tbody.appendChild(buildSectionRow(
            node.name,
            depth,
            blockActive,
            checked => {
                sessionTouchedPaths.add(instancePath);
                toggleOptionalContainer(node, instancePath, checked);
            },
            null
        ));
        if (blockActive) {
            renderNodeAttributesAndChildren(tbody, node, instancePath, depth + 1, true);
        }
        return;
    }

    // 3. Required or repeatable container
    if (node.container) {
        if (!isRoot) {
            tbody.appendChild(buildSectionRow(node.name, depth, null, null, removeInstanceFn));
        }
        renderNodeAttributesAndChildren(tbody, node, instancePath, isRoot ? depth : depth + 1, ancestorsRequired);
        return;
    }

    // 4. Leaf element
    const leafLocked = ancestorsRequired && node.minOccurs >= 1 && !node.choiceGroupId && !removeInstanceFn;
    const rule = getOrCreateRule(instancePath, node.path, leafLocked, node.suggestedValue);
    if (leafLocked) rule.enabled = true;

    const shouldShowLeaf = leafLocked || rule.enabled || showOptionalFields || sessionTouchedPaths.has(instancePath);
    if (!shouldShowLeaf) {
        return;
    }

    tbody.appendChild(buildFieldRow({
        displayName: node.name,
        xsdType: node.xsdType,
        enumValues: node.enumValues || [],
        depth,
        lockedRequired: leafLocked,
        choiceGroupId: node.choiceGroupId,
        parentInstancePath: instancePath.slice(0, instancePath.lastIndexOf('/')),
        rule,
        defaultPropName: node.name,
        removeInstanceFn
    }));

    if (rule.enabled) {
        for (const attr of node.attributes || []) {
            const attrPath = `${instancePath}/@${attr.name}`;
            const attrLocked = attr.required;
            const attrRule = getOrCreateRule(attrPath, attr.path, attrLocked, attr.suggestedValue);
            if (attrLocked) attrRule.enabled = true;

            if (attrLocked || attrRule.enabled || showOptionalFields || sessionTouchedPaths.has(attrPath)) {
                tbody.appendChild(buildFieldRow({
                    displayName: `@${attr.name}`,
                    xsdType: attr.xsdType,
                    enumValues: attr.enumValues || [],
                    depth: depth + 1,
                    lockedRequired: attrLocked,
                    choiceGroupId: null,
                    parentInstancePath: instancePath,
                    rule: attrRule,
                    defaultPropName: attr.name,
                    removeInstanceFn: null
                }));
            }
        }
    }
}

function renderNodeAttributesAndChildren(tbody, node, instancePath, childDepth, ancestorsRequired) {
    for (const attr of node.attributes || []) {
        const attrPath = `${instancePath}/@${attr.name}`;
        const attrLocked = ancestorsRequired && attr.required;
        const attrRule = getOrCreateRule(attrPath, attr.path, attrLocked, attr.suggestedValue);
        if (attrLocked) attrRule.enabled = true;

        if (attrLocked || attrRule.enabled || showOptionalFields || sessionTouchedPaths.has(attrPath)) {
            tbody.appendChild(buildFieldRow({
                displayName: `@${attr.name}`,
                xsdType: attr.xsdType,
                enumValues: attr.enumValues || [],
                depth: childDepth,
                lockedRequired: attrLocked,
                choiceGroupId: null,
                parentInstancePath: instancePath,
                rule: attrRule,
                defaultPropName: attr.name,
                removeInstanceFn: null
            }));
        }
    }

    for (const child of node.children || []) {
        const childBase = `${instancePath}/${child.name}`;
        if (isRepeatable(child)) {
            renderRepeatableGroup(tbody, child, childBase, childDepth);
        } else {
            const nextReq = ancestorsRequired && child.minOccurs >= 1 && !child.choiceGroupId;
            renderElementSubtree(tbody, child, childBase, childDepth, false, nextReq, null);
        }
    }
}

function renderRepeatableGroup(tbody, childNode, childBasePath, depth) {
    const indices = draftRepeatableIndices.get(childBasePath) || [];
    if (indices.length === 0 && childNode.minOccurs === 0 && !showOptionalFields && !sessionTouchedPaths.has(childBasePath)) {
        return;
    }

    const tr = document.createElement('tr');
    tr.className = 'env-section-row';
    const td = document.createElement('td');
    td.colSpan = 4;
    td.style.paddingLeft = `${10 + depth * 14}px`;

    const bar = document.createElement('div');
    bar.className = 'env-section-bar';

    const title = document.createElement('span');
    title.className = 'env-section-label';
    title.textContent = `${childNode.name} (${indices.length})`;

    const addBtn = document.createElement('button');
    addBtn.type = 'button';
    addBtn.className = 'btn-secondary-sm';
    addBtn.textContent = `+ Add ${childNode.name}`;
    if (childNode.maxOccurs !== -1 && indices.length >= childNode.maxOccurs) {
        addBtn.disabled = true;
    }
    addBtn.addEventListener('click', () => {
        sessionTouchedPaths.add(childBasePath);
        const newIdx = ++nextRepeatId;
        draftRepeatableIndices.set(childBasePath, [...indices, newIdx]);
        seedInstanceDefaults(childNode, `${childBasePath}[${newIdx}]`, true);
        renderFieldsTable();
    });

    bar.append(title, addBtn);
    td.appendChild(bar);
    tr.appendChild(td);
    tbody.appendChild(tr);

    indices.forEach((idx, pos) => {
        const itemPath = `${childBasePath}[${idx}]`;
        const canRemove = indices.length > childNode.minOccurs;
        const removeFn = canRemove ? () => {
            sessionTouchedPaths.add(childBasePath);
            draftRepeatableIndices.set(childBasePath, indices.filter(v => v !== idx));
            deleteRulesWithPrefix(itemPath);
            renderFieldsTable();
        } : null;

        const displayNode = { ...childNode, name: `${childNode.name} #${pos + 1}` };
        renderElementSubtree(tbody, displayNode, itemPath, depth + 1, false, true, removeFn);
    });
}

function buildSectionRow(name, depth, toggleState, onToggle, removeInstanceFn) {
    const tr = document.createElement('tr');
    tr.className = 'env-section-row';

    const td = document.createElement('td');
    td.colSpan = 4;
    td.style.paddingLeft = `${10 + depth * 14}px`;

    const bar = document.createElement('div');
    bar.className = 'env-section-bar';

    const left = document.createElement('label');
    left.className = 'env-section-label';

    if (typeof toggleState === 'boolean' && onToggle) {
        const cb = document.createElement('input');
        cb.type = 'checkbox';
        cb.checked = toggleState;
        cb.addEventListener('change', e => onToggle(e.target.checked));
        left.appendChild(cb);
        left.style.cursor = 'pointer';
    }

    const titleSpan = document.createElement('span');
    titleSpan.textContent = name;
    left.appendChild(titleSpan);
    bar.appendChild(left);

    if (removeInstanceFn) {
        const rmBtn = document.createElement('button');
        rmBtn.type = 'button';
        rmBtn.className = 'btn-link-sm';
        rmBtn.textContent = 'Remove';
        rmBtn.addEventListener('click', removeInstanceFn);
        bar.appendChild(rmBtn);
    }

    td.appendChild(bar);
    tr.appendChild(td);
    return tr;
}

function buildFieldRow({
    displayName,
    xsdType,
    enumValues,
    depth,
    lockedRequired,
    choiceGroupId,
    parentInstancePath,
    rule,
    defaultPropName,
    removeInstanceFn
}) {
    const tr = document.createElement('tr');
    if (!rule.enabled) tr.classList.add('row-disabled');

    // Column 1: Subtle lock check for required fields, interactive checkbox for optional
    const tdUse = document.createElement('td');
    tdUse.className = 'col-use';
    if (lockedRequired) {
        const lockSpan = document.createElement('span');
        lockSpan.className = 'env-lock-check';
        lockSpan.title = 'Required by XSD';
        lockSpan.innerHTML = `<svg class="icon icon-sm" viewBox="0 0 24 24" aria-hidden="true"><polyline points="20 6 9 17 4 12"/></svg>`;
        tdUse.appendChild(lockSpan);
    } else {
        const cbUse = document.createElement('input');
        cbUse.type = 'checkbox';
        cbUse.checked = Boolean(rule.enabled);
        cbUse.addEventListener('change', e => {
            sessionTouchedPaths.add(rule.path);
            rule.enabled = e.target.checked;
            if (rule.enabled && choiceGroupId) {
                disableSiblingChoices(parentInstancePath, choiceGroupId, rule.path);
            }
            renderFieldsTable();
        });
        tdUse.appendChild(cbUse);
    }

    // Column 2: Clean field name + subtle muted datatype
    const tdField = document.createElement('td');
    tdField.className = 'col-field';
    tdField.style.paddingLeft = `${10 + depth * 14}px`;

    const fieldCell = document.createElement('div');
    fieldCell.className = 'env-field-cell';

    const nameSpan = document.createElement('span');
    nameSpan.className = 'env-field-name';
    nameSpan.textContent = displayName;

    const typeSpan = document.createElement('span');
    typeSpan.className = 'env-type-subtle';
    typeSpan.textContent = (xsdType || 'xs:string').replace(/^xs:/, '');

    fieldCell.append(nameSpan, typeSpan);
    tdField.appendChild(fieldCell);

    // Column 3: Combined Generator / Value control (or calm "— omitted —" when inactive)
    const tdVal = document.createElement('td');
    tdVal.className = 'col-val';

    if (!rule.enabled) {
        const omitted = document.createElement('span');
        omitted.className = 'env-omitted-label';
        omitted.textContent = '— omitted —';
        tdVal.appendChild(omitted);
    } else {
        const combo = document.createElement('div');
        combo.className = 'env-val-combo';

        const presetSelect = document.createElement('select');
        const customOpt = document.createElement('option');
        customOpt.value = '__custom__';
        customOpt.textContent = 'Fixed / Custom value';
        presetSelect.appendChild(customOpt);

        if (xsdType === 'xs:boolean') {
            ['false', 'true'].forEach(boolVal => {
                const o = document.createElement('option');
                o.value = boolVal;
                o.textContent = `Boolean: ${boolVal}`;
                presetSelect.appendChild(o);
            });
        }

        enumValues.forEach(ev => {
            const o = document.createElement('option');
            o.value = ev;
            o.textContent = `Enum: ${ev}`;
            presetSelect.appendChild(o);
        });

        GENERATOR_PRESETS.forEach(p => {
            const o = document.createElement('option');
            o.value = p.value;
            o.textContent = p.label;
            presetSelect.appendChild(o);
        });

        const valInput = document.createElement('input');
        valInput.type = 'text';
        valInput.value = rule.valueTemplate ?? '';
        valInput.placeholder = 'Fixed text or {{seq}}...';

        const isKnownPreset = Array.from(presetSelect.options)
            .some(o => o.value !== '__custom__' && o.value === valInput.value);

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

        combo.append(presetSelect, valInput);
        if (removeInstanceFn) {
            const rmBtn = document.createElement('button');
            rmBtn.type = 'button';
            rmBtn.className = 'btn-secondary-sm';
            rmBtn.textContent = '✕';
            rmBtn.title = 'Remove item';
            rmBtn.addEventListener('click', removeInstanceFn);
            combo.appendChild(rmBtn);
        }
        tdVal.appendChild(combo);
    }

    // Column 4: Optional JMS Header mapping (hidden unless JMS toggle is checked)
    const tdJms = document.createElement('td');
    tdJms.className = 'col-jms';
    if (rule.enabled) {
        const jmsWrap = document.createElement('div');
        jmsWrap.className = 'env-jms-cell';

        const cbJms = document.createElement('input');
        cbJms.type = 'checkbox';
        cbJms.checked = Boolean(rule.mirrorToJmsProperty);

        const propInput = document.createElement('input');
        propInput.type = 'text';
        propInput.placeholder = defaultPropName;
        propInput.value = rule.jmsPropertyName || '';
        propInput.disabled = !rule.mirrorToJmsProperty;

        cbJms.addEventListener('change', () => {
            rule.mirrorToJmsProperty = cbJms.checked;
            if (cbJms.checked && !rule.jmsPropertyName) {
                rule.jmsPropertyName = defaultPropName;
                propInput.value = defaultPropName;
            }
            propInput.disabled = !cbJms.checked;
        });
        propInput.addEventListener('input', () => {
            rule.jmsPropertyName = propInput.value.trim();
        });

        jmsWrap.append(cbJms, propInput);
        tdJms.appendChild(jmsWrap);
    }

    tr.append(tdUse, tdField, tdVal, tdJms);
    return tr;
}

function toggleOptionalContainer(containerNode, instancePath, enable) {
    if (!enable) {
        for (const [path, rule] of draftRules.entries()) {
            if (path.startsWith(`${instancePath}/`) || path.startsWith(`${instancePath}[`)) {
                rule.enabled = false;
            }
        }
    } else {
        enableRequiredChildren(containerNode, instancePath);
    }
    renderFieldsTable();
}

function enableRequiredChildren(node, instancePath) {
    for (const attr of node.attributes || []) {
        if (attr.required) {
            const r = getOrCreateRule(`${instancePath}/@${attr.name}`, attr.path, true, attr.suggestedValue);
            r.enabled = true;
        }
    }
    if (!node.container) {
        const r = getOrCreateRule(instancePath, node.path, true, node.suggestedValue);
        r.enabled = true;
        return;
    }
    let enabledAny = false;
    for (const child of node.children || []) {
        if (child.minOccurs >= 1 && !child.choiceGroupId && !isRepeatable(child)) {
            enableRequiredChildren(child, `${instancePath}/${child.name}`);
            enabledAny = true;
        }
    }
    if (!enabledAny && (node.children || []).length > 0) {
        const first = node.children[0];
        if (!isRepeatable(first)) {
            enableRequiredChildren(first, `${instancePath}/${first.name}`);
        }
    }
}

function disableSiblingChoices(parentInstancePath, choiceGroupId, keepPath) {
    const parentSchemaNode = findSchemaNodeByInstancePath(draftSchema.rootNode, draftSchema.rootNode.path, parentInstancePath);
    if (!parentSchemaNode) return;
    for (const sibling of parentSchemaNode.children || []) {
        if (sibling.choiceGroupId === choiceGroupId) {
            const sibPath = `${parentInstancePath}/${sibling.name}`;
            if (sibPath !== keepPath) {
                for (const [p, r] of draftRules.entries()) {
                    if (p === sibPath || p.startsWith(`${sibPath}/`)) {
                        r.enabled = false;
                    }
                }
            }
        }
    }
}

function findSchemaNodeByInstancePath(node, currentSchemaPath, targetInstancePath) {
    const normalizedTarget = targetInstancePath.replace(/\[\d+]/g, '');
    if (currentSchemaPath === normalizedTarget) return node;
    for (const child of node.children || []) {
        const found = findSchemaNodeByInstancePath(child, `${currentSchemaPath}/${child.name}`, normalizedTarget);
        if (found) return found;
    }
    return null;
}

function getOrCreateRule(instancePath, schemaPath, defaultEnabled, suggestedValue) {
    if (draftRules.has(instancePath)) {
        return draftRules.get(instancePath);
    }
    const templateRule = draftRules.get(schemaPath);
    const created = {
        path: instancePath,
        enabled: templateRule ? Boolean(templateRule.enabled) : Boolean(defaultEnabled),
        valueTemplate: templateRule ? (templateRule.valueTemplate ?? '') : (suggestedValue ?? ''),
        mirrorToJmsProperty: templateRule ? Boolean(templateRule.mirrorToJmsProperty) : false,
        jmsPropertyName: templateRule ? (templateRule.jmsPropertyName || '') : ''
    };
    draftRules.set(instancePath, created);
    return created;
}

function hasEnabledRuleUnder(instancePath) {
    const slashPrefix = `${instancePath}/`;
    const bracketPrefix = `${instancePath}[`;
    for (const [path, rule] of draftRules.entries()) {
        if (rule.enabled && (path.startsWith(slashPrefix) || path.startsWith(bracketPrefix))) {
            return true;
        }
    }
    return false;
}

function deleteRulesWithPrefix(prefixPath) {
    for (const key of Array.from(draftRules.keys())) {
        if (key === prefixPath || key.startsWith(`${prefixPath}/`) || key.startsWith(`${prefixPath}[`)) {
            draftRules.delete(key);
        }
    }
}

function buildDraftConfigPayload() {
    return {
        enabled: Boolean(document.getElementById('envModalEnabled').checked),
        xsdContent: document.getElementById('envXsdInput').value.trim(),
        rootElement: document.getElementById('envRootElement').value || '',
        jmsFormat: document.getElementById('envJmsFormat').value || 'TEXT_MESSAGE',
        fieldRules: Array.from(draftRules.values())
    };
}

async function runEnvelopePreview() {
    hideBanner();
    const configPayload = buildDraftConfigPayload();
    if (!configPayload.xsdContent) {
        showBanner('Provide an XSD schema before running preview.', true);
        return;
    }

    const ctx = previewContextProvider();
    try {
        const res = await apiPost('/api/benchmark/envelope/preview', {
            config: configPayload,
            payloadSize: ctx.payloadSize,
            destination: ctx.destination
        });
        if (!res) return;
        const data = await safeJson(res);
        if (!res.ok) {
            showBanner(data.error || `Preview failed (HTTP ${res.status})`, true);
            return;
        }

        const badge = document.getElementById('envValidationBadge');
        badge.hidden = false;
        badge.classList.remove('active', 'invalid');
        if (data.xsdValid) {
            badge.textContent = 'XSD VALID';
            badge.classList.add('active');
        } else {
            badge.textContent = 'XSD INVALID';
            badge.classList.add('invalid');
            showBanner('XSD validation warning: ' + (data.validationError || 'Invalid XML output'), true);
        }

        document.getElementById('envByteCount').textContent = `${(data.utf8ByteLength || 0).toLocaleString()} bytes`;

        const propsBox = document.getElementById('envMirroredPropsPreview');
        if (Array.isArray(data.jmsProperties) && data.jmsProperties.length > 0) {
            propsBox.hidden = false;
            propsBox.textContent = 'JMS Headers: ' + data.jmsProperties.map(p => `${p.name}="${p.value}"`).join('  |  ');
        } else {
            propsBox.hidden = true;
        }

        document.getElementById('envPreviewOutput').textContent = data.prettyXml || data.xmlPayload || '';
        document.getElementById('envPreviewContainer').hidden = false;
        document.getElementById('btnTogglePreviewCode').hidden = false;
    } catch (err) {
        showBanner('Network error while generating preview: ' + err.message, true);
    }
}

async function saveEnvelopeFromModal() {
    hideBanner();
    const rawXsd = document.getElementById('envXsdInput').value.trim();

    if (rawXsd && (!draftSchema || (rawXsd !== (savedConfig.xsdContent || '').trim() && draftRules.size === 0))) {
        await inspectXsdFromTextarea(null);
        if (!draftSchema) return;
    }

    const payload = rawXsd
        ? buildDraftConfigPayload()
        : { enabled: false, xsdContent: '', rootElement: '', jmsFormat: 'TEXT_MESSAGE', fieldRules: [] };

    try {
        const res = await apiPost('/api/benchmark/envelope/save', payload);
        if (!res) return;
        const data = await safeJson(res);
        if (!res.ok) {
            showBanner(data.error || `Could not save configuration (HTTP ${res.status})`, true);
            return;
        }

        savedConfig = normalizeConfig(data.config);
        savedSchema = data.schema || null;
        updateInlineIndicator();
        closeEnvelopeModal();
    } catch (err) {
        showBanner('Network error while saving envelope configuration: ' + err.message, true);
    }
}

function isRepeatable(node) {
    return node.maxOccurs === -1 || node.maxOccurs > 1;
}

function normalizeConfig(cfg) {
    return {
        enabled: Boolean(cfg?.enabled),
        xsdContent: cfg?.xsdContent || '',
        rootElement: cfg?.rootElement || '',
        jmsFormat: cfg?.jmsFormat || 'TEXT_MESSAGE',
        fieldRules: Array.isArray(cfg?.fieldRules) ? cfg.fieldRules : []
    };
}

function showBanner(msg, isError) {
    const banner = document.getElementById('envModalBanner');
    if (!banner) return;
    banner.textContent = msg;
    banner.className = `settings-banner ${isError ? 'err' : 'ok'}`;
    banner.hidden = false;
}

function hideBanner() {
    const banner = document.getElementById('envModalBanner');
    if (banner) banner.hidden = true;
}

function hidePreview() {
    const badge = document.getElementById('envValidationBadge');
    const container = document.getElementById('envPreviewContainer');
    const hideBtn = document.getElementById('btnTogglePreviewCode');
    const bytes = document.getElementById('envByteCount');
    if (badge) badge.hidden = true;
    if (container) container.hidden = true;
    if (hideBtn) hideBtn.hidden = true;
    if (bytes) bytes.textContent = '';
}

async function safeJson(res) {
    try {
        return await res.json();
    } catch {
        return {};
    }
}
