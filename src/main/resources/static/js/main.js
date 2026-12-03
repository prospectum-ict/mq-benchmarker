import { apiGet, apiLogout } from './api.js';
import { initBenchmarkView } from './benchmarkView.js';

async function bootstrap() {
    const logoutForm = document.querySelector('.logout-form');
    if (logoutForm) {
        logoutForm.addEventListener('submit', async (e) => {
            e.preventDefault();
            await apiLogout();
        });
    }

    await loadSessionInfo(logoutForm);
    initBenchmarkView();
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
