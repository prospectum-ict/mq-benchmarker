import { ensureCsrfToken, getCsrfCookie } from './api.js';

const params = new URLSearchParams(window.location.search);
if (params.has('error')) {
    document.getElementById('error-alert').hidden = false;
} else if (params.has('logout')) {
    document.getElementById('logout-alert').hidden = false;
}

const csrfInput = document.getElementById('csrfToken');
const loginForm = document.getElementById('loginForm');

ensureCsrfToken().then(token => {
    if (csrfInput) csrfInput.value = token;
});

loginForm.addEventListener('submit', async (e) => {
    const latest = getCsrfCookie() || csrfInput.value;
    if (latest) {
        csrfInput.value = latest;
        return;
    }
    e.preventDefault();
    csrfInput.value = await ensureCsrfToken();
    loginForm.submit();
});

fetch('/api/info', { cache: 'no-store' })
    .then(res => res.ok ? res.json() : null)
    .then(info => {
        const el = document.getElementById('loginVersion');
        if (el && info?.version) {
            el.textContent = `MQ Benchmarker v${info.version}`;
        }
    })
    .catch(() => {});
