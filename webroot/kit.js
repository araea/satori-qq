// 两个独立安装包共用的 WebUI 基础部件。保持 ES2018 语法，直接由 Android WebView 加载。
import { ICONS } from './icons.js';

export const MODULE_ID = document.documentElement.dataset.module;
export const MODDIR = `/data/adb/modules/${MODULE_ID}`;

// ---------------------------------------------------------------- root

let seq = 0;

/** KernelSU / APatch 的 WebUI 接口：exec(命令, 选项, 回调名)，结果回调到 window 上的同名函数。 */
function exec(cmd, timeout) {
  return new Promise((resolve) => {
    const ksu = window.ksu;
    if (!ksu || typeof ksu.exec !== 'function') {
      resolve({ errno: -1, stdout: '', stderr: 'no-webui-bridge' });
      return;
    }
    const name = `satori_exec_${Date.now()}_${seq++}`;
    const finish = (errno, stdout, stderr) => {
      clearTimeout(timer);
      delete window[name];
      resolve({ errno, stdout: stdout || '', stderr: stderr || '' });
    };
    const timer = setTimeout(() => finish(-1, '', 'bridge-timeout'), timeout);
    window[name] = finish;
    try {
      ksu.exec(cmd, '{}', name);
    } catch (error) {
      finish(-1, '', String(error));
    }
  });
}

