// 知弦管理页的共用部件：root 调用、列表与开关、提示条与对话框、更新流程。
// 所有 root 动作都经模块自带的 ctl.sh，界面这边只拼参数、不拼脚本。
import { ICONS } from './icons.js';

export const MODULE_ID = document.documentElement.dataset.module;
export const MODDIR = `/data/adb/modules/${MODULE_ID}`;

// ---------------------------------------------------------------- root

let seq = 0;

/** KernelSU / APatch 的 WebUI 接口：exec(命令, 选项, 回调名)，结果回调到 window 上的同名函数。 */
export function exec(cmd) {
  return new Promise((resolve) => {
    const ksu = window.ksu;
    if (!ksu || typeof ksu.exec !== 'function') {
      resolve({ errno: -1, stdout: '', stderr: 'no-webui-bridge' });
      return;
    }
    const name = `satori_exec_${Date.now()}_${seq++}`;
    window[name] = (errno, stdout, stderr) => {
      delete window[name];
      resolve({ errno, stdout: stdout || '', stderr: stderr || '' });
    };
    try {
      ksu.exec(cmd, '{}', name);
    } catch (error) {
      delete window[name];
      resolve({ errno: -1, stdout: '', stderr: String(error) });
    }
  });
}

const quote = (s) => `'${String(s).replace(/'/g, `'\\''`)}'`;

/** 跑 ctl.sh 的一条子命令；输出的 key=value 行解析成对象（同名键取最后一个）。 */
export async function ctl(...args) {
  const r = await exec(`/system/bin/sh ${MODDIR}/ctl.sh ${args.map(quote).join(' ')}`);
  return { ok: r.errno === 0, bridge: r.stderr !== 'no-webui-bridge', kv: kv(r.stdout), out: r.stdout };
}

export function kv(text) {
  const out = {};
  for (const line of text.split('\n')) {
    const eq = line.indexOf('=');
    if (eq > 0) out[line.slice(0, eq)] = line.slice(eq + 1).trim();
  }
  return out;
}

export function fromB64(s) {
  if (!s) return null;
  try {
    return new TextDecoder().decode(Uint8Array.from(atob(s), (c) => c.charCodeAt(0)));
  } catch {
    return null;
  }
}

export function toB64(s) {
  let bin = '';
  for (const b of new TextEncoder().encode(s)) bin += String.fromCharCode(b);
  return btoa(bin);
}

export function parseJson(s) {
  if (!s) return null;
  try {
    const v = JSON.parse(s);
    return v && typeof v === 'object' ? v : null;
  } catch {
    return null;
  }
}

/** 本机偏好（自动检查更新等）：只是便利，读写失败就当没有。 */
export function pref(key, value) {
  const k = `${MODULE_ID}.${key}`;
  try {
    if (value === undefined) return localStorage.getItem(k);
    localStorage.setItem(k, String(value));
  } catch {
    // 私密窗口、预览等环境里 localStorage 可能不可用。
  }
  return null;
}

// ---------------------------------------------------------------- 视图

export function h(tag, props = {}, ...kids) {
  const el = document.createElement(tag);
  for (const [k, v] of Object.entries(props)) {
    if (v == null || v === false) continue;
    if (k === 'class') el.className = v;
    else if (k === 'text') el.textContent = v;
    else if (k.startsWith('on')) el.addEventListener(k.slice(2), v);
    else el.setAttribute(k, v === true ? '' : v);
  }
  for (const kid of kids.flat()) if (kid != null && kid !== false) el.append(kid);
  return el;
}

export function icon(name, cls = '') {
  const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
  svg.setAttribute('viewBox', '0 -960 960 960');
  svg.setAttribute('class', `icon ${cls}`.trim());
  svg.setAttribute('aria-hidden', 'true');
  const path = document.createElementNS('http://www.w3.org/2000/svg', 'path');
  path.setAttribute('d', ICONS[name] || '');
  svg.append(path);
  return svg;
}

/** 只在文字真的变了时才改，轮询不会让读屏器反复朗读。 */
export function setText(el, text) {
  if (el.textContent !== text) el.textContent = text;
}

export const section = (title, id) => h('h2', { class: 'section-title', text: title, id, tabindex: id ? '-1' : null });
export const note = (text) => h('p', { class: 'note', text });
export const group = (...items) => h('div', { class: 'group' }, items.map((i) => i.el || i));

function rowParts(opts) {
  const lead = opts.icon ? h('span', { class: 'lead' }, icon(opts.icon)) : null;
  const headline = h('span', { class: 'headline', text: opts.title || '' });
  const supporting = h('span', { class: 'supporting', text: opts.sub || '' });
  return { lead, headline, supporting, text: h('span', { class: 'text' }, headline, supporting) };
}

function rowApi(el, parts) {
  return {
    el,
    title(t) { setText(parts.headline, t); return this; },
    sub(t) { setText(parts.supporting, t); parts.supporting.hidden = !t; return this; },
    lead(name, tone) {
      if (!parts.lead) return this;
      if (parts.lead.dataset.icon !== name) {
        parts.lead.replaceChildren(icon(name));
        parts.lead.dataset.icon = name;
      }
      parts.lead.className = `lead ${tone || ''}`.trim();
      return this;
    },
    disabled(off) { el.classList.toggle('disabled', !!off); if ('disabled' in el) el.disabled = !!off; return this; },
  };
}

/** 一行：静态（没有 onClick）或可点。trailing 放在右侧（例如复制按钮）。 */
export function item(opts) {
  const parts = rowParts(opts);
  const tag = opts.onClick ? 'button' : 'div';
  const el = h(tag, { class: `item${opts.danger ? ' danger' : ''}`, onclick: opts.onClick, type: opts.onClick ? 'button' : null },
    parts.lead, parts.text, opts.trailing);
  const api = rowApi(el, parts);
  api.sub(opts.sub || '');
  return api;
}

/** 带开关的一行。拨动后先停在用户拨到的位置，由 onChange 的结果决定最终状态。 */
export function switchItem(opts) {
  const parts = rowParts(opts);
  const input = h('input', { type: 'checkbox', role: 'switch' });
  const el = h('label', { class: 'item' }, parts.lead, parts.text,
    h('span', { class: 'switch' }, input, h('span', { class: 'track' }, h('span', { class: 'thumb' }))));
  input.addEventListener('change', () => opts.onChange && opts.onChange(input.checked));
  const api = rowApi(el, parts);
  api.checked = (v) => { input.checked = !!v; return api; };
  api.disabled = (off) => { input.disabled = !!off; el.classList.toggle('disabled', !!off); return api; };
  api.sub(opts.sub || '');
  return api;
}

export function button(label, kind, onClick, iconName) {
  return h('button', { class: `btn ${kind}`, type: 'button', onclick: onClick }, iconName ? icon(iconName) : null, label);
}

export function iconButton(name, label, onClick) {
  return h('button', { class: 'icon-btn', type: 'button', 'aria-label': label, title: label, onclick: onClick }, icon(name));
}

export function appLogo() {
  const ns = 'http://www.w3.org/2000/svg';
  const svg = document.createElementNS(ns, 'svg');
  svg.setAttribute('viewBox', '18 18 72 72');
  svg.setAttribute('class', 'logo');
  svg.setAttribute('aria-hidden', 'true');
  const bg = document.createElementNS(ns, 'rect');
  bg.setAttribute('x', '18'); bg.setAttribute('y', '18');
  bg.setAttribute('width', '72'); bg.setAttribute('height', '72');
  bg.setAttribute('rx', '22'); bg.setAttribute('class', 'logo-bg');
  const line = document.createElementNS(ns, 'path');
  line.setAttribute('class', 'logo-line');
  line.setAttribute('d', 'M73.57 37.96C70.01 34.22 63.7 32.47 57.67 33.56C51.65 34.64 47.14 38.33 46.33 42.86C45.52 47.38 48.56 51.8 54 54C59.44 56.2 62.48 60.62 61.67 65.14C60.86 69.67 56.35 73.36 50.33 74.44C44.3 75.53 37.99 73.78 34.43 70.04');
  svg.append(bg, line);
  return svg;
}

export function barButton(name, label, onClick) {
  return h('button', { class: 'bar-btn', type: 'button', 'aria-label': label, title: label, onclick: onClick },
    icon(name), h('span', { text: label }));
}

/** 状态卡片：语调决定容器色与图标，右侧给一组紧凑指标，一屏之内同时看到结论与关键数字。 */
export function hero(label, options = {}) {
  const glyph = h('span', { class: 'glyph' });
  const title = h('h3', { 'aria-live': 'polite', text: '正在检查' });
  const detail = h('p', { 'aria-live': 'polite' });
  const actions = h('div', { class: 'actions' });
  const facts = [];
  const valueNodes = (options.stats || []).map((stat) => {
    const value = h('b', { text: '—' });
    facts.push(h('div', { class: 'fact' }, h('span', { text: stat.label }), value));
    return value;
  });
  const factBox = facts.length ? h('div', { class: 'hero-facts' }, facts) : null;
  const el = h('section', { class: 'hero neutral' },
    h('div', { class: 'hero-main' },
      h('div', { class: 'label' }, glyph, h('span', { class: 'eyebrow', text: label })),
      title, detail, actions),
    factBox);
  const glyphs = { neutral: 'info', success: 'ok', warning: 'pending', error: 'error' };
  let key = '';
  return {
    el,
    set({ tone, title: t, detail: d, actions: list = [] }) {
      el.className = `hero ${tone}`;
      if (glyph.dataset.tone !== tone) {
        glyph.replaceChildren(icon(glyphs[tone] || 'info'));
        glyph.dataset.tone = tone;
      }
      setText(title, t);
      setText(detail, d || '');
      const next = JSON.stringify(list.map((a) => [a.label, a.icon || '', a.kind || '']));
      if (next !== key) {
        key = next;
        actions.replaceChildren(...list.map((a, i) => button(
          a.label, a.kind || (i === 0 ? 'filled' : 'tonal'), a.run, a.icon || null)));
      }
    },
    setStat(index, text) {
      if (valueNodes[index]) setText(valueNodes[index], text);
    },
  };
}

/** 三段式链路：每个环节一枚状态图标 + 一句短说明，横向排开，一屏能扫完。 */
export function stepper(labels) {
  const STEP_ICON = { ok: 'check', wait: 'pending', fail: 'error', info: 'info' };
  const nodes = labels.map((label) => {
    const iconSlot = h('span', { class: 'step-icon' });
    const title = h('b', { text: label });
    const sub = h('span', { class: 'step-sub', text: '检查中' });
    const el = h('div', { class: 'step info' }, iconSlot, h('span', { class: 'step-text' }, title, sub));
    return { el, iconSlot, title, sub };
  });
  return {
    el: h('div', { class: 'chain' }, nodes.map((n) => n.el)),
    set(items) {
      items.forEach((it, i) => {
        const n = nodes[i];
        if (!n) return;
        const tone = it.tone || 'info';
        if (n.el.dataset.tone !== tone) {
          n.el.className = `step ${tone}`;
          n.el.dataset.tone = tone;
          n.iconSlot.replaceChildren(icon(STEP_ICON[tone] || 'info'));
        }
        setText(n.title, it.title || labels[i]);
        setText(n.sub, it.sub || '');
      });
    },
  };
}

/** 定义列表：标签与值一一对应，带语义色点，宽屏自动排成两列。 */
export function dataList(labels) {
  const items = labels.map((l) => (typeof l === 'string' ? { label: l } : l));
  const dots = items.map(() => h('span', { class: 'diag-dot neutral' }));
  const values = items.map(() => h('dd', { text: '—' }));
  const rows = items.map((it, i) => h('div', { class: 'diag-row' },
    h('dt', {}, dots[i], h('span', { text: it.label })), values[i]));
  const el = h('dl', { class: 'data compact' }, rows);
  return {
    el,
    set(list, tones = []) {
      list.forEach((v, i) => {
        if (values[i]) setText(values[i], v);
        if (dots[i]) dots[i].className = `diag-dot ${tones[i] || 'neutral'}`;
      });
    },
  };
}

let snackTimer = 0;
export function snack(message) {
  let bar = document.querySelector('.snackbar');
  if (!bar) {
    bar = h('div', { class: 'snackbar', role: 'status' });
    document.body.append(bar);
  }
  bar.textContent = message;
  bar.classList.add('show');
  clearTimeout(snackTimer);
  snackTimer = setTimeout(() => bar.classList.remove('show'), 3400);
}

export function confirmDialog({ title, body, ok = '确定', danger = false }) {
  return new Promise((resolve) => {
    const origin = document.activeElement;
    const done = (value) => {
      scrim.remove();
      if (origin?.isConnected) origin.focus({ preventScroll: true });
      resolve(value);
    };
    const cancel = button('取消', 'text', () => done(false));
    const accept = button(ok, danger ? 'danger' : 'filled', () => done(true));
    const scrim = h('div', {
      class: 'scrim',
      onclick: (e) => e.target === scrim && done(false),
      onkeydown: (e) => {
        if (e.key === 'Escape') done(false);
        if (e.key === 'Tab') {
          e.preventDefault();
          (document.activeElement === cancel ? accept : cancel).focus();
        }
      },
    }, h('div', { class: 'dialog', role: 'alertdialog', 'aria-modal': 'true',
      'aria-labelledby': 'confirm-title', 'aria-describedby': body ? 'confirm-detail' : null },
      h('h4', { id: 'confirm-title', text: title }), body ? h('p', { id: 'confirm-detail', text: body }) : null,
      h('div', { class: 'row' }, cancel, accept)));
    document.body.append(scrim);
    cancel.focus();
  });
}

export async function copy(text, what) {
  let ok = false;
  try {
    await navigator.clipboard.writeText(text);
    ok = true;
  } catch {
    const area = h('textarea', { style: 'position:fixed;opacity:0' });
    area.value = text;
    document.body.append(area);
    area.select();
    try { ok = document.execCommand('copy'); } catch { ok = false; }
    area.remove();
  }
  snack(ok ? `已复制${what}` : `没能复制${what}`);
}

/** 顶栏：品牌、实时状态胶囊、常用跳转与刷新。 */
export function topBar(title, subtitle, statusNode, actions = []) {
  const el = h('header', { class: 'bar' },
    h('div', { class: 'bar-content' },
      h('div', { class: 'brand' },
        appLogo(),
        h('div', { class: 'brand-text' }, h('h1', { text: title }), h('span', { class: 'sub', text: subtitle }))),
      statusNode,
      h('div', { class: 'bar-actions' }, actions)));
  addEventListener('scroll', () => el.classList.toggle('lifted', scrollY > 6), { passive: true });
  return el;
}

/** 轮询：页面可见时每隔 gap 毫秒跑一次 task（上一次跑完才排下一次），回到前台立即跑。 */
export function poll(task, gap) {
  let timer = 0;
  let running = false;
  const run = async () => {
    clearTimeout(timer);
    if (running) return;
    running = true;
    try { await task(); } finally { running = false; }
    if (document.visibilityState === 'visible') timer = setTimeout(run, gap);
  };
  document.addEventListener('visibilitychange', () => document.visibilityState === 'visible' && run());
  return run;
}

export function duration(ms) {
  const minutes = Math.max(0, Math.floor(ms / 60000)), hours = Math.floor(minutes / 60), days = Math.floor(hours / 24);
  if (days > 0) return `${days} 天 ${hours % 24} 小时`;
  if (hours > 0) return `${hours} 小时 ${minutes % 60} 分`;
  return minutes < 1 ? '不到 1 分钟' : `${minutes} 分钟`;
}

export function ago(ms) {
  const s = Math.max(0, Math.floor(ms / 1000));
  if (s < 60) return '刚刚';
  if (s < 3600) return `${Math.floor(s / 60)} 分钟前`;
  if (s < 86400) return `${Math.floor(s / 3600)} 小时前`;
  return `${Math.floor(s / 86400)} 天前`;
}

// ---------------------------------------------------------------- 更新

const CHECK_OK_GAP = 6 * 3600e3;
const CHECK_FAIL_GAP = 30 * 60e3;

// 只接受维护者在发布机上签过的原始清单。旧 WebView 没有 WebCrypto 时直接回到 GitHub。
const UPDATE_KEY = 'MIIBojANBgkqhkiG9w0BAQEFAAOCAY8AMIIBigKCAYEAk/8P/QaS2scPYY1vCd7Vs2Ntdg1PpA1oQXqJ2InVdtvvvqLUovwt9RktEDc+bvLWgpTBGB/rCi//XI7WXeA/uFfoE7rAtUehb9eyQs5rjCaTnvLoKQNqL6Zekuc/kTqhNrN40LNZk8we9e9PIWJGqAsY55YY56/N5js+TVtPzMgxcTtMj1jzWsZcbb+h5JTlVvMpEAxs450zkerkAwurYA10/J5E9jFA/PjDf9GGmDtI4fG0v+bto7Sf2XZCMuE2Mjcek5jacy2GboFpPKy/kMCVdO28FvIwes/+Vm8sBgpd+hJwEdNm+C68OoBTpCWyyUbrEP+zm9tlJyjU7rpd8GZDP78Z3tcB2N81d9rr/NtC9Zci87dNGI2RCw1JMEelrDriLqMswIODuXuWntaKXyrxk18HNyEj4R+fZnM75JPZfwLmJyUzbxJvI2Z32u7OmSH2fqS1knaquwT95EWqlr9oasDezU2ossnZugAp2f2lQhS1I/fKSrjDMIzklYOXAgMBAAE=';
const bytes = (text) => Uint8Array.from(atob(text), c => c.charCodeAt(0));

async function cloudManifest() {
  if (!window.crypto?.subtle) return null;
  const result = await ctl('update-check', 'cloud');
  const envelope = parseJson(fromB64(result.kv.manifest));
  if (!envelope?.payload || !envelope.signature) return null;
  const key = await crypto.subtle.importKey('spki', bytes(UPDATE_KEY),
    { name: 'RSASSA-PKCS1-v1_5', hash: 'SHA-256' }, false, ['verify']);
  const data = bytes(envelope.payload);
  if (!await crypto.subtle.verify('RSASSA-PKCS1-v1_5', key, bytes(envelope.signature), data)) return null;
  return parseJson(new TextDecoder().decode(data));
}

// 把项目、构建号、标签、路径绑在一起，避免两个模块误用彼此的清单。
function validRelease(m) {
  if (!m || !Number.isSafeInteger(m.versionCode) || m.versionCode <= 0 || typeof m.version !== 'string'
      || !/^[0-9a-f]{64}$/.test(m.sha256 || '') || !Number.isSafeInteger(m.size) || m.size < 1) return false;
  const wx = MODULE_ID === 'satori_wx';
  if (!(wx ? /^v\d+\.\d+\.\d+$/ : /^\d+\.\d+\.\d+$/).test(m.version)) return false;
  const tag = wx ? m.version : `${m.versionCode}-${m.version}`;
  const file = wx ? `satori-wx-server-${tag}.zip` : 'SatoriQQ-module.zip';
  const repo = wx ? 'satori-wx' : 'satori-qq';
  return m.tag === tag && m.zipUrl === `https://github.com/araea/${repo}/releases/download/${tag}/${file}`;
}

