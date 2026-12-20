'use strict';

const $ = id => document.getElementById(id);
const paths = {
    plus: 'M12 5v14M5 12h14',
    refresh: 'M20 5v5h-5M4 19v-5h5M20 10a8 8 0 0 0-15-2M4 14a8 8 0 0 0 15 2',
    book: 'M12 6Q7 3 2 5v14q5-2 10 1 5-3 10-1V5q-5-2-10 1v14',
    search: 'M17 10a7 7 0 1 1-14 0 7 7 0 0 1 14 0Zm-2 5 6 6',
    filter: 'M3 6h18M6 12h12M9 18h6',
    left: 'm14 6-6 6 6 6',
    right: 'm10 6 6 6-6 6',
    down: 'm6 9 6 6 6-6',
    close: 'M6 6l12 12M6 18 18 6',
    copy: 'M9 9h11v12H9zM15 6V3H4v12h2',
    play: 'M6 4v16l13-8Z',
    layers: 'm12 3 10 5-10 5L2 8ZM2 12l10 5 10-5M2 16l10 5 10-5',
    pulse: 'M2 12h5l3-9 4 18 3-9h5',
    check: 'M21 12a9 9 0 1 1-18 0 9 9 0 0 1 18 0ZM8 12l3 3 5-6',
    fail: 'M21 12a9 9 0 1 1-18 0 9 9 0 0 1 18 0ZM9 9l6 6M15 9l-6 6',
    clock: 'M21 12a9 9 0 1 1-18 0 9 9 0 0 1 18 0ZM12 7v5l3 2',
    flow: 'M3 3h6v6H3zM15 15h6v6h-6zM6 9v6a3 3 0 0 0 3 3h6'
};
const icon = name => `<svg aria-hidden="true" viewBox="0 0 24 24"><path d="${paths[name]}"/></svg>`;
document.querySelectorAll('[data-icon]').forEach(el => el.innerHTML = icon(el.dataset.icon));

const statuses = {
    '': ['Total runs', 'layers'],
    RUNNING: ['Running', 'pulse'],
    COMPLETED: ['Completed', 'check'],
    FAILED: ['Failed', 'fail']
};
const pageSize = 8;
let runs = [];
let page = 0;
let selectedId;
let state;
let revision = 0;
let toastTimer;

function escapeHtml(value) {
    const text = document.createElement('span');
    text.textContent = value;
    return text.innerHTML;
}

function notify(message) {
    $('toast').textContent = message;
    $('toast').hidden = false;
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => $('toast').hidden = true, 3000);
}

async function request(path, options) {
    const response = await fetch('/api/v1/' + path, {...options, signal: AbortSignal.timeout(15000)});
    if (!response.ok) {
        const messages = {
            400: 'Invalid request. Check the step IDs, types, retries and inputs.',
            401: 'Reload the page to sign in again.',
            403: 'The browser token was rejected. Reload and try again.',
            404: 'Workflow not found.',
            409: path.endsWith('/start') ? 'That workflow ID is already in use.' : 'This attempt is no longer pending. Refresh the run.'
        };
        throw new Error(messages[response.status] || `The engine returned HTTP ${response.status}.`);
    }
    if (!options) return response.json();
}

async function post(id, action, body) {
    const csrf = await request('csrf');
    await request(`workflows/${encodeURIComponent(id)}/${action}`, {
        method: 'POST',
        headers: {'Content-Type': 'application/json', [csrf.headerName]: csrf.token},
        body
    });
}

function relative(timestamp) {
    const seconds = Math.max(0, Math.floor((Date.now() - Date.parse(timestamp)) / 1000));
    if (seconds < 5) return 'Just now';
    if (seconds < 60) return `${seconds}s ago`;
    if (seconds < 3600) return `${Math.floor(seconds / 60)}m ago`;
    if (seconds < 86400) return `${Math.floor(seconds / 3600)}h ago`;
    return `${Math.floor(seconds / 86400)}d ago`;
}

function badge(status) {
    return `<span class="badge ${status}">${statuses[status][0]}</span>`;
}

// All four histograms share the same time range and vertical scale.
function renderMetrics() {
    const times = runs.map(run => Date.parse(run.startedAt));
    const start = Math.min(...times);
    const span = Math.max(1, Math.max(...times) - start);
    const bins = Object.fromEntries(Object.keys(statuses).map(key => [key, Array(20).fill(0)]));
    runs.forEach((run, i) => {
        const index = Math.min(19, Math.floor(20 * (times[i] - start) / span));
        bins[''][index]++;
        bins[run.status][index]++;
    });
    const max = Math.max(1, ...bins['']);
    for (const card of $('metrics').children) {
        const values = bins[card.value];
        card.querySelector('strong').textContent = values.reduce((a, b) => a + b);
        card.querySelector('.chart').innerHTML = values.map(n =>
            `<i style="height:${n ? 15 + 85 * n / max : 6}%;opacity:${n ? 1 : 0.24}"></i>`).join('');
        card.setAttribute('aria-pressed', card.value === $('filter').value);
    }
}

