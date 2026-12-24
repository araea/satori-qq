// 页面只接收可展示的状态。保存草稿、切页和筛选都不需要再次经过管理器。
import {
  h, icon, setText, attr, replace, disable, hide, item, group, switchItem, button, iconButton, appLogo,
  snack, copy, note, confirmDialog, updates, poll,
} from './kit.js';

const PAGES = [
  ['overview', '概览', 'overview'], ['connection', '连接', 'link'],
  ['manage', '管理', 'tune'], ['diagnostics', '诊断', 'pulse'],
];

function heading(title, trailing) {
  return h('div', { class: 'heading' }, h('h2', { text: title }), trailing);
}

function navigation() {
  const links = {};
  const el = h('nav', { 'aria-label': '主导航' }, PAGES.map(([id, label, glyph]) => {
    const link = h('a', { href: '#' + id }, h('span', { class: 'indicator' }, icon(glyph)), h('span', { text: label }));
    links[id] = link;
    return link;
  }));
  const pages = {};
  for (const [id, label] of PAGES) {
    pages[id] = h('section', { class: 'page ' + id, id: 'page-' + id, 'aria-label': label, hidden: true, tabindex: '-1' });
  }
  let current = '';
  const positions = {};
  function activate() {
    const hash = location.hash.slice(1);
    const id = Object.prototype.hasOwnProperty.call(pages, hash) ? hash : 'overview';
    if (current === id) return;
    if (current) {
      positions[current] = window.scrollY;
      links[current].removeAttribute('aria-current');
      pages[current].hidden = true;
    }
    pages[id].hidden = false;
    links[id].setAttribute('aria-current', 'page');
    if (current) pages[id].focus({ preventScroll: true });
    current = id;
    document.body.dataset.page = id;
    window.scrollTo(0, positions[id] || 0);
  }
  function mark(id, text) {
    links[id].classList.toggle('marked', !!text);
    attr(links[id], 'aria-label', links[id].textContent + (text ? '，' + text : ''));
  }
  if ('scrollRestoration' in history) history.scrollRestoration = 'manual';
  window.addEventListener('hashchange', activate);
  el.addEventListener('click', event => {
    if (event.target.closest('a') === links[current]) {
      event.preventDefault();
      window.scrollTo(0, 0);
    }
  });
  return { el, pages, mark, activate, current: () => current };
}

function summaryCard(host) {
  const glyph = h('span', { class: 'glyph' });
  const title = h('h2', { 'aria-live': 'polite', text: '正在检查' });
  const detail = h('p');
  const actions = h('div', { class: 'actions' });
  const facts = ['客户端', '已在线', '监听端口'].map(label =>
    h('div', { class: 'fact' }, h('dt', { text: label }), h('dd', { text: '—' })));
  const el = h('section', { class: 'hero neutral' },
    h('div', { class: 'hero-main' },
      h('div', { class: 'eyebrow' }, glyph, host + ' · Satori v1'),
      title, detail, actions),
    document.getElementById('signal').content.cloneNode(true),
    h('dl', { class: 'facts' }, facts));
  const glyphs = { neutral: 'info', success: 'ok', warning: 'warning', error: 'error' };
  let key = '';
  return { el, set({ tone, title: t, detail: d, actions: list = [] }, values) {
    if (glyph.dataset.tone !== tone) {
      attr(el, 'class', 'hero ' + tone);
      glyph.dataset.tone = tone;
      replace(glyph, icon(glyphs[tone]));
    }
    setText(title, t);
    setText(detail, d || '');
    values.forEach((value, i) => setText(facts[i].lastChild, String(value)));
    const next = list.map(a => a.label).join('|');
    if (next !== key) {
      key = next;
      replace(actions, ...list.map((a, i) => button(a.label, i ? 'tonal' : 'filled', a.run, a.icon)));
    }
  } };
}

const TONES = {
  ok: ['check', '正常'], wait: ['wait', '等待'], fail: ['error', '异常'], info: ['pending', '待确认'],
};

function connectionPath(labels) {
  const steps = labels.map(label => h('li', { class: 'step' },
    h('span', { class: 'step-icon' }), h('b', { text: label }), h('span', { class: 'step-sub' })));
  const el = h('ol', { class: 'chain', 'aria-label': '连接链路' }, steps);
  return { el, set(values) {
    values.forEach(({ tone, sub }, i) => {
      const step = steps[i];
      if (step.dataset.tone !== tone) {
        step.dataset.tone = tone;
        replace(step.firstChild, icon(TONES[tone][0]));
      }
      setText(step.lastChild, sub || TONES[tone][1]);
    });
  } };
}