/** 返回页首的更新与重启卡、检查行和随设备状态刷新的 sync。 */
export function updates(name, refresh) {
  const state = { installed: '', code: 0, staged: '', stagedCode: 0, manifest: null, source: '', checking: false, installing: false, error: '', checkedAt: Number(pref('checkedAt')) || 0 };

  const updTitle = h('h2');
  const updBody = h('p');
  const updNotes = h('div', { class: 'notes' });
  const details = h('details', { class: 'release-notes' }, h('summary', { text: '更新内容' }), updNotes);
  const updAction = button('更新', 'filled', install, 'download');
  const updCard = h('section', { class: 'card update', hidden: true },
    h('span', { class: 'card-kicker', text: '发现新版本' }), updTitle, updBody, details,
    h('div', { class: 'row' }, updAction));

  const bootBody = h('p');
  const bootCard = h('section', { class: 'card boot', hidden: true },
    h('span', { class: 'card-kicker', text: '等待重启手机' }), h('h2', { text: '重启手机后生效' }), bootBody,
    h('div', { class: 'row' }, button('立即重启', 'filled', reboot, 'restart')));

  const checkRow = item({ icon: 'update', title: '检查更新', onClick: () => check(true) });
  const autoRow = switchItem({ icon: 'wait', title: '自动检查更新', sub: '打开管理页时检查，6 小时内不重复。安装前由你确认。',
    onChange: (on) => { pref('auto', on ? '1' : '0'); render(); } });

  function newer() {
    const m = state.manifest;
    return m && m.versionCode > Math.max(state.code, state.stagedCode) && m.version !== state.staged ? m : null;
  }

  function render() {
    const m = newer();
    updCard.hidden = !m;
    updCard.setAttribute('aria-busy', String(state.installing));
    if (m) {
      setText(updTitle, `${name} ${state.installed} → ${m.version}`);
      setText(updBody, state.installing ? '正在下载并校验安装包…' : `${state.source} · ${Math.ceil(m.size / 1024)} KiB · 安装后需重启手机`);
      details.hidden = !m.notes;
      setText(updNotes, cleanNotes(m.notes));
      updAction.disabled = state.installing || state.checking;
      updAction.lastChild.textContent = state.installing ? '正在更新…' : '更新';
    }
    bootCard.hidden = !state.staged;
    setText(bootBody, `${name} ${state.staged} 已经装好，重启手机后替换正在运行的 ${state.installed}。`);

    let sub;
    if (state.checking) sub = '正在检查…';
    else if (state.error) sub = `检查失败：${state.error}`;
    else if (m) sub = `${state.source} · 有新版本 ${m.version}`;
    else if (state.staged) sub = `${state.staged} 已安装，等待重启`;
    else if (state.manifest) sub = `${state.source} · ${state.installed} 已是最新 · ${ago(Date.now() - state.checkedAt)}检查`;
    else sub = `当前 ${state.installed || '—'}`;
    checkRow.sub(sub).disabled(state.checking || state.installing);
    checkRow.el.setAttribute('aria-busy', String(state.checking));
    autoRow.checked(pref('auto') !== '0');
  }

  async function check(manual) {
    if (state.checking) return;
    state.checking = true;
    state.error = '';
    render();
    try {
      let m = await cloudManifest().catch(() => null);
      let source = '阿里云 · 已验签';
      if (!validRelease(m) || m.versionCode < state.code) {
        source = 'GitHub';
        const r = await ctl('update-check');
        m = parseJson(fromB64(r.kv.manifest));
        if (!validRelease(m)) throw new Error('两个来源都未能提供有效清单，请稍后重试');
        if (m.versionCode < state.code) throw new Error('更新源尚未同步当前版本');
      }
      state.source = source;
      state.manifest = m;
      state.checkedAt = Date.now();
      pref('checkedAt', newer() ? 0 : state.checkedAt);
      pref('failedAt', 0);
      if (manual && !newer()) snack(state.staged ? '已安装，重启手机后生效' : '已是最新版本');
    } catch (error) {
      state.error = error.message || '无法检查更新';
      pref('failedAt', Date.now());
    } finally {
      state.checking = false;
      render();
    }
  }

  async function install() {
    const m = newer();
    if (!m || state.installing) return;
    state.installing = true;
    render();
    const r = await ctl('update-install', m.zipUrl, m.sha256);
    state.installing = false;
    if (r.kv.ok === '1') {
      snack(`${name} ${m.version} 已安装，重启手机后生效`);
      state.staged = m.version;
      state.stagedCode = m.versionCode;
      refresh();
    } else {
      snack(r.kv.error || '更新失败');
    }
    render();
  }

  async function reboot() {
    if (await confirmDialog({ title: '现在重启手机？', body: `重启后${name}换成新版本。正在进行的通话、下载等会被中断。`, ok: '重启' })) {
      ctl('reboot');
    }
  }

  let autoChecked = false;
  return {
    cards: [bootCard, updCard],
    list: group(checkRow, autoRow),
    /** 每次探测后调用：已安装与待生效的版本。第一次调用时按需自动检查。 */
    sync(probe) {
      state.installed = probe.version || '';
      state.code = Number(probe.version_code) || 0;
      state.stagedCode = Number(probe.update_code) || 0;
      state.staged = probe.update === '1' ? (probe.update_version || '新版本') : '';
      render();
      if (autoChecked || !state.code) return;
      autoChecked = true;
      const failedAt = Number(pref('failedAt')) || 0;
      const now = Date.now();
      if (pref('auto') !== '0' && now - state.checkedAt > CHECK_OK_GAP && now - failedAt > CHECK_FAIL_GAP) check(false);
    },
  };
}

/** 更新说明是 Markdown：去掉标题井号、强调与代码标记，留下能直接读的文字。 */
function cleanNotes(text) {
  return String(text || '')
    .replace(/^#+\s*/gm, '')
    .replace(/\*\*(.+?)\*\*/g, '$1')
    .replace(/`([^`]+)`/g, '$1')
    .replace(/\[([^\]]+)\]\([^)]+\)/g, '$1')
    .trim();
}