const quote = (s) => `'${String(s).replace(/'/g, `'\\''`)}'`;

/** 跑 ctl.sh 的一条子命令；输出的 key=value 行解析成对象（同名键取最后一个）。 */
export async function ctl(...args) {
  const timeout = args[0] === 'update-install' ? 180000 : args[0] === 'probe' ? 16000 : 30000;
  const r = await exec(`/system/bin/sh ${MODDIR}/ctl.sh ${args.map(quote).join(' ')}`, timeout);
  const data = kv(r.stdout);
  if (r.stderr === 'bridge-timeout') data.error = '管理器响应超时，请刷新确认结果';
  return { ok: r.errno === 0 || r.errno === '0', bridge: r.stderr !== 'no-webui-bridge', kv: data };
}

export function kv(text) {
  const out = Object.create(null);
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
  } catch (_error) {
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
  } catch (_error) {
    return null;
  }
}

/** 本机偏好（自动检查更新等）：只是便利，读写失败就当没有。 */
export function pref(key, value) {
  const k = `${MODULE_ID}.${key}`;
  try {
    if (value === undefined) return localStorage.getItem(k);
    localStorage.setItem(k, String(value));
  } catch (_error) {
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
  for (const kid of [].concat(...kids)) if (kid != null && kid !== false) el.append(kid);
  return el;
}

const SVG_NS = 'http://www.w3.org/2000/svg';

export function icon(name, cls = '') {
  const svg = document.createElementNS(SVG_NS, 'svg');
  svg.setAttribute('viewBox', '0 -960 960 960');
  svg.setAttribute('class', `icon ${cls}`.trim());
  svg.setAttribute('aria-hidden', 'true');
  const path = document.createElementNS(SVG_NS, 'path');
  path.setAttribute('d', ICONS[name] || ICONS.info);
  svg.append(path);
  return svg;
}

/** 品牌标：素材里的曲线符号，放在主色圆角容器里。 */
export function appLogo() {
  const svg = document.createElementNS(SVG_NS, 'svg');
  svg.setAttribute('viewBox', '18 18 72 72');
  svg.setAttribute('class', 'logo');
  svg.setAttribute('aria-hidden', 'true');
  const bg = document.createElementNS(SVG_NS, 'rect');
  bg.setAttribute('x', '18'); bg.setAttribute('y', '18');
  bg.setAttribute('width', '72'); bg.setAttribute('height', '72');
  bg.setAttribute('rx', '22'); bg.setAttribute('class', 'logo-bg');
  const line = document.createElementNS(SVG_NS, 'path');
  line.setAttribute('class', 'logo-line');
  line.setAttribute('d', 'M73.57 37.96C70.01 34.22 63.7 32.47 57.67 33.56C51.65 34.64 47.14 38.33 46.33 42.86C45.52 47.38 48.56 51.8 54 54C59.44 56.2 62.48 60.62 61.67 65.14C60.86 69.67 56.35 73.36 50.33 74.44C44.3 75.53 37.99 73.78 34.43 70.04');
  svg.append(bg, line);
  return svg;
}

// 属性即使写回原值，WebView 仍可能生成 MutationRecord，轮询时只提交差异。
export function setText(el, text) {
  if (el.textContent !== text) el.textContent = text;
}
export function attr(el, name, value) {
  if (el.getAttribute(name) !== String(value)) el.setAttribute(name, value);
}
export function hide(el, value) {
  if (el.hidden !== !!value) el.hidden = !!value;
}
export function disable(el, value) {
  if (el.disabled !== !!value) el.disabled = !!value;
}
export function replace(el, ...children) {
  el.textContent = '';
  el.append(...children);
}
export const note = (text) => h('p', { class: 'note', text });
export const group = (...items) => h('div', { class: 'group' }, items.map((i) => i.el || i));

function rowParts(opts) {
  const lead = opts.icon ? h('span', { class: 'lead' }, icon(opts.icon)) : null;
  const headline = h('span', { class: 'headline', text: opts.title || '' });
  const supporting = h('span', { class: 'supporting', text: opts.sub || '' });
  return { lead, headline, supporting, text: h('span', { class: 'text' }, headline, supporting) };
}

export function item(opts) {
  const parts = rowParts(opts);
  const el = h(opts.onClick ? 'button' : 'div', {
    class: `item${opts.danger ? ' danger' : ''}`, onclick: opts.onClick, type: opts.onClick ? 'button' : null,
  }, parts.lead, parts.text, opts.trailing || (opts.onClick ? icon('chevron', 'trail') : null));
  return {
    el,
    title(t) { setText(parts.headline, t); return this; },
    sub(t) { setText(parts.supporting, t || ''); return this; },
    disabled(v) { disable(el, v); return this; },
  };
}

export function switchItem(opts) {
  const parts = rowParts(opts);
  const input = h('input', { type: 'checkbox', role: 'switch' });
  const el = h('label', { class: 'item' }, parts.lead, parts.text,
    h('span', { class: 'switch' }, input, h('span', { class: 'track' }, h('span', { class: 'thumb' }, icon('check')))));
  let busy = false, disabled = false;
  function sync() {
    disable(input, busy || disabled);
    el.classList.toggle('disabled', disabled);
  }
  input.addEventListener('change', async () => {
    const task = opts.onChange(input.checked);
    if (!task || !task.then) return;
    busy = true;
    sync();
    try {
      const result = await task;
      if (result && (!result.ok || result.kv.error)) input.checked = !input.checked;
    } finally { busy = false; sync(); }
  });
  return {
    el, input,
    checked(v) { if (!busy && input.checked !== !!v) input.checked = !!v; return this; },
    disabled(v) { disabled = !!v; sync(); return this; },
    sub(t) { setText(parts.supporting, t); return this; },
  };
}

export function button(label, kind, onClick, iconName) {
  return h('button', { class: `btn ${kind}`, type: 'button', onclick: onClick },
    iconName ? icon(iconName) : null, h('span', { text: label }));
}

export function iconButton(name, label, onClick) {
  return h('button', { class: 'icon-btn', type: 'button', 'aria-label': label, title: label, onclick: onClick }, icon(name));
}

let snackTimer = 0;
let snackBar = null;
export function snack(message, action) {
  if (!snackBar) {
    snackBar = {
      text: h('span', { class: 'snack-text' }),
      btn: h('button', { class: 'snack-action', type: 'button' }),
    };
    snackBar.el = h('div', { class: 'snackbar', role: 'status' }, snackBar.text, snackBar.btn);
    document.body.append(snackBar.el);
  }
  const bar = snackBar.el;
  setText(snackBar.text, message);
  if (action && action.label) {
    snackBar.btn.hidden = false;
    setText(snackBar.btn, action.label);
    snackBar.btn.onclick = () => {
      bar.classList.remove('show');
      clearTimeout(snackTimer);
      snackBar.btn.hidden = true;
      if (action.run) action.run();
    };
  } else {
    snackBar.btn.hidden = true;
    snackBar.btn.onclick = null;
  }
  bar.classList.add('show');
  clearTimeout(snackTimer);
  snackTimer = setTimeout(() => {
    bar.classList.remove('show');
    snackBar.btn.hidden = true;
    snackBar.btn.onclick = null;
  }, action ? 6500 : 3000);
}

export function confirmDialog({ title, body, ok = '确定', danger = false }) {
  return new Promise((resolve) => {
    const origin = document.activeElement;
    const cancel = button('取消', 'text', () => dialog.close());
    const accept = button(ok, danger ? 'danger' : 'filled', () => dialog.close('ok'));
    const dialog = h('dialog', { class: 'dialog', 'aria-labelledby': 'confirm-title', 'aria-describedby': 'confirm-detail' },
      h('h2', { id: 'confirm-title', text: title }), h('p', { id: 'confirm-detail', text: body }),
      h('div', { class: 'row' }, cancel, accept));
    dialog.addEventListener('close', () => {
      dialog.remove();
      if (origin && origin.isConnected) origin.focus({ preventScroll: true });
      resolve(dialog.returnValue === 'ok');
    });
    dialog.addEventListener('click', (event) => {
      if (event.target !== dialog) return;
      const r = dialog.getBoundingClientRect();
      if (event.clientX < r.left || event.clientX > r.right || event.clientY < r.top || event.clientY > r.bottom) dialog.close();
    });
    document.body.append(dialog);
    dialog.showModal();
    cancel.focus();
  });
}

export async function copy(text, what) {
  let ok = false;
  try {
    await navigator.clipboard.writeText(text);
    ok = true;
  } catch (_error) {
    const origin = document.activeElement;
    const area = h('textarea', { readonly: true, style: 'position:fixed;top:0;left:0;opacity:0' });
    area.value = text;
    document.body.append(area);
    area.select();
    try { ok = document.execCommand('copy'); } catch (_error) { ok = false; }
    area.remove();
    if (origin && origin.isConnected) origin.focus({ preventScroll: true });
  }
  snack(ok ? `已复制${what}` : `没能复制${what}`);
  return ok;
}

// 同时至多一个探测。写入后的刷新会废弃已在途的旧快照，合并为一次补查。
export function poll(task, gap) {
  let timer = 0, running = null, pending = false;
  function refresh() {
    clearTimeout(timer);
    if (running) {
      pending = true;
      return running;
    }
    if (document.hidden) return Promise.resolve();
    running = (async () => {
      try {
        do {
          pending = false;
          await task(() => pending);
        } while (pending && !document.hidden);
      } catch (error) {
        console.error(error);
        snack('读取状态失败，请重试');
      } finally {
        running = null;
        if (!document.hidden) timer = setTimeout(refresh, gap());
      }
    })();
    return running;
  }
  document.addEventListener('visibilitychange', () => {
    if (document.hidden) clearTimeout(timer);
    else refresh();
  });
  return refresh;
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
  if (!window.crypto || !window.crypto.subtle) return null;
  const result = await ctl('update-check', 'cloud');
  const envelope = parseJson(fromB64(result.kv.manifest));
  if (!envelope || !envelope.payload || !envelope.signature) return null;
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
  if (!(wx ? /^v\d+\.\d+\.\d+$/.test(m.version) : /^\d+\.\d+\.\d+$/.test(m.version))) return false;
  const tag = wx ? m.version : `${m.versionCode}-${m.version}`;
  const file = wx ? `satori-wx-server-${tag}.zip` : 'SatoriQQ-module.zip';
  const repo = wx ? 'satori-wx' : 'satori-qq';
  return m.tag === tag && m.zipUrl === `https://github.com/araea/${repo}/releases/download/${tag}/${file}`;
}