// 筛选仅改变可见行，复制报告始终使用完整快照。
function diagnostics(report) {
  const list = h('dl', { class: 'data' });
  const empty = note('本次检查没有需要关注的项目。');
  const all = button('全部', 'filter', () => select(false));
  const issues = button('需关注', 'filter', () => select(true));
  const filters = h('div', { class: 'filters', role: 'group', 'aria-label': '诊断筛选' }, all, issues);
  const rows = [];
  let filtered = false, count = 0;
  function select(v) {
    filtered = v;
    attr(all, 'aria-pressed', !v);
    attr(issues, 'aria-pressed', v);
    for (const row of rows) hide(row, v && !row.problem);
    hide(empty, !v || count > 0);
    hide(list, v && !count);
  }
  const el = h('div', {}, heading('运行诊断', button('复制报告', 'tonal', () => copy(report(), '诊断报告'), 'copy')),
    filters, list, empty, note('报告不含令牌、账号、消息内容或原始日志。'));
  return { el, set(values) {
    count = 0;
    values.forEach(({ label, value, tone, detail }, i) => {
      if (!rows[i]) {
        rows[i] = h('div', { class: 'diag-row' }, h('dt', {}, h('span', { class: 'marker' }), label), h('dd'));
        list.append(rows[i]);
      }
      const row = rows[i];
      if (row.dataset.tone !== tone) {
        row.dataset.tone = tone;
        row.problem = tone === 'error' || tone === 'warn';
        const marker = row.firstChild.firstChild;
        if (row.problem) {
          replace(marker, icon(tone === 'error' ? 'error' : 'warning'));
          attr(marker, 'role', 'img');
          attr(marker, 'aria-label', tone === 'error' ? '异常' : '提醒');
        } else {
          marker.textContent = '';
          marker.removeAttribute('role');
          marker.removeAttribute('aria-label');
        }
      }
      setText(row.children[1], String(value || '—'));
      if (detail) {
        if (!row.children[2]) row.append(h('dd', { class: 'diag-detail mono' }));
        setText(row.children[2], detail);
      } else if (row.children[2]) row.children[2].remove();
      if (row.problem) count++;
    });
    setText(all.lastChild, '全部 ' + rows.length);
    setText(issues.lastChild, '需关注 ' + count);
    select(filtered);
    return count;
  } };
}

function field(id, title, props, trailing) {
  const hint = h('span', { class: 'hint', id: id + '-hint' });
  const input = h('input', { ...props, id, autocomplete: 'off', 'aria-describedby': hint.id, enterkeyhint: 'done' });
  const el = h('div', { class: 'field' }, h('label', { for: id, text: title }),
    h('div', { class: 'box' }, input, trailing), hint);
  return { el, input, explain(error, help) {
    attr(input, 'aria-invalid', !!error);
    el.classList.toggle('invalid', !!error);
    setText(hint, error || help);
  } };
}