for (const [key, [label, symbol]] of Object.entries(statuses)) {
    const card = document.createElement('button');
    card.className = key || 'total';
    card.value = key;
    card.innerHTML = `<span>${icon(symbol)}${label}</span><strong>–</strong>
        <span class="chart" aria-hidden="true" title="Workflow starts by time, oldest to newest"></span>`;
    card.onclick = () => {
        $('filter').value = key;
        applyFilters();
    };
    $('metrics').append(card);
}

function applyFilters() {
    page = 0;
    renderMetrics();
    renderRows();
}

function renderRows() {
    const search = $('search').value.trim().toLowerCase();
    const status = $('filter').value;
    const matches = runs.filter(run => (!status || run.status === status)
        && run.workflowId.toLowerCase().includes(search));
    page = Math.max(0, Math.min(page, Math.ceil(matches.length / pageSize) - 1));
    const first = page * pageSize;
    const visible = matches.slice(first, first + pageSize);
    const focused = $('rows').contains(document.activeElement) ? document.activeElement.textContent : null;
    if (!visible.some(run => run.workflowId === selectedId)) selectedId = visible[0]?.workflowId;

    $('rows').replaceChildren(...visible.map(run => {
        const row = document.createElement('tr');
        row.setAttribute('aria-selected', run.workflowId === selectedId);
        row.innerHTML = `<td><button class="plain">${icon('flow')}<span>${escapeHtml(run.workflowId)}</span></button></td>
            <td>${badge(run.status)}</td><td>${run.totalEvents}</td>
            <td title="${new Date(run.lastUpdated).toLocaleString()}">${relative(run.lastUpdated)}</td>
            <td>${icon('right')}</td>`;
        row.querySelector('button').title = run.workflowId;
        row.onclick = () => {
            selectedId = run.workflowId;
            renderRows();
            if (matchMedia('(max-width: 960px)').matches) {
                $('details').focus({preventScroll: true});
                $('details').scrollIntoView({block: 'start'});
            }
        };
        return row;
    }));
    if (focused) Array.from($('rows').querySelectorAll('button')).find(b => b.title === focused)?.focus({preventScroll:true});
    $('empty').hidden = !!matches.length;
    $('empty').textContent = runs.length ? 'No matching runs. Try another ID or status.'
        : 'Start your first workflow or run the simulation in Quick guide.';
    $('prev').disabled = page === 0;
    $('next').disabled = first + pageSize >= matches.length;
    $('count').textContent = matches.length ? `${first + 1}–${first + visible.length} of ${matches.length} runs` : '0 runs';
    loadDetails(visible.find(run => run.workflowId === selectedId));
}

async function refresh() {
    const current = ++revision;
    $('refresh').disabled = true;
    try {
        const result = await request('workflows');
        if (current !== revision) return;
        runs = result;
        $('error').hidden = true;
        const scope = runs.length === 100 ? 'Latest 100 runs' : 'All runs';
        $('sync').textContent = `${scope}  ·  Updated ${new Date().toLocaleTimeString()}`;
        renderMetrics();
        renderRows();
    } catch (error) {
        if (current !== revision) return;
        $('error').hidden = false;
        $('error').textContent = `Could not refresh workflows. ${error.message}`;
        if (!runs.length) $('empty').textContent = 'No data available.';
    } finally {
        if (current === revision) $('refresh').disabled = false;
    }
}

let detailRevision = 0;
async function loadDetails(summary) {
    const current = ++detailRevision;
    if (summary && state?.workflowId === summary.workflowId && state.totalEvents === summary.totalEvents) return;
    const changed = state?.workflowId !== summary?.workflowId;
    state = null;
    $('run').hidden = true;
    $('badge').replaceChildren();
    $('placeholder').hidden = false;
    $('placeholder').textContent = summary ? 'Loading events…' : 'Select a workflow to inspect its events.';
    if (!summary) return;
    try {
        const result = await request(`workflows/${encodeURIComponent(summary.workflowId)}/state`);
        if (current !== detailRevision) return;
        // A worker can advance the workflow between the list and state requests.
        if (summary.totalEvents !== result.totalEvents) {
            $('placeholder').textContent = 'Workflow changed. Refreshing…';
            return refresh();
        }
        state = result;
        const last = state.events.at(-1);
        const external = summary.stepType === 'EXTERNAL' && last.eventType === 'ACTIVITY_SCHEDULED';
        $('placeholder').hidden = true;
        $('run').hidden = false;
        $('run-id').textContent = state.workflowId;
        $('badge').innerHTML = badge(state.status);
        const completed = state.completedList.length;
        $('metadata').textContent = `${state.totalEvents} events  ·  ${completed} step${completed === 1 ? '' : 's'} done`;
        $('commands').hidden = state.status !== 'RUNNING';
        $('complete').hidden = $('fail').hidden = !external;
        $('json').textContent = JSON.stringify(state, null, 2);
        $('timeline').innerHTML = state.events.toReversed().map(eventMarkup).join('');
        if (changed) showJson(false);
    } catch (error) {
        if (current === detailRevision) $('placeholder').textContent = `Could not load details. ${error.message}`;
    }
}

