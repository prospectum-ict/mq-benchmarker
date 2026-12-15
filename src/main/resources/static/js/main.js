import { apiGet, apiLogout } from './api.js';
import { initBenchmarkView, syncBenchmarkProfiles } from './benchmarkView.js';
import { hidePopover, initInfoTooltips } from './infoTooltips.js';
import { initResultsView, openSavedRunById, refreshRunsHistory } from './resultsView.js';
import { initSettingsView, prefillTestSetFromDraft } from './settingsView.js';

function switchTab(tab) {
    hidePopover();

    const isBenchmark = tab === 'benchmark';
    const isResults = tab === 'results';
    const isSettings = tab === 'settings';

    document.getElementById('viewBenchmark').hidden = !isBenchmark;
    document.getElementById('viewResults').hidden = !isResults;
    document.getElementById('viewSettings').hidden = !isSettings;

    document.getElementById('tabBtnBenchmark')?.classList.toggle('active', isBenchmark);
    document.getElementById('tabBtnResults')?.classList.toggle('active', isResults);
    document.getElementById('tabBtnSettings')?.classList.toggle('active', isSettings);

    if (isResults) {
        refreshRunsHistory();
    }
}

async function openReportFromBenchmark(runId) {
    switchTab('results');
    if (runId) {
        await openSavedRunById(runId);
    }
}

async function bootstrap() {
    const logoutForm = document.querySelector('.logout-form');
    if (logoutForm) {
        logoutForm.addEventListener('submit', async (e) => {
            e.preventDefault();
            await apiLogout();
        });
    }

    document.getElementById('tabBtnBenchmark')?.addEventListener('click', () => switchTab('benchmark'));
    document.getElementById('tabBtnResults')?.addEventListener('click', () => switchTab('results'));
    document.getElementById('tabBtnSettings')?.addEventListener('click', () => switchTab('settings'));

    await loadSessionInfo(logoutForm);
    initResultsView();
    initBenchmarkView({
        onOpenSettings: () => switchTab('settings'),
        onSaveAsTestSet: (draft) => {
            switchTab('settings');
            prefillTestSetFromDraft(draft);
        },
        onOpenReport: (runId) => openReportFromBenchmark(runId)
    });
    initInfoTooltips();
    await initSettingsView(syncBenchmarkProfiles);
}

async function loadSessionInfo(logoutForm) {
    try {
        const me = await apiGet('/api/me');
        if (!me) return;

        const versionEl = document.getElementById('appVersion');
        if (versionEl && me.version) {
            versionEl.textContent = `MQ Benchmarker v${me.version} • `;
        }

        if (me.authenticated && me.username) {
            const badge = document.getElementById('userBadge');
            const nameEl = document.getElementById('currentUsername');
            if (badge && nameEl) {
                nameEl.textContent = me.username;
                badge.removeAttribute('hidden');
            }
        } else if (logoutForm) {
            logoutForm.hidden = true;
        }
    } catch (err) {
        console.error('Failed to load session info:', err);
    }
}

if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', bootstrap);
} else {
    bootstrap();
}