function editor(app, nav, reload) {
  const restartLabel = app.host === 'QQ' ? '重启 QQ' : '重启微信';
  const port = field('port', '本机端口', { inputmode: 'numeric', placeholder: String(app.defaultPort) });
  const eye = iconButton('eye', '显示令牌', () => reveal(token.input.type === 'password'));
  const token = field('token', '连接令牌', { type: 'password', autocapitalize: 'off', spellcheck: 'false',
    class: 'mono', placeholder: app.optional ? '留空则不校验' : '请输入或生成令牌' }, eye);
  function reveal(show) {
    const type = show ? 'text' : 'password';
    if (token.input.type === type) return;
    token.input.type = type;
    eye.title = show ? '隐藏令牌' : '显示令牌';
    attr(eye, 'aria-label', eye.title);
    replace(eye, icon(show ? 'eyeOff' : 'eye'));
  }
  const toggles = (app.options || []).map(([key, title, sub]) => {
    const row = switchItem({ title, sub, onChange: validate });
    return { key, row };
  });
  const save = button('保存设置', 'filled', submit, 'check');
  const reset = button('撤销更改', 'text', () => { restore(); validate(); });
  const generate = button('生成新令牌', 'text', () => {
    const bytes = crypto.getRandomValues(new Uint8Array(32));
    token.input.value = Array.from(bytes, b => b.toString(16).padStart(2, '0')).join('');
    reveal(false);
    validate();
    snack('已生成令牌，保存前可撤销');
  }, 'key');
  const status = h('p', { class: 'applied', role: 'status' });
  const el = h('div', { class: 'form' },
    h('div', { class: 'field-row' }, port.el, token.el),
    h('div', { class: 'form-tools' }, generate, reset),
    toggles.map(t => t.row.el), status, save);
  let current = null, base = '', busy = false;
  const value = () => JSON.stringify([port.input.value.trim(), token.input.value, ...toggles.map(t => t.row.input.checked)]);
  const dirty = () => !!base && base !== value();
  function restore() {
    port.input.value = String(current.port);
    token.input.value = current.token;
    for (const t of toggles) t.row.checked(current[t.key] !== false);
    base = value();
    current.conflict = false;
    reveal(false);
  }
  function validate() {
    const available = current && current.writable;
    const p = port.input.value.trim(), t = token.input.value;
    const portError = /^\d+$/.test(p) && +p >= 1024 && +p <= 65535 ? '' : '请输入 1024–65535 的整数';
    const tokenError = app.tokenError(t);
    const changed = dirty();
    port.explain(available && portError, '范围 1024–65535');
    token.explain(available && tokenError, app.tokenHelp);
    for (const input of [port.input, token.input, reset, eye]) disable(input, busy || !available);
    for (const option of toggles) option.row.disabled(busy || !available);
    disable(generate, busy || !available || !window.crypto || !window.crypto.getRandomValues);
    disable(save, busy || !available || !!portError || !!tokenError || (!changed && !current.repair));
    hide(reset, !changed);
    nav.mark('connection', changed ? '有未保存的更改' : '');
    const info = !current ? { text: '正在读取设置', tone: 'neutral' }
      : busy ? { text: '正在保存设置…', tone: 'neutral' }
      : changed && current.conflict ? { text: '设备配置已变更，撤销可载入最新设置。', tone: 'warn' }
      : changed ? { text: '有未保存的更改，切换页面仍会保留。', tone: 'warn' } : current.applied;
    setText(status, info.text);
    attr(status, 'class', 'applied ' + info.tone);
  }
  async function submit() {
    if (save.disabled || busy) return;
    if (current.conflict || current.repair) {
      if (!await confirmDialog({ title: '覆盖设备上的设置？', body: current.repair
        ? '当前配置文件无法读取，保存会重建配置。' : '设备上的设置在编辑期间发生了变化。保存将用当前输入覆盖对应的值。', ok: '覆盖', danger: true })) return;
      if (save.disabled || busy) return;
    }
    const draft = { port: Number(port.input.value.trim()), token: token.input.value };
    for (const t of toggles) draft[t.key] = t.row.input.checked;
    busy = true;
    validate();
    try {
      const result = await app.persist(draft);
      if (!result.ok || result.kv.ok !== '1') {
        snack(result.kv.error || '保存失败，已保留更改');
        return;
      }
      current = { ...current, ...draft, conflict: false, repair: false,
        applied: { text: '已保存，重启应用后生效。', tone: 'warn' } };
      restore();
      snack('已保存，重启应用后生效', { label: restartLabel, run: app.restart });
      reload();
    } finally {
      busy = false;
      validate();
    }
  }
  for (const input of [port.input, token.input]) {
    input.addEventListener('input', validate);
    input.addEventListener('keydown', event => {
      if (event.key === 'Enter' && !event.isComposing) { event.preventDefault(); submit(); }
    });
  }
  window.addEventListener('hashchange', () => reveal(false));
  document.addEventListener('visibilitychange', () => { if (document.hidden) reveal(false); });
  function sync(next) {
    if (busy) return;
    const incoming = JSON.stringify([String(next.port), next.token, ...toggles.map(t => next[t.key] !== false)]);
    const editing = dirty() || [port.input, token.input].includes(document.activeElement);
    const conflict = editing && next.writable && incoming !== base;
    if (!next.writable) reveal(false);
    current = { ...next, conflict };
    if (next.writable && incoming !== base && (!editing || incoming === value())) restore();
    validate();
  }
  return { el, sync };
}

function copyRow(glyph, label, run) {
  const row = item({ icon: glyph, onClick: run, trailing: icon('copy', 'trail') });
  attr(row.el, 'aria-label', label);
  const description = row.el.querySelector('.text');
  description.id = 'copy-' + label;
  attr(row.el, 'aria-describedby', description.id);
  return row;
}