function eventMarkup(event) {
    const type = event.eventType;
    const label = type[0] + type.slice(1).toLowerCase().replaceAll('_', ' ');
    const [color, symbol] = type.endsWith('FAILED') ? ['FAILED', 'fail']
        : type.endsWith('COMPLETED') || type === 'TIMER_FIRED' ? ['COMPLETED', 'check']
        : type === 'WORKFLOW_STARTED' ? ['total', 'play'] : ['RUNNING', 'clock'];
    const time = new Date(event.timestamp);
    const info = [event.stepId, event.attempt && `Attempt ${event.attempt}`,
        event.deadline && `Due ${new Date(event.deadline).toLocaleString()}`].filter(Boolean).join(' · ');
    let payload = event.payload ?? '';
    try { payload = JSON.stringify(JSON.parse(payload), null, 2); } catch { /* Plain-text failure. */ }
    return `<li><details><summary>
        <span class="marker ${color}">${icon(symbol)}</span>
        <span>${escapeHtml(label)}<small>${escapeHtml(info)}</small></span>
        <time title="${time.toLocaleString()}">${time.toLocaleTimeString([], {hour12:false})}</time>
        ${icon('down')}</summary><pre>${escapeHtml(payload)}</pre></details></li>`;
}

function showJson(raw) {
    $('timeline-tab').setAttribute('aria-pressed', !raw);
    $('json-tab').setAttribute('aria-pressed', raw);
    $('timeline').hidden = raw;
    $('json').hidden = !raw;
    document.querySelector('.scroll').scrollTop = 0;
}

const example = {
    initialInput: {ticket: 42},
    definition: {steps: [{stepId: 'review', type: 'EXTERNAL', retryCount: 1}]}
};
function openCommand(action) {
    const start = action === 'start';
    const last = state?.events.at(-1);
    const label = {start:'Start workflow', complete:'Complete activity', fail:'Fail activity'}[action];
    $('command-title').textContent = $('submit').textContent = label;
    $('submit').className = action === 'fail' ? 'danger' : 'primary';
    $('hint').textContent = start ? 'Edit the example or paste a workflow request.'
        : `${state.workflowId} · ${last.stepId} · Attempt ${last.attempt}`;
    $('id-label').hidden = $('workflow').disabled = !start;
    $('workflow').value = start ? `review-${Date.now()}` : state.workflowId;
    $('body-label').textContent = start ? 'Workflow request (JSON)' : 'Activity result (JSON)';
    const body = start ? example : action === 'fail' ? {error:'Review failed'} : {approved:true};
    $('body').value = JSON.stringify(body, null, 2);
    $('body').rows = start ? 14 : 6;
    $('validation').hidden = true;
    // Bind the command to the attempt displayed when the dialog opened.
    $('command').dataset.path = start ? 'start' : `activity/${encodeURIComponent(last.stepId)}/${action}?attempt=${last.attempt}`;
    $('editor').showModal();
}

$('command').onsubmit = async event => {
    event.preventDefault();
    const path = $('command').dataset.path;
    const start = path === 'start';
    const id = start ? $('workflow').value.trim() : $('workflow').value;
    $('submit').disabled = true;
    try {
        if (!id || /[\\/;]/.test(id) || id === '.' || id === '..') throw new Error('Enter a valid workflow ID without slashes or semicolons.');
        JSON.parse($('body').value);
        await post(id, path, $('body').value);
        $('editor').close();
        if (start) {
            page = 0;
            $('filter').value = $('search').value = '';
            selectedId = id;
        }
        notify(start ? 'Workflow started' : 'Activity result recorded');
        await refresh();
    } catch (error) {
        $('validation').hidden = false;
        $('validation').textContent = error.message;
    } finally {
        $('submit').disabled = false;
    }
};

$('resume').onclick = async () => {
    $('resume').disabled = true;
    try {
        await post(state.workflowId, 'resume');
        notify('Pending work rechecked');
        await refresh();
    } catch (error) {
        notify(error.message);
    } finally {
        $('resume').disabled = false;
    }
};

$('copy').onclick = async () => {
    try {
        await navigator.clipboard.writeText(state.workflowId);
        notify('Workflow ID copied');
    } catch {
        notify('Clipboard unavailable. Select the ID to copy it.');
    }
};
$('timeline-tab').onclick = () => showJson(false);
$('json-tab').onclick = () => showJson(true);
$('guide').onclick = () => $('help').showModal();
document.querySelectorAll('.close').forEach(button => button.onclick = () => button.closest('dialog').close());
for (const action of ['start', 'complete', 'fail']) $(action).onclick = () => openCommand(action);
$('prev').onclick = () => { page--; renderRows(); };
$('next').onclick = () => { page++; renderRows(); };
$('search').oninput = applyFilters;
$('filter').onchange = applyFilters;
$('refresh').onclick = refresh;
$('live').onchange = () => { if ($('live').checked) refresh(); };
setInterval(() => {
    if ($('live').checked && !document.hidden && !$('refresh').disabled && !$('editor').open) refresh();
}, 5000);
refresh();
