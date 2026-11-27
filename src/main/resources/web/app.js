'use strict';

const $ = id => document.getElementById(id);
const esc = value => String(value ?? '').replace(/[&<>"']/g, part => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[part]));
const lines = text => text.split('\n').map(line => line.trim()).filter(Boolean);
const highlight = value => '<pre>' + esc(JSON.stringify(value, null, 2)) + '</pre>';
const statusLabels = {
  RUNNING: 'Выполняется', WAITING_ACTION: 'Нужно подтверждение', WAITING_PLAN: 'Нужно утвердить план',
  COMPLETED: 'Завершено', FAILED: 'Ошибка', NEEDS_RECOVERY: 'Нужно восстановление', BUDGET_EXHAUSTED: 'Лимит исчерпан'
};
const eventLabels = {
  skill_loaded: 'Загружен скилл', skill_error: 'Ошибка скилла', skill_installed: 'Установлен скилл',
  mcp_discovered: 'MCP обнаружен', mcp_error: 'Ошибка MCP', tool_started: 'Вызов', tool_result: 'Результат',
  tool_waiting_confirmation: 'Запрос разрешения', tool_approved: 'Разрешено', tool_refused: 'Отклонено',
  model_usage: 'Данные usage', model_error: 'Ошибка модели', candidate_ready: 'Кандидат готов',
  update_detected: 'Обнаружено обновление', update_applied: 'Обновление применено', update_rejected: 'Обновление отклонено',
  check_error: 'Ошибка каталога', candidate_error: 'Ошибка кандидата', evaluation_error: 'Ошибка оценки',
  checked: 'Каталог проверен', installed: 'Скилл установлен', rolled_back: 'Откат'
};
const prominent = new Set(['skill_loaded','skill_error','skill_installed','mcp_discovered','mcp_error','tool_started',
  'tool_result','tool_waiting_confirmation','tool_refused','tool_approved','model_error','model_usage']);

let token;
let page = 'chat';
let selected = localStorage.getItem('tracker-run') || '';
let latest;
let preferences;
let selectedReport = '';
let lastJob = 0;
let watchedJob = 0;
let resetting = false;
let polling = false;
let noticeTimer;
let chatSignature = '';

async function api(path, data) {
  const options = data ? {
    method: 'POST', headers: {'Content-Type':'application/json', 'X-Agent-Token': token},
    body: JSON.stringify(data)
  } : {};
  const response = await fetch(path, options);
  const result = await response.json();
  if (!response.ok) throw new Error(result.error || 'Действие не выполнено');
  return result;
}

function notice(message, error = false, persistent = false) {
  clearTimeout(noticeTimer);
  $('notice').hidden = !message;
  $('notice').textContent = message;
  $('notice').classList.toggle('error', error);
  if (!persistent) noticeTimer = setTimeout(() => { $('notice').hidden = true; }, 4500);
}

function selectRun(id) {
  selected = id;
  if (id) localStorage.setItem('tracker-run', id);
  else localStorage.removeItem('tracker-run');
}

async function perform(action, fields = {}) {
  try {
    const result = await api('/api/action', {action, ...fields});
    watchedJob = result.id;
    await poll();
    return true;
  } catch (error) {
    notice(error.message, true);
    return false;
  }
}

function eventItems(events) {
  if (!events.length) return '<p class="empty">Событий пока нет.</p>';
  return [...events].reverse().map(event => {
    const data = event.data || {};
    const name = data.mcp_tool ? data.server + '/' + data.mcp_tool : data.tool || data.name || data.server || '';
    const subject = event.type === 'model_usage' ? (data.input_tokens ?? '—') + ' вх. / ' + (data.output_tokens ?? '—') + ' исх.'
      : data.new_skills?.length ? data.new_skills.join(', ') : name;
    const isError = /error|refused|rejected/.test(event.type) || data.result?.ok === false;
    const time = event.time ? new Date(event.time).toLocaleTimeString('ru-RU') : '';
    return '<details class="event' + (isError ? ' alert' : '') + '"><summary><strong>'
      + esc(eventLabels[event.type] || event.type) + (subject ? ' · ' + esc(subject) : '')
      + '</strong><time datetime="' + esc(event.time) + '">' + esc(time) + '</time></summary>'
      + highlight({id: event.id, run_id: event.run_id, ...data}) + '</details>';
  }).join('');
}

function renderChat(run, job) {
  const signature = JSON.stringify([run, job.busy, job.action]);
  if (signature === chatSignature) return;
  chatSignature = signature;
  const isSameRun = run && latest?.run?.id === run.id;
  $('run-reference').textContent = run ? 'Run ' + run.id.slice(0, 12) : 'Начните с задачи для агента';
  $('run-status').textContent = run ? (statusLabels[run.status] || run.status) : 'Новая сессия';
  const messages = run?.messages || [];
  $('messages').innerHTML = messages.length ? messages.map(message =>
    '<article class="message ' + esc(message.role) + '"><strong>' + (message.role === 'user' ? 'Вы' : 'Агент')
      + '</strong><div class="bubble">' + esc(message.text) + '</div></article>').join('')
    : '<div class="empty"><strong>Какую задачу выполнить?</strong>Например, выгрузите открытые задачи из учебного трекера, а затем уточните результат в этом же диалоге.</div>';
  if (!isSameRun || messages.length !== latest?.run?.messages?.length) $('messages').scrollTop = $('messages').scrollHeight;
  const focus = $('approval').contains(document.activeElement);
  const previousReason = $('reject-reason')?.value || '';
  const pending = run?.pending;
  let approval = '';
  if (run?.status === 'WAITING_ACTION' || run?.status === 'WAITING_PLAN') {
    const detail = pending && run.status === 'WAITING_ACTION' ? pending.name : 'План действий';
    let payload = run.plan;
    if (!payload && pending) {
      try { payload = JSON.parse(pending.arguments); } catch (_) { payload = pending.arguments; }
    }
    approval = '<h3>Требуется ваше решение</h3><strong>' + esc(detail) + '</strong>' + highlight(payload)
      + '<label class="sr-only" for="reject-reason">Причина отказа</label><input id="reject-reason" placeholder="Причина отказа (необязательно)" value="' + esc(previousReason) + '">'
      + '<div class="inline"><button class="primary" type="button" data-action="approve">Подтвердить</button>'
      + '<button class="danger" type="button" data-action="reject">Отклонить</button></div>';
  } else if (run?.status === 'NEEDS_RECOVERY') {
    approval = '<h3>Действие прервано</h3>' + highlight(pending)
      + '<div class="inline"><button class="secondary" data-action="retry">Повторить</button><button class="secondary" data-action="fail">Отметить ошибкой</button><button class="danger" data-action="abort">Остановить</button></div>';
  } else if (run?.status === 'RUNNING' && !job.busy) {
    approval = '<button class="secondary" data-action="resume">Продолжить выполнение</button>';
  }
  if (run?.error) approval += '<p>' + esc(run.error) + '</p>';
  if (!focus || !approval) $('approval').innerHTML = approval;
  $('approval').hidden = !approval;
  const summary = (run?.stats || '').split('\n')[0];
  const metric = (key, fallback = '—') => summary.match(new RegExp(key + '=([0-9]+|unknown)'))?.[1]?.replace('unknown', '—') || fallback;
  $('metrics').innerHTML = [['Запросы', metric('запросы к модели')], ['Входные', metric('input')], ['Выходные', metric('output')]]
    .map(([label, value]) => '<div class="metric"><strong>' + value + '</strong><span>' + label + '</span></div>').join('');
  $('stats-output').textContent = run?.stats || 'После первого запуска здесь появится статистика.';
  $('doctor-output').textContent = run?.doctor?.split('Доктор:').at(-1)?.trim() || 'Выберите сохранённую сессию.';
  $('show-doctor').disabled = !run;
  const events = (run?.events || []).filter(event => prominent.has(event.type));
  $('events-count').textContent = events.length;
  const oldOpen = [...$('events').querySelectorAll('details')].map((detail, i) => detail.open ? detail.innerText.split('\n')[0] : null);
  $('events').innerHTML = eventItems(events);
  for (const detail of $('events').querySelectorAll('details')) {
    if (oldOpen.includes(detail.querySelector('summary').innerText)) detail.open = true;
  }
  $('chat-form').querySelector('button').disabled = job.busy ||
    Boolean(run && !['COMPLETED', 'FAILED'].includes(run.status));
}

function serverRow(server = {name:'',command:[],allow:[],timeoutMillis:5000,enabled:true}) {
  const form = document.createElement('div');
  form.className = 'server-form';
  form.innerHTML = '<div class="inline spread"><label><input class="server-enabled" type="checkbox" '
    + (server.enabled === false ? '' : 'checked') + '> Подключён</label><button type="button" class="secondary" data-action="remove-server">Убрать</button></div>'
    + '<div class="two-fields"><label>Имя<input class="server-name" value="' + esc(server.name) + '"></label>'
    + '<label>Таймаут, мс<input class="server-timeout" type="number" min="1" max="120000" value="' + esc(server.timeoutMillis || 5000) + '"></label></div>'
    + '<label>Команда, каждый аргумент с новой строки<textarea class="server-command" rows="3">'
    + esc(server.command.join('\n')) + '</textarea></label><label>Разрешённые инструменты<input class="server-allow" value="' + esc((server.allow || []).join(', ')) + '"></label>';
  $('servers').append(form);
}

async function loadSettings(renderForm = false) {
  preferences = await api('/api/settings');
  const config = preferences.settings;
  if (renderForm) {
    $('skill-roots').value = config.skillRoots.join('\n');
    $('market-root').value = config.marketRoot;
    $('catalog').value = config.catalog;
    $('market-check').checked = config.check !== false;
    $('auto-update').checked = config.autoUpdate !== false;
    $('servers').replaceChildren();
    (config.servers || []).forEach(serverRow);
    $('skills').innerHTML = preferences.skills.map(skill => '<div class="setting-item"><label><input type="checkbox" data-skill="'
      + esc(skill.name) + '" ' + (skill.enabled ? 'checked' : '') + '> ' + esc(skill.name) + ' · ' + esc(skill.version)
      + '</label><small>' + esc(skill.description) + '</small></div>').join('');
  }
  $('installed').innerHTML = preferences.installed.length ? preferences.installed.map(item => '<div class="setting-item inline spread"><strong>'
    + esc(item.name) + ' · ' + esc(item.version) + '</strong><button type="button" class="secondary" data-action="marketRollback" data-value="'
    + esc(item.name) + '">Откатить</button></div>').join('') : '<p class="muted">Скиллы маркета ещё не установлены.</p>';
  $('market-events').innerHTML = eventItems(preferences.marketEvents);
  $('report-select').innerHTML = preferences.reports.map(report => '<option value="' + esc(report.id) + '">'
    + esc(report.label) + '</option>').join('');
  if (!preferences.reports.some(report => report.id === selectedReport)) selectedReport = preferences.reports[0]?.id || '';
  $('report-select').value = selectedReport;
}

function readSettings() {
  const servers = [...$('servers').querySelectorAll('.server-form')].map(form => {
    const get = suffix => form.querySelector('.server-' + suffix);
    return {name:get('name').value.trim(), command:lines(get('command').value),
      allow:get('allow').value.split(/[,\s]+/).filter(Boolean), timeoutMillis:Number(get('timeout').value), enabled:get('enabled').checked};
  });
  return {skillRoots:lines($('skill-roots').value), disabledSkills:[...$('skills').querySelectorAll('input:not(:checked)')].map(x => x.dataset.skill),
    servers, marketRoot:$('market-root').value.trim(), catalog:$('catalog').value.trim(), check:$('market-check').checked, autoUpdate:$('auto-update').checked};
}

function items(items, toolMode = false) {
  if (!items?.length) return '<p class="muted">Ничего не найдено.</p>';
  return items.map(item => toolMode ? '<div class="setting-item"><strong>' + esc(item.server) + '</strong>'
    + (item.error ? '<p>' + esc(item.error) + '</p>' : item.tools.map(tool => '<details><summary>' + esc(tool.name) + ' · '
      + (tool.allowed ? 'разрешён' : 'запрещён policy') + '</summary><small>' + esc(tool.description) + '</small>' + highlight(tool.inputSchema) + '</details>').join(''))
    + '</div>' : '<div class="setting-item inline spread"><span><strong>' + esc(item.name) + ' · ' + esc(item.version)
    + '</strong><small>' + esc(item.description) + '</small></span><button class="secondary" type="button" data-action="marketInstall" data-value="'
    + esc(item.name) + '">Установить</button></div>').join('');
}

async function renderReport() {
  $('trial-detail').hidden = true;
  if (!selectedReport) {
    $('eval-result').innerHTML = '<p class="muted">Запустите первую проверку или откройте сохранённый отчёт.</p>';
    return;
  }
  const id = selectedReport;
  const report = await api('/api/report?id=' + encodeURIComponent(id));
  if (id !== selectedReport) return;
  const groups = report.summary.groups;
  const decision = report.decision;
  const totals = new Map();
  for (const group of groups) {
    const count = totals.get(group.version) || [0, 0];
    count[0] += group.outcome_pass; count[1] += group.trials;
    totals.set(group.version, count);
  }
  const metrics = [...totals].map(([name, counts]) => '<div class="metric"><strong>' + counts.join(' / ') + '</strong><span>'
    + esc(name) + ' · успешных проверок</span></div>').join('');
  const rows = groups.map(group => '<tr>' + [group.case_id,group.version,group.outcome_pass + '/' + group.trials,
    group.version === 'A' ? '—' : group.routing_errors,group.tools_pass + '/' + group.trials,group.complete_usage + '/' + group.trials,
    group.input_tokens_known,group.output_tokens_known,group.mcp_calls,group.errors].map(value => '<td>' + esc(value) + '</td>').join('') + '</tr>').join('');
  const trialRows = report.summary.trials.map(trial => '<tr><td><button type="button" class="trial-link" data-trial="' + esc(trial.run_id)
    + '">' + esc(trial.case_id + ' · ' + trial.version + trial.trial) + '</button></td><td>' + esc(trial.run_id)
    + '</td><td>' + (trial.outcome_pass ? 'OK' : 'Ошибка') + '</td><td>' + esc(trial.usage) + '</td><td>' + esc(trial.error || '—') + '</td></tr>').join('');
  const reasonLabels = {'Constraint violation or trial error':'Нарушение ограничений или ошибка попытки',
    'Incomplete usage; token threshold cannot be verified':'Неполный usage',
    'Token growth exceeds the configured threshold':'Превышен порог расхода токенов'};
  const reason = text => reasonLabels[text] || text.replace('Candidate tool checks failed:', 'Проверка инструментов кандидата:').replace('Routing regression:', 'Регрессия выбора:').replace('Outcome regression:', 'Регрессия результата:');
  const judgement = decision ? '<div class="report-note ' + (decision.accepted ? '' : 'rejected') + '"><strong>'
    + (decision.accepted ? 'Кандидат применён' : 'Кандидат отклонён') + ' · ' + esc(decision.name) + ' '
    + esc(decision.old_version) + ' → ' + esc(decision.new_version) + '</strong><div>'
    + decision.reasons.map(reason).map(esc).join(' · ') + '</div>'
    + '<div>Рост токенов: ' + esc(decision.token_growth == null ? 'не определён' : (decision.token_growth * 100).toFixed(2) + '%')
    + ' · порог ' + esc(decision.max_token_growth * 100) + '%</div></div>' : '';
  $('eval-result').innerHTML = '<p class="muted">Модель ' + esc(report.manifest.model) + ' · режим ' + esc(report.manifest.reasoning)
    + ' · ' + report.summary.trials.length + ' попыток</p><div class="metrics">' + metrics + '</div>' + judgement
    + '<div class="eval-table"><table><caption>Сценарии</caption><thead><tr><th>Сценарий</th><th>Версия</th><th>Результат</th><th>Ошибки выбора</th><th>Инструменты</th><th>Полный usage</th><th>Вход</th><th>Выход</th><th>MCP</th><th>Ошибки</th></tr></thead><tbody>'
    + rows + '</tbody></table></div><details><summary>Все попытки и журналы</summary><div class="eval-table"><table><thead><tr><th>Попытка</th><th>Run ID</th><th>Результат</th><th>Usage</th><th>Ошибка</th></tr></thead><tbody>'
    + trialRows + '</tbody></table></div></details>';
}

async function changePage(next) {
  if (next !== 'chat') await loadSettings(next === 'settings');
  page = next;
  for (const item of document.querySelectorAll('.page')) item.hidden = item.id !== page;
  for (const button of document.querySelectorAll('.nav')) {
    const active = button.dataset.page === page;
    button.classList.toggle('current', active);
    button.setAttribute('aria-current', active ? 'page' : 'false');
    if (active) $('crumb').textContent = button.textContent.trim().slice(1).trim();
  }
  if (page === 'eval') await renderReport();
}

async function poll() {
  if (polling) return;
  polling = true;
  try {
    const value = await api('/api/state?runId=' + encodeURIComponent(selected));
    const job = value.job;
    const dialogJob = ['send','approve','reject','resume','retry','fail','abort'].includes(job.action);
    if (job.id === watchedJob && dialogJob && job.runId && job.runId !== selected) selectRun(job.runId);
    if (!selected && !resetting && value.runs[0]) selectRun(value.runs[0].id);
    $('model').textContent = value.model;
    $('runs').innerHTML = value.runs.map(run => '<button type="button" data-run="' + esc(run.id) + '" title="' + esc(run.title)
      + '" class="' + (run.id === selected ? 'selected' : '') + '">' + esc(run.title || 'Сессия ' + run.id.slice(0, 8)) + '</button>').join('');
    renderChat(value.run, job);
    latest = value;
    for (const button of document.querySelectorAll('button[data-action]')) {
      button.disabled = job.busy && !['add-server','remove-server'].includes(button.dataset.action);
    }
    if (job.busy && !dialogJob) {
      notice(job.progress || (job.action === 'marketCompare' ? 'Выполняется сравнение версий…' :
        job.action === 'eval' ? 'Выполняется A/B…' : 'Выполняется операция…'), false, true);
    }
    if (!job.busy && job.id > lastJob) {
      lastJob = job.id;
      if (job.error) notice(job.error, true);
      else if (job.action !== 'marketStart' && dialogJob === false) notice('Операция завершена');
      if (job.action === 'marketSearch') $('market-results').innerHTML = items(job.result?.items);
      if (job.action === 'inspect') $('mcp-tools').innerHTML = items(job.result, true);
      if (page !== 'chat') {
        if (job.result?.reportId) selectedReport = job.result.reportId;
        await loadSettings(page === 'settings' && ['settings','marketInstall','marketRollback'].includes(job.action) && !job.error);
        if (page === 'eval') await renderReport();
      }
    }
  } catch (error) {
    notice(error.message, true);
  } finally {
    polling = false;
  }
}

$('chat-form').addEventListener('submit', async event => {
  event.preventDefault();
  const text = $('prompt').value.trim();
  if (!text) return;
  const sent = await perform('send', {text, runId:selected});
  if (sent) $('prompt').value = '';
});
$('prompt').addEventListener('keydown', event => {
  if (event.key === 'Enter' && (event.metaKey || event.ctrlKey)) $('chat-form').requestSubmit();
});
$('market-search').addEventListener('submit', event => {
  event.preventDefault();
  perform('marketSearch', {value:$('market-query').value.trim()});
});
$('report-select').addEventListener('change', async event => {
  selectedReport = event.target.value;
  try { await renderReport(); } catch (error) { notice(error.message, true); }
});
document.addEventListener('click', async event => {
  const button = event.target.closest('button');
  if (!button) return;
  try {
    if (button.dataset.page) await changePage(button.dataset.page);
    if (button.id === 'new-run') {
      resetting = true; watchedJob = 0; selectRun(''); chatSignature = '';
      $('doctor-output').hidden = true;
      await changePage('chat'); await poll();
    }
    if (button.dataset.run) {
      resetting = false; watchedJob = 0; selectRun(button.dataset.run); chatSignature = '';
      $('doctor-output').hidden = true;
      await changePage('chat'); await poll();
    }
    if (button.id === 'show-doctor') $('doctor-output').hidden = !$('doctor-output').hidden;
    if (button.dataset.trial) {
      const events = await api('/api/report?id=' + encodeURIComponent(selectedReport) + '&trial=' + encodeURIComponent(button.dataset.trial));
      $('trial-detail').innerHTML = '<h3>Журнал попытки</h3><div class="event-list">' + eventItems(events) + '</div>';
      $('trial-detail').hidden = false;
      $('trial-detail').scrollIntoView({block:'nearest'});
    }
    const action = button.dataset.action;
    if (!action) return;
    if (action === 'add-server') serverRow();
    else if (action === 'remove-server') button.closest('.server-form').remove();
    else if (action === 'save-settings') await perform('settings', {settings:readSettings()});
    else if (['approve','reject','resume','retry','fail','abort'].includes(action)) {
      await perform(action, {runId:selected, callId:latest?.run?.pending?.id || '', reason:$('reject-reason')?.value || ''});
    } else await perform(action, {value:button.dataset.value || ''});
  } catch (error) { notice(error.message, true); }
});

(async () => {
  try {
    token = (await api('/api/bootstrap')).token;
    await poll();
    setInterval(poll, 700);
  } catch (error) { notice(error.message, true); }
})();