export function dashboard(app) {
  const nav = navigation();
  const { overview, connection, manage, diagnostics: diagnosticsPage } = nav.pages;
  const host = app.host;
  const hostSuffix = host === 'QQ' ? ' QQ' : host;
  const hostInline = host === 'QQ' ? ' QQ ' : host;
  const summary = summaryCard(host);
  const chain = connectionPath(app.labels);
  const diag = diagnostics(app.report);
  const version = h('span', { class: 'version' });
  const pill = h('a', { class: 'status', href: '#overview' });
  const reload = iconButton('refresh', '刷新状态', async () => {
    if (reload.disabled) return;
    disable(reload, true);
    attr(reload, 'aria-busy', true);
    try {
      await Promise.all([refresh(), new Promise(resolve => setTimeout(resolve, 420))]);
    } finally {
      disable(reload, false);
      attr(reload, 'aria-busy', false);
    }
  });
  const header = h('header', { class: 'bar' }, h('div', { class: 'bar-content' },
    h('div', { class: 'brand' }, appLogo(), h('h1', { text: app.name }), version),
    nav.el, h('div', { class: 'bar-end' }, pill, reload)));
  const pending = h('a', { class: 'update-link', hidden: true, href: '#manage',
    onclick: () => { window.addEventListener('hashchange', () => window.scrollTo(0, 0), { once: true }); } }, icon('update'), h('span'), icon('chevron'));
  const up = updates(app.name, () => refresh(), message => {
    hide(pending, !message);
    setText(pending.children[1], message);
    nav.mark('manage', message);
  });
  const notice = h('p');
  const alert = h('section', { class: 'alert-card', hidden: true, 'aria-live': 'polite' },
    icon('warning'), notice, button('通知设置', 'text', app.notify));
  const form = editor(app, nav, () => refresh());
  const moduleSwitch = switchItem({ icon: 'power', title: '模块开关', onChange: app.enable });
  const guardSwitch = switchItem({ icon: 'shield', title: '保活看守', onChange: app.guard });
  const restart = item({ icon: 'restart', title: '重启' + hostSuffix, sub: '应用新设置，连接会短暂中断', onClick: app.restart });
  const notify = item({ icon: 'bell', title: '通知设置', sub: '通知权限与「' + app.name + '服务状态」', onClick: app.notify });
  const background = app.background && item({ icon: 'settings', title: '后台运行设置', sub: '调整微信的后台耗电限制', onClick: app.background });
  const stop = item({ icon: 'power', title: '停止保活并关闭' + hostSuffix, sub: '暂停自动拉起，直到再次开启看守', onClick: app.stop, danger: true });
  const open = button('打开' + hostSuffix, 'tonal', app.open, 'open');
  const log = h('pre', { class: 'diag-log' });
  const logs = h('details', { class: 'logs', hidden: true }, h('summary', { text: '最近日志（仅本机可见）' }), log);
  const endpoint = copyRow('link', '复制连接地址', () => copy(address(), '连接地址'));
  const token = copyRow('key', '复制令牌', () => copy(saved.token, '令牌'));
  const yaml = button('复制 Koishi 配置', 'filled', () => {
    const value = saved.token.replace(/'/g, "''");
    copy(`plugins:
  server:
    port: 5140
    selfUrl: 'http://127.0.0.1:5140'
  assets-local: {}
  adapter-satori:
    endpoint: '${address()}'
    token: '${value}'`, 'Koishi 配置');
  }, 'copy');
  let saved;
  const address = () => 'http://127.0.0.1:' + saved.port;
  const http = copyRow('link', '复制 HTTP API 地址', () => copy(address() + '/v1', 'HTTP API 地址'));
  const ws = copyRow('pulse', '复制 WebSocket 地址', () => copy(address().replace('http:', 'ws:') + '/v1/events', '事件地址'));
  const go = (text, id) => h('a', { class: 'more', href: '#' + id, 'aria-label': id === 'connection' ? '连接设置' : text }, text, icon('chevron'));
  const settingsPending = h('a', { class: 'pending-link', hidden: true, href: '#connection' },
    icon('wait'), '新设置待生效', icon('chevron'));
  const apply = button('重启' + hostInline + '使设置生效', 'tonal', app.restart, 'restart');
  const diagLink = go('查看诊断', 'diagnostics');
  overview.append(summary.el, pending, alert,
    h('div', { class: 'columns' },
      h('section', {}, heading('连接链路', diagLink), chain.el),
      h('section', {}, heading('客户端接入', go('设置', 'connection')), settingsPending,
        group(endpoint, token), h('div', { class: 'row shortcuts' }, yaml, open))));
  connection.append(h('div', { class: 'columns' },
    h('section', {}, heading('连接设置'), form.el, apply),
    h('section', {}, heading('接口地址'), group(http, ws),
      note('地址来自已保存的配置，仅供本机客户端使用。设置令牌后，客户端也要填写相同的令牌。'),
      note('保存后请重启' + hostSuffix + '。概览页可直接复制 Koishi 配置。'))));
  manage.append(...up.cards, h('div', { class: 'columns' },
    h('section', {}, heading('运行管理'), group(moduleSwitch, guardSwitch, restart, notify, ...(background ? [background] : [])),
      note('关闭管理页不影响服务。常驻通知和唤醒锁由模块自动管理。')),
    h('section', {}, heading('模块更新'), up.list, note('优先从阿里云检查更新，失败时切换到 GitHub。安装后需重启手机。'),
      heading('停止运行'), group(stop))));
  diagnosticsPage.append(diag.el, logs);
  document.querySelector('.startup').remove();
  document.body.append(header, h('main', {}, ...Object.values(nav.pages)));
  nav.activate();
  // Android 的文字缩放可以独立于视口宽度。比较实际标题字号，超大字切换为纵向链路。
  const headingText = header.querySelector('h1');
  function measure() {
    const em = parseFloat(getComputedStyle(headingText).fontSize) / 1.3125;
    const height = innerHeight - parseFloat(getComputedStyle(header).paddingTop) - parseFloat(getComputedStyle(nav.el).paddingBottom);
    const small = innerWidth < 800 && em <= 17;
    document.body.classList.toggle('large-type', innerWidth < em * 17.5);
    document.body.classList.toggle('compact', small && height < 780);
    document.body.classList.toggle('short', small && height < 690);
  }
  measure();
  window.addEventListener('resize', measure);
  if (window.ResizeObserver) {
    const sizing = new ResizeObserver(measure);
    sizing.observe(headingText);
    sizing.observe(header, { box: 'border-box' });
    sizing.observe(nav.el, { box: 'border-box' });
  }

  let stable = 0, lastCheck = 0;
  function render() {
    const data = app.view();
    const { info, config, module, installed, running, guard, rows } = data;
    saved = config;
    setText(version, data.version || '');
    attr(pill, 'class', 'status ' + info.tone);
    setText(pill, info.title);
    attr(pill, 'aria-label', info.title + '，返回概览');
    summary.set(info, data.stats);
    chain.set(data.steps);
    hide(alert, !data.notice);
    if (data.notice) setText(notice, data.notice);
    const unavailable = !config.copyable;
    endpoint.title(unavailable ? '地址不可用' : address()).sub('Satori 地址 · 仅本机').disabled(unavailable);
    token.title('连接令牌').sub(unavailable ? '暂不可用' : config.token ? '已设置 · ' + config.token.length + ' 位' : '未设置，无需令牌')
      .disabled(unavailable || !config.token);
    http.title('HTTP API').sub(unavailable ? '地址不可用' : address() + '/v1').disabled(unavailable);
    ws.title('WebSocket 事件').sub(unavailable ? '地址不可用' : address().replace('http:', 'ws:') + '/v1/events').disabled(unavailable);
    disable(yaml, unavailable);
    disable(open, !installed);
    hide(settingsPending, !data.pending);
    hide(apply, !data.pending || !installed || !running);
    disable(apply, data.restarting);
    form.sync(config);
    moduleSwitch.checked(running).disabled(!module)
      .sub(!module ? '模块不可用' : running ? '已开启 · 服务随' + hostInline + '启动' : '已关闭 · 服务、通知和保活已停止');
    guardSwitch.checked(guard.on).disabled(!module || !guard.available || !running).sub(guard.text);
    restart.disabled(!installed || !running || data.restarting);
    notify.disabled(!installed);
    if (background) background.disabled(!installed);
    stop.disabled(!installed || !guard.available);
    const issues = diag.set(rows);
    setText(diagLink.firstChild, issues ? '需关注 ' + issues + ' 项' : '查看诊断');
    attr(diagLink, 'aria-label', issues ? '查看诊断，需关注 ' + issues + ' 项' : '查看诊断');
    hide(logs, !data.log);
    setText(log, data.log || '');
    if (!data.log && logs.open) logs.open = false;
  }

  const refresh = poll(async obsolete => {
    const result = await app.probe();
    if (obsolete()) return;
    lastCheck = Date.now();
    const snapshot = app.read(result);
    up.sync(snapshot);
    render();
    stable = app.ready() ? stable + 1 : 0;
  }, () => stable >= 3 && nav.current() !== 'diagnostics' ? 12000 : 4000);
  window.addEventListener('hashchange', () => {
    if (nav.current() === 'diagnostics' && Date.now() - lastCheck > 4000) refresh();
  });
  render();
  refresh();
  return { refresh, render };
}
