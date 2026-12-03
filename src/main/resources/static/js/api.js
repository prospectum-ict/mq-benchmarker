export function getCsrfCookie() {
    const match = document.cookie
        .split('; ')
        .find(row => row.startsWith('XSRF-TOKEN='));
    return match ? decodeURIComponent(match.split('=')[1]) : '';
}

export async function ensureCsrfToken() {
    let token = getCsrfCookie();
    if (!token) {
        const res = await fetch('/api/csrf', { cache: 'no-store' });
        if (res.ok) {
            const data = await res.json();
            token = data.token || getCsrfCookie();
        }
    }
    return token;
}

function isAuthFailure(res) {
    if (res.redirected && res.url.includes('/login')) {
        window.location.href = '/login.html';
        return true;
    }
    if (res.status === 401) {
        window.location.href = '/login.html';
        return true;
    }
    return false;
}

export async function apiGet(url) {
    const res = await fetch(url, { cache: 'no-store' });
    if (isAuthFailure(res)) return null;
    if (!res.ok) throw new Error(`HTTP ${res.status}`);
    return res.json();
}

async function apiMutate(method, url, body) {
    let token = await ensureCsrfToken();
    const buildInit = (csrf) => {
        const headers = { 'X-XSRF-TOKEN': csrf };
        const init = { method, headers };
        if (body !== undefined) {
            headers['Content-Type'] = 'application/json';
            init.body = JSON.stringify(body);
        }
        return init;
    };

    let res = await fetch(url, buildInit(token));
    if (res.status === 403) {
        const csrfRes = await fetch('/api/csrf', { cache: 'no-store' });
        if (csrfRes.ok) {
            const data = await csrfRes.json();
            token = data.token || getCsrfCookie();
            res = await fetch(url, buildInit(token));
        }
    }

    if (isAuthFailure(res) || res.status === 403) {
        window.location.href = '/login.html';
        return null;
    }
    return res;
}

export function apiPost(url, body = {}) {
    return apiMutate('POST', url, body);
}

export function apiDelete(url) {
    return apiMutate('DELETE', url);
}

export async function apiLogout() {
    const token = await ensureCsrfToken();
    await fetch('/logout', {
        method: 'POST',
        headers: { 'X-XSRF-TOKEN': token }
    });
    window.location.href = '/login.html?logout';
}