/** 返回页首的更新与重启卡、检查行和随设备状态刷新的 sync。 */
export function updates(name, refresh, onChange) {
  const state = { installed: '', code: 0, staged: '', stagedCode: 0, manifest: null, source: '',
    checking: false, installing: false, error: '', checkedAt: Number(pref('checkedAt')) || 0 };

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
    h('h2', { text: '重启手机后生效' }), bootBody,
    h('div', { class: 'row' }, button('立即重启', 'filled', reboot, 'restart')));

  const checkRow = item({ icon: 'update', title: '检查更新', sub: '正在读取版本', onClick: () => check(true) }).disabled(true);
  const autoRow = switchItem({ icon: 'wait', title: '自动检查更新', sub: '打开管理页时检查，6 小时内不重复。安装前由你确认。',
    onChange: (on) => { pref('auto', on ? '1' : '0'); render(); } });

  function newer() {
    const m = state.manifest;
    return m && m.versionCode > Math.max(state.code, state.stagedCode) && m.version !== state.staged ? m : null;
  }

  function render() {
    const m = newer();
    hide(updCard, !m);
    attr(updCard, 'aria-busy', state.installing);
    if (m) {
      setText(updTitle, `${name} ${state.installed} → ${m.version}`);
      setText(updBody, state.installing ? '正在下载并校验安装包…' : `${state.source} · ${Math.ceil(m.size / 1024)} KiB · 安装后需重启手机`);
      hide(details, !m.notes);
      setText(updNotes, cleanNotes(m.notes));
      disable(updAction, state.installing || state.checking);
      setText(updAction.lastChild, state.installing ? '正在更新…' : '更新');
    }
    hide(bootCard, !state.staged);
    setText(bootBody, `${name} ${state.staged} 已经装好，重启手机后替换正在运行的 ${state.installed}。`);

    let sub;
    if (state.checking) sub = '正在检查…';
    else if (state.error) sub = `检查失败：${state.error}`;
    else if (m) sub = `${state.source} · 有新版本 ${m.version}`;
    else if (state.staged) sub = `${state.staged} 已安装，等待重启`;
    else if (state.manifest) sub = `${state.source} · ${state.installed} 已是最新 · ${ago(Date.now() - state.checkedAt)}检查`;
    else sub = `当前 ${state.installed || '—'}`;
    checkRow.sub(sub).disabled(!state.code || state.checking || state.installing);
    attr(checkRow.el, 'aria-busy', state.checking);
    autoRow.checked(pref('auto') !== '0');
    onChange(m ? `发现新版本 ${m.version}` : state.staged ? `${state.staged} 已安装，等待重启` : '');
  }

  async function check(manual) {
    if (state.checking || state.installing) return;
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
      // 有新版本时重新打开页面也能看到卡片。只保存检查时间，不把下载参数交给本地存储。
      pref('checkedAt', newer() ? 0 : state.checkedAt);
      pref('failedAt', 0);
      if (manual && newer()) {
        snack(`发现新版本 ${m.version}`, { label: '查看', run: () => {
          location.hash = 'manage';
          requestAnimationFrame(() => window.scrollTo(0, 0));
        } });
      } else if (manual) snack(state.staged ? '已安装，重启手机后生效' : '已是最新版本');
    } catch (error) {
      state.error = error.message || '无法检查更新';
      pref('failedAt', Date.now());
      if (manual) snack(`检查更新失败：${state.error}`);
    } finally {
      state.checking = false;
      render();
    }
  }

  async function install() {
    const m = newer();
    if (!m || state.installing || state.checking) return;
    if (!await confirmDialog({ title: `安装 ${name} ${m.version}？`, body: '将下载并校验模块，重启手机后启用。当前服务会继续运行。', ok: '安装' })) return;
    if (newer() !== m || state.installing || state.checking) return;
    state.installing = true;
    render();
    const r = await ctl('update-install', m.zipUrl, m.sha256);
    state.installing = false;
    if (r.ok && r.kv.ok === '1') {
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
      const result = await ctl('reboot');
      if (!result.ok) snack('未能重启，请使用系统电源菜单');
    }
  }

  let autoChecked = false;
  return {
    cards: [bootCard, updCard],
    list: group(checkRow, autoRow),
    /** 每次探测后调用：已安装与待生效的版本。第一次调用时按需自动检查。 */
    sync(probe) {
      if (!probe.version) {
        checkRow.sub('无法读取模块版本').disabled(true);
        return;
      }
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
