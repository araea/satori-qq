// 知弦 / 知言管理页共享 UI 内核：root 桥接、状态轮询、组件、导航、主题与更新。
// classic script（ES2018 语法，Chromium 89+ 可用），index.html 用 defer 按顺序加载。
var Satori = (function () {
  'use strict';

  var doc = document, root = doc.documentElement;
  var MODULE_ID = root.dataset.module;
  var MODDIR = '/data/adb/modules/' + MODULE_ID;
  var SVG_NS = 'http://www.w3.org/2000/svg';

  // ------------------------------------------------------------ 图标（自绘 24 栅格线性图标，统一线帽与线宽）
  var ICONS = {
    overview: '<rect x="3.5" y="3.5" width="7" height="7" rx="1.8"/><rect x="13.5" y="3.5" width="7" height="7" rx="1.8"/><rect x="3.5" y="13.5" width="7" height="7" rx="1.8"/><rect x="13.5" y="13.5" width="7" height="7" rx="1.8"/>',
    link: '<path d="M10.2 13.8a4.3 4.3 0 0 0 6.1 0l3-3a4.3 4.3 0 0 0-6.1-6.1l-1.5 1.5"/><path d="M13.8 10.2a4.3 4.3 0 0 0-6.1 0l-3 3a4.3 4.3 0 0 0 6.1 6.1l1.5-1.5"/>',
    tune: '<path d="M4 8h9M17 8h3M4 16h3M11 16h9"/><circle cx="15" cy="8" r="2.2"/><circle cx="9" cy="16" r="2.2"/>',
    pulse: '<path d="M2.5 12h4l2.6-6.2 4 12.4 2.6-6.2h5.8"/>',
    chevron: '<path d="M9.5 6l6 6-6 6"/>',
    bell: '<path d="M6.2 16.5V11a5.8 5.8 0 0 1 11.6 0v5.5l1.7 2H4.5l1.7-2z"/><path d="M10 20.2a2.2 2.2 0 0 0 4 0"/>',
    refresh: '<path d="M20 12a8 8 0 1 1-2.35-5.65"/><path d="M20 4.5V9h-4.5"/>',
    copy: '<rect x="8.5" y="8.5" width="11" height="11" rx="2.4"/><path d="M15.5 8.5V6.4a2 2 0 0 0-2-2H6.4a2 2 0 0 0-2 2v7.1a2 2 0 0 0 2 2h2.1"/>',
    key: '<circle cx="8" cy="15.5" r="3.8"/><path d="M10.8 12.7L19.3 4.2M15.8 6.7l2.6 2.6M13.2 9.3l2.6 2.6"/>',
    eye: '<path d="M2.5 12S6.2 5.5 12 5.5 21.5 12 21.5 12 17.8 18.5 12 18.5 2.5 12 2.5 12z"/><circle cx="12" cy="12" r="3"/>',
    eyeOff: '<path d="M3.5 3.5l17 17"/><path d="M10.6 5.8c.46-.1.93-.17 1.4-.2 5.8 0 9.5 6.4 9.5 6.4a16.7 16.7 0 0 1-3.3 3.9M6.4 7.3A16.5 16.5 0 0 0 2.5 12s3.7 6.5 9.5 6.5c1.5 0 2.9-.4 4.1-1"/><path d="M9.9 9.9a3 3 0 0 0 4.2 4.2"/>',
    open: '<path d="M14 4h6v6M20 4l-9.5 9.5"/><path d="M18.5 14v4a2 2 0 0 1-2 2h-10a2 2 0 0 1-2-2V8a2 2 0 0 1 2-2h4"/>',
    restart: '<path d="M4.5 12a7.5 7.5 0 0 1 12.8-5.3L19.5 9"/><path d="M19.5 4.5V9H15"/><path d="M19.5 12a7.5 7.5 0 0 1-12.8 5.3L4.5 15"/><path d="M4.5 19.5V15H9"/>',
    shield: '<path d="M12 3.2l7.3 2.9v5.4c0 4.5-3 7.9-7.3 9.3-4.3-1.4-7.3-4.8-7.3-9.3V6.1L12 3.2z"/><path d="M9 12l2.2 2.2 4-4.4"/>',
    download: '<path d="M12 4v11M7.5 10.5L12 15l4.5-4.5"/><path d="M5 19.5h14"/>',
    ok: '<circle cx="12" cy="12" r="8.5"/><path d="M8.2 12.3l2.6 2.6 5-5.2"/>',
    error: '<circle cx="12" cy="12" r="8.5"/><path d="M12 7.6v5.2"/><path d="M12 16.3h.01"/>',
    warning: '<path d="M12 4.3L21 19.5H3L12 4.3z"/><path d="M12 10v4.2"/><path d="M12 17.1h.01"/>',
    info: '<circle cx="12" cy="12" r="8.5"/><path d="M12 11.2v4.8"/><path d="M12 7.9h.01"/>',
    pending: '<circle cx="12" cy="12" r="8.5"/><path d="M8.2 12h.01M12 12h.01M15.8 12h.01"/>',
    wait: '<circle cx="12" cy="12" r="8.5"/><path d="M12 7.5V12l3 2"/>',
    power: '<path d="M12 3.5V12"/><path d="M7.4 6.6a7.6 7.6 0 1 0 9.2 0"/>',
    settings: '<circle cx="12" cy="12" r="3"/><path d="M12 3.5v2.2M12 18.3v2.2M3.5 12h2.2M18.3 12h2.2M6 6l1.6 1.6M16.4 16.4L18 18M18 6l-1.6 1.6M7.6 16.4L6 18"/>',
    update: '<rect x="6.5" y="3.5" width="11" height="17" rx="2.4"/><path d="M12 7.8v5.4M9.7 11l2.3 2.3 2.3-2.3"/>',
    check: '<path d="M5 12.6l4.5 4.5L19 7.5"/>'
  };

  function icon(name, cls) {
    var svg = doc.createElementNS(SVG_NS, 'svg');
    svg.setAttribute('viewBox', '0 0 24 24');
    svg.setAttribute('class', 'icon' + (cls ? ' ' + cls : ''));
    svg.setAttribute('aria-hidden', 'true');
    svg.innerHTML = ICONS[name] || ICONS.info;
    return svg;
  }

  function appLogo() {
    var svg = doc.createElementNS(SVG_NS, 'svg');
    svg.setAttribute('viewBox', '18 18 72 72');
    svg.setAttribute('class', 'logo');
    svg.setAttribute('aria-hidden', 'true');
    var bg = doc.createElementNS(SVG_NS, 'rect');
    bg.setAttribute('x', '18'); bg.setAttribute('y', '18');
    bg.setAttribute('width', '72'); bg.setAttribute('height', '72');
    bg.setAttribute('rx', '22'); bg.setAttribute('class', 'logo-bg');
    var line = doc.createElementNS(SVG_NS, 'path');
    line.setAttribute('class', 'logo-line');
    line.setAttribute('d', 'M73.57 37.96C70.01 34.22 63.7 32.47 57.67 33.56C51.65 34.64 47.14 38.33 46.33 42.86C45.52 47.38 48.56 51.8 54 54C59.44 56.2 62.48 60.62 61.67 65.14C60.86 69.67 56.35 73.36 50.33 74.44C44.3 75.53 37.99 73.78 34.43 70.04');
    svg.appendChild(bg);
    svg.appendChild(line);
    return svg;
  }

  // ------------------------------------------------------------ root 桥接
  var seq = 0;

  /** KernelSU / APatch 的 WebUI 接口：exec(命令, 选项, 回调名)，结果回调到 window 上的同名函数。 */
  function exec(cmd, timeout) {
    return new Promise(function (resolve) {
      var ksu = window.ksu;
      if (!ksu || typeof ksu.exec !== 'function') {
        resolve({ errno: -1, stdout: '', stderr: 'no-webui-bridge' });
        return;
      }
      var name = 'satori_exec_' + Date.now() + '_' + (seq++);
      var timer = 0;
      function finish(errno, stdout, stderr) {
        clearTimeout(timer);
        try { delete window[name]; } catch (_e) { window[name] = undefined; }
        resolve({ errno: errno, stdout: stdout || '', stderr: stderr || '' });
      }
      timer = setTimeout(function () { finish(-1, '', 'bridge-timeout'); }, timeout);
      window[name] = finish;
      try {
        ksu.exec(cmd, '{}', name);
      } catch (error) {
        finish(-1, '', String(error));
      }
    });
  }

  function quote(s) { return "'" + String(s).replace(/'/g, "'\\''") + "'"; }

  /** 跑 ctl.sh 的一条子命令；输出的 key=value 行解析成对象（同名键取最后一个）。 */
  function ctl() {
    var args = Array.prototype.slice.call(arguments);
    var timeout = args[0] === 'update-install' ? 180000 : args[0] === 'probe' ? 16000 : 30000;
    var cmd = '/system/bin/sh ' + MODDIR + '/ctl.sh ' + args.map(quote).join(' ');
    return exec(cmd, timeout).then(function (r) {
      var data = kv(r.stdout);
      if (r.stderr === 'bridge-timeout') data.error = '管理器响应超时，请刷新确认结果';
      return { ok: r.errno === 0 || r.errno === '0', bridge: r.stderr !== 'no-webui-bridge', kv: data };
    });
  }

  function kv(text) {
    var out = Object.create(null);
    var lines = String(text || '').split('\n');
    for (var i = 0; i < lines.length; i++) {
      var eq = lines[i].indexOf('=');
      if (eq > 0) out[lines[i].slice(0, eq)] = lines[i].slice(eq + 1).trim();
    }
    return out;
  }

  function fromB64(s) {
    if (!s) return null;
    try {
      return new TextDecoder().decode(Uint8Array.from(atob(s), function (c) { return c.charCodeAt(0); }));
    } catch (_error) {
      return null;
    }
  }

  function toB64(s) {
    var bin = '';
    var bytes = new TextEncoder().encode(s);
    for (var i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i]);
    return btoa(bin);
  }

  function parseJson(s) {
    if (!s) return null;
    try {
      var v = JSON.parse(s);
      return v && typeof v === 'object' ? v : null;
    } catch (_error) {
      return null;
    }
  }

  /** 本机偏好（主题、自动检查更新等）：只是便利，读写失败就当没有。 */
  function pref(key, value) {
    var k = MODULE_ID + '.' + key;
    try {
      if (value === undefined) return localStorage.getItem(k);
      localStorage.setItem(k, String(value));
    } catch (_error) {
      // 私密窗口、预览等环境里 localStorage 可能不可用。
    }
    return null;
  }

  function vibrate(ms) {
    try { if (navigator.vibrate) navigator.vibrate(ms); } catch (_e) {}
  }

  // ------------------------------------------------------------ 主题
  function currentTheme() {
    var p = pref('theme') || 'auto';
    return p === 'light' || p === 'dark' ? p : 'auto';
  }

  /** 首帧脚本已经写好 data-theme；这里只跟随系统切换（不读计算样式，避免启动时强制样式重算）。 */
  function applyTheme() {
    var p = currentTheme();
    var dark = p === 'dark' || (p === 'auto' && window.matchMedia && matchMedia('(prefers-color-scheme: dark)').matches);
    var next = dark ? 'dark' : 'light';
    if (root.getAttribute('data-theme') !== next) root.setAttribute('data-theme', next);
  }

  function setTheme(p) {
    pref('theme', p);
    applyTheme();
  }

  function initTheme() {
    applyTheme();
    if (window.matchMedia) {
      var mq = matchMedia('(prefers-color-scheme: dark)');
      var onChange = function () { if (currentTheme() === 'auto') applyTheme(); };
      if (mq.addEventListener) mq.addEventListener('change', onChange);
      else if (mq.addListener) mq.addListener(onChange);
    }
  }

  // ------------------------------------------------------------ 视图工具
  function h(tag, props) {
    var el = doc.createElement(tag);
    var p = props || {};
    for (var k in p) {
      if (!Object.prototype.hasOwnProperty.call(p, k)) continue;
      var v = p[k];
      if (v == null || v === false) continue;
      if (k === 'class') el.className = v;
      else if (k === 'text') el.textContent = v;
      else if (k.indexOf('on') === 0) el.addEventListener(k.slice(2), v);
      else el.setAttribute(k, v === true ? '' : v);
    }
    for (var i = 2; i < arguments.length; i++) appendKids(el, arguments[i]);
    return el;
  }

  function appendKids(el, kid) {
    if (kid == null || kid === false) return;
    if (Array.isArray(kid)) {
      for (var i = 0; i < kid.length; i++) appendKids(el, kid[i]);
    } else {
      el.append(kid);
    }
  }

  // 属性即使写回原值，WebView 仍可能生成 MutationRecord，轮询时只提交差异。
  function setText(el, text) { if (el.textContent !== text) el.textContent = text; }
  function attr(el, name, value) { if (el.getAttribute(name) !== String(value)) el.setAttribute(name, value); }
  // 基于 hidden 属性判断：SVG 元素没有 .hidden 属性反射，统一走 attribute。
  function hide(el, value) {
    if (value) {
      if (!el.hasAttribute('hidden')) el.setAttribute('hidden', '');
    } else if (el.hasAttribute('hidden')) {
      el.removeAttribute('hidden');
    }
  }
  function disable(el, value) { if (el.disabled !== !!value) el.disabled = !!value; }
  function replace(el) {
    el.textContent = '';
    for (var i = 1; i < arguments.length; i++) appendKids(el, arguments[i]);
  }
  function note(text) { return h('p', { class: 'note', text: text }); }
  function group() {
    return h('div', { class: 'group' }, Array.prototype.map.call(arguments, function (i) { return i && i.el ? i.el : i; }));
  }

  function rowParts(opts) {
    var lead = opts.icon ? h('span', { class: 'lead' }, icon(opts.icon)) : null;
    var headline = h('span', { class: 'headline' + (opts.mono ? ' mono' : ''), text: opts.title || '' });
    var supporting = h('span', { class: 'supporting', text: opts.sub || '' });
    return { lead: lead, headline: headline, supporting: supporting, text: h('span', { class: 'text' }, headline, supporting) };
  }

  function item(opts) {
    var parts = rowParts(opts);
    var el = h(opts.onClick ? 'button' : 'div', {
      class: 'item' + (opts.danger ? ' danger' : ''), onclick: opts.onClick, type: opts.onClick ? 'button' : null
    }, parts.lead, parts.text, opts.trailing || (opts.onClick ? icon('chevron', 'trail') : null));
    return {
      el: el,
      title: function (t) { setText(parts.headline, t); return this; },
      sub: function (t) { setText(parts.supporting, t || ''); return this; },
      disabled: function (v) { disable(el, v); return this; }
    };
  }

  function switchItem(opts) {
    var parts = rowParts(opts);
    var input = h('input', { type: 'checkbox', role: 'switch' });
    var el = h('label', { class: 'item' }, parts.lead, parts.text,
      h('span', { class: 'switch' }, input, h('span', { class: 'track' }, h('span', { class: 'thumb' }, icon('check')))));
    var busy = false, disabled = false;
    function sync() {
      disable(input, busy || disabled);
      el.classList.toggle('disabled', disabled);
    }
    input.addEventListener('change', function () {
      var task = opts.onChange(input.checked);
      if (!task || !task.then) return;
      busy = true;
      sync();
      task.then(function (result) {
        if (result && (!result.ok || result.kv.error)) input.checked = !input.checked;
      }, function () { input.checked = !input.checked; }).then(function () {
        busy = false;
        sync();
      });
    });
    return {
      el: el, input: input,
      checked: function (v) { if (!busy && input.checked !== !!v) input.checked = !!v; return this; },
      disabled: function (v) { disabled = !!v; sync(); return this; },
      sub: function (t) { setText(parts.supporting, t); return this; }
    };
  }

  function button(label, kind, onClick, iconName) {
    return h('button', { class: 'btn ' + kind, type: 'button', onclick: onClick },
      iconName ? icon(iconName) : null, h('span', { text: label }));
  }

  function iconButton(name, label, onClick) {
    return h('button', { class: 'icon-btn', type: 'button', 'aria-label': label, title: label, onclick: onClick }, icon(name));
  }

  var snackTimer = 0;
  var snackBar = null;
  function snack(message, action) {
    if (!snackBar) {
      snackBar = {
        text: h('span', { class: 'snack-text' }),
        btn: h('button', { class: 'snack-action', type: 'button' })
      };
      snackBar.el = h('div', { class: 'snackbar', role: 'status' }, snackBar.text, snackBar.btn);
      doc.body.append(snackBar.el);
    }
    var bar = snackBar.el;
    setText(snackBar.text, message);
    if (action && action.label) {
      snackBar.btn.hidden = false;
      setText(snackBar.btn, action.label);
      snackBar.btn.onclick = function () {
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
    snackTimer = setTimeout(function () {
      bar.classList.remove('show');
      snackBar.btn.hidden = true;
      snackBar.btn.onclick = null;
    }, action ? 6500 : 3000);
  }

  function confirmDialog(opts) {
    var okLabel = opts.ok || '确定';
    return new Promise(function (resolve) {
      var origin = doc.activeElement;
      var cancel = button('取消', 'text', function () { dialog.close(); });
      var accept = button(okLabel, opts.danger ? 'danger' : 'filled', function () { dialog.close('ok'); });
      var dialog = h('dialog', { class: 'dialog', 'aria-labelledby': 'confirm-title', 'aria-describedby': 'confirm-detail' },
        h('h2', { id: 'confirm-title', text: opts.title }), h('p', { id: 'confirm-detail', text: opts.body }),
        h('div', { class: 'row' }, cancel, accept));
      dialog.addEventListener('close', function () {
        dialog.remove();
        if (origin && origin.isConnected) origin.focus({ preventScroll: true });
        resolve(dialog.returnValue === 'ok');
      });
      dialog.addEventListener('click', function (event) {
        if (event.target !== dialog) return;
        var r = dialog.getBoundingClientRect();
        if (event.clientX < r.left || event.clientX > r.right || event.clientY < r.top || event.clientY > r.bottom) dialog.close();
      });
      doc.body.append(dialog);
      dialog.showModal();
      cancel.focus();
    });
  }

  function copy(text, what) {
    function done(ok) {
      snack(ok ? '已复制' + what : '没能复制' + what);
      return ok;
    }
    function legacy() {
      var origin = doc.activeElement;
      var area = h('textarea', { readonly: true, style: 'position:fixed;top:0;left:0;opacity:0' });
      area.value = text;
      doc.body.append(area);
      area.select();
      var ok = false;
      try { ok = doc.execCommand('copy'); } catch (_error) { ok = false; }
      area.remove();
      if (origin && origin.isConnected) origin.focus({ preventScroll: true });
      return done(ok);
    }
    if (navigator.clipboard && navigator.clipboard.writeText) {
      return navigator.clipboard.writeText(text).then(function () { return done(true); }, legacy);
    }
    return Promise.resolve(legacy());
  }

  // 同时至多一个探测。写入后的刷新会废弃已在途的旧快照，合并为一次补查。
  function poll(task, gap) {
    var timer = 0, running = null, pending = false;
    function refresh() {
      clearTimeout(timer);
      if (running) {
        pending = true;
        return running;
      }
      if (doc.hidden) return Promise.resolve();
      running = (function () {
        var runner;
        function loop() {
          pending = false;
          return Promise.resolve(task(function () { return pending; })).then(function () {
            if (pending && !doc.hidden) return loop();
            return undefined;
          });
        }
        return loop().catch(function (error) {
          console.error(error);
          snack('读取状态失败，请重试');
        }).then(function () {
          running = null;
          if (!doc.hidden) timer = setTimeout(refresh, gap());
        });
      })();
      return running;
    }
    doc.addEventListener('visibilitychange', function () {
      if (doc.hidden) clearTimeout(timer);
      else refresh();
    });
    return refresh;
  }

  function duration(ms) {
    var minutes = Math.max(0, Math.floor(ms / 60000)), hours = Math.floor(minutes / 60), days = Math.floor(hours / 24);
    if (days > 0) return days + ' 天 ' + (hours % 24) + ' 小时';
    if (hours > 0) return hours + ' 小时 ' + (minutes % 60) + ' 分';
    return minutes < 1 ? '不到 1 分钟' : minutes + ' 分钟';
  }

  function ago(ms) {
    var s = Math.max(0, Math.floor(ms / 1000));
    if (s < 60) return '刚刚';
    if (s < 3600) return Math.floor(s / 60) + ' 分钟前';
    if (s < 86400) return Math.floor(s / 3600) + ' 小时前';
    return Math.floor(s / 86400) + ' 天前';
  }

  // ------------------------------------------------------------ 更新
  var CHECK_OK_GAP = 6 * 3600e3;
  var CHECK_FAIL_GAP = 30 * 60e3;

  // 只接受维护者在发布机上签过的原始清单。旧 WebView 没有 WebCrypto 时直接回到 GitHub。
  const UPDATE_KEY = 'MIIBojANBgkqhkiG9w0BAQEFAAOCAY8AMIIBigKCAYEAk/8P/QaS2scPYY1vCd7Vs2Ntdg1PpA1oQXqJ2InVdtvvvqLUovwt9RktEDc+bvLWgpTBGB/rCi//XI7WXeA/uFfoE7rAtUehb9eyQs5rjCaTnvLoKQNqL6Zekuc/kTqhNrN40LNZk8we9e9PIWJGqAsY55YY56/N5js+TVtPzMgxcTtMj1jzWsZcbb+h5JTlVvMpEAxs450zkerkAwurYA10/J5E9jFA/PjDf9GGmDtI4fG0v+bto7Sf2XZCMuE2Mjcek5jacy2GboFpPKy/kMCVdO28FvIwes/+Vm8sBgpd+hJwEdNm+C68OoBTpCWyyUbrEP+zm9tlJyjU7rpd8GZDP78Z3tcB2N81d9rr/NtC9Zci87dNGI2RCw1JMEelrDriLqMswIODuXuWntaKXyrxk18HNyEj4R+fZnM75JPZfwLmJyUzbxJvI2Z32u7OmSH2fqS1knaquwT95EWqlr9oasDezU2ossnZugAp2f2lQhS1I/fKSrjDMIzklYOXAgMBAAE=';
  function bytesOf(text) { return Uint8Array.from(atob(text), function (c) { return c.charCodeAt(0); }); }

  function cloudManifest() {
    if (!window.crypto || !window.crypto.subtle) return Promise.resolve(null);
    return ctl('update-check', 'cloud').then(function (result) {
      var envelope = parseJson(fromB64(result.kv.manifest));
      if (!envelope || !envelope.payload || !envelope.signature) return null;
      return crypto.subtle.importKey('spki', bytesOf(UPDATE_KEY),
        { name: 'RSASSA-PKCS1-v1_5', hash: 'SHA-256' }, false, ['verify']).then(function (key) {
        var data = bytesOf(envelope.payload);
        return crypto.subtle.verify('RSASSA-PKCS1-v1_5', key, bytesOf(envelope.signature), data);
      }).then(function (ok) {
        return ok ? parseJson(new TextDecoder().decode(bytesOf(envelope.payload))) : null;
      });
    });
  }

  // 把项目、构建号、标签、路径绑在一起，避免两个模块误用彼此的清单。
  function validRelease(m) {
    if (!m || !Number.isSafeInteger(m.versionCode) || m.versionCode <= 0 || typeof m.version !== 'string'
        || !/^[0-9a-f]{64}$/.test(m.sha256 || '') || !Number.isSafeInteger(m.size) || m.size < 1) return false;
    var wx = MODULE_ID === 'satori_wx';
    if (!(wx ? /^v\d+\.\d+\.\d+$/.test(m.version) : /^\d+\.\d+\.\d+$/.test(m.version))) return false;
    var tag = wx ? m.version : m.versionCode + '-' + m.version;
    var file = wx ? 'satori-wx-server-' + tag + '.zip' : 'SatoriQQ-module.zip';
    var repo = wx ? 'satori-wx' : 'satori-qq';
    return m.tag === tag && m.zipUrl === 'https://github.com/araea/' + repo + '/releases/download/' + tag + '/' + file;
  }

  /** 返回管理页的更新卡、检查行和随设备状态刷新的 sync。 */
  function updates(name, refresh, onChange) {
    var state = { installed: '', code: 0, staged: '', stagedCode: 0, manifest: null, source: '',
      checking: false, installing: false, error: '', checkedAt: Number(pref('checkedAt')) || 0 };

    var updTitle = h('h2');
    var updBody = h('p');
    var updNotes = h('div', { class: 'notes' });
    var details = h('details', { class: 'release-notes' }, h('summary', { text: '更新内容' }), updNotes);
    var updAction = button('更新', 'filled', install, 'download');
    var updCard = h('section', { class: 'card update', hidden: true },
      h('span', { class: 'card-kicker', text: '发现新版本' }), updTitle, updBody, details,
      h('div', { class: 'row' }, updAction));

    var bootBody = h('p');
    var bootCard = h('section', { class: 'card boot', hidden: true },
      h('h2', { text: '重启手机后生效' }), bootBody,
      h('div', { class: 'row' }, button('立即重启', 'filled', reboot, 'restart')));

    var checkRow = item({ icon: 'update', title: '检查更新', sub: '正在读取版本', onClick: function () { check(true); } }).disabled(true);
    var autoRow = switchItem({ icon: 'wait', title: '自动检查更新', sub: '打开管理页时检查，6 小时内不重复。安装前由你确认。',
      onChange: function (on) { pref('auto', on ? '1' : '0'); render(); } });

    function newer() {
      var m = state.manifest;
      return m && m.versionCode > Math.max(state.code, state.stagedCode) && m.version !== state.staged ? m : null;
    }

    function render() {
      var m = newer();
      hide(updCard, !m);
      attr(updCard, 'aria-busy', state.installing);
      if (m) {
        setText(updTitle, name + ' ' + state.installed + ' → ' + m.version);
        setText(updBody, state.installing ? '正在下载并校验安装包…' : state.source + ' · ' + Math.ceil(m.size / 1024) + ' KiB · 安装后需重启手机');
        hide(details, !m.notes);
        setText(updNotes, cleanNotes(m.notes));
        disable(updAction, state.installing || state.checking);
        setText(updAction.lastChild, state.installing ? '正在更新…' : '更新');
      }
      hide(bootCard, !state.staged);
      setText(bootBody, name + ' ' + state.staged + ' 已经装好，重启手机后替换正在运行的 ' + state.installed + '。');

      var sub;
      if (state.checking) sub = '正在检查…';
      else if (state.error) sub = '检查失败：' + state.error;
      else if (m) sub = state.source + ' · 有新版本 ' + m.version;
      else if (state.staged) sub = state.staged + ' 已安装，等待重启';
      else if (state.manifest) sub = state.source + ' · ' + state.installed + ' 已是最新 · ' + ago(Date.now() - state.checkedAt) + '检查';
      else sub = '当前 ' + (state.installed || '—');
      checkRow.sub(sub).disabled(!state.code || state.checking || state.installing);
      attr(checkRow.el, 'aria-busy', state.checking);
      autoRow.checked(pref('auto') !== '0');
      onChange(m ? '发现新版本 ' + m.version : state.staged ? state.staged + ' 已安装，等待重启' : '');
    }

    function check(manual) {
      if (state.checking || state.installing) return;
      state.checking = true;
      state.error = '';
      render();
      cloudManifest().catch(function () { return null; }).then(function (m) {
        var source = '阿里云 · 已验签';
        if (validRelease(m) && m.versionCode >= state.code) return { m: m, source: source };
        source = 'GitHub';
        return ctl('update-check').then(function (r) {
          var g = parseJson(fromB64(r.kv.manifest));
          if (!validRelease(g)) throw new Error('两个来源都未能提供有效清单，请稍后重试');
          if (g.versionCode < state.code) throw new Error('更新源尚未同步当前版本');
          return { m: g, source: source };
        });
      }).then(function (found) {
        state.source = found.source;
        state.manifest = found.m;
        state.checkedAt = Date.now();
        // 有新版本时重新打开页面也能看到卡片。只保存检查时间，不把下载参数交给本地存储。
        pref('checkedAt', newer() ? 0 : state.checkedAt);
        pref('failedAt', 0);
        if (manual && newer()) {
          snack('发现新版本 ' + found.m.version, { label: '查看', run: function () {
            location.hash = 'manage';
            requestAnimationFrame(function () { window.scrollTo(0, 0); });
          } });
        } else if (manual) {
          snack(state.staged ? '已安装，重启手机后生效' : '已是最新版本');
        }
      }, function (error) {
        state.error = (error && error.message) || '无法检查更新';
        pref('failedAt', Date.now());
        if (manual) snack('检查更新失败：' + state.error);
      }).then(function () {
        state.checking = false;
        render();
      });
    }

    function install() {
      var m = newer();
      if (!m || state.installing || state.checking) return;
      confirmDialog({ title: '安装 ' + name + ' ' + m.version + '？', body: '将下载并校验模块，重启手机后启用。当前服务会继续运行。', ok: '安装' }).then(function (yes) {
        if (!yes || newer() !== m || state.installing || state.checking) return;
        state.installing = true;
        render();
        ctl('update-install', m.zipUrl, m.sha256).then(function (r) {
          state.installing = false;
          if (r.ok && r.kv.ok === '1') {
            snack(name + ' ' + m.version + ' 已安装，重启手机后生效');
            state.staged = m.version;
            state.stagedCode = m.versionCode;
            refresh();
          } else {
            snack(r.kv.error || '更新失败');
          }
          render();
        });
      });
    }

    function reboot() {
      confirmDialog({ title: '现在重启手机？', body: '重启后' + name + '换成新版本。正在进行的通话、下载等会被中断。', ok: '重启' }).then(function (yes) {
        if (!yes) return;
        ctl('reboot').then(function (result) {
          if (!result.ok) snack('未能重启，请使用系统电源菜单');
        });
      });
    }

    var autoChecked = false;
    return {
      cards: [bootCard, updCard],
      list: group(checkRow, autoRow),
      /** 每次探测后调用：已安装与待生效的版本。第一次调用时按需自动检查。 */
      sync: function (probe) {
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
        var failedAt = Number(pref('failedAt')) || 0;
        var now = Date.now();
        if (pref('auto') !== '0' && now - state.checkedAt > CHECK_OK_GAP && now - failedAt > CHECK_FAIL_GAP) check(false);
      }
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

  // ------------------------------------------------------------ 页面骨架与组件
  var PAGES = [
    ['overview', '概览', 'overview'], ['connection', '连接', 'link'],
    ['manage', '管理', 'tune'], ['diagnostics', '诊断', 'pulse']
  ];

  function heading(title, trailing) {
    return h('div', { class: 'heading' }, h('h2', { text: title }), trailing);
  }

  function navigation(onActivate) {
    var links = {};
    var pill = h('span', { class: 'nav-pill', 'aria-hidden': 'true' });
    var el = h('nav', { 'aria-label': '主导航' }, pill, PAGES.map(function (p) {
      var link = h('a', { href: '#' + p[0] }, h('span', { class: 'indicator' }, icon(p[2])), h('span', { class: 'nav-label', text: p[1] }));
      links[p[0]] = link;
      return link;
    }));
    var pages = {};
    PAGES.forEach(function (p) {
      pages[p[0]] = h('section', { class: 'page ' + p[0], id: 'page-' + p[0], 'aria-label': p[1], hidden: true, tabindex: '-1' });
    });
    var current = '', positions = {}, pillKey = '', ready = false;
    // 由页面维护节拍调用（绘制后再读尺寸，避免读→写触发同一帧二次布局）。
    function placePill(id) {
      var a = links[id];
      if (!a || !a.offsetWidth) return;
      var key = id + ':' + a.offsetWidth + ':' + a.offsetLeft;
      if (key === pillKey) return;
      pillKey = key;
      el.classList.add('has-pill');
      pill.style.width = a.offsetWidth + 'px';
      pill.style.transform = 'translateX(' + a.offsetLeft + 'px)';
      if (!ready) {
        ready = true;
        // 首次定位不要过渡；下一拍再启用滑动动画。
        requestAnimationFrame(function () { requestAnimationFrame(function () { el.classList.add('ready'); }); });
      }
    }
    function activate() {
      var hash = location.hash.slice(1);
      var id = Object.prototype.hasOwnProperty.call(pages, hash) ? hash : 'overview';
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
      doc.body.dataset.page = id;
      if (onActivate) onActivate(id);
      if (positions[id]) window.scrollTo(0, positions[id]);
      else if (window.scrollY) window.scrollTo(0, 0);
    }
    function mark(id, text) {
      links[id].classList.toggle('marked', !!text);
      attr(links[id], 'aria-label', links[id].textContent + (text ? '，' + text : ''));
    }
    if ('scrollRestoration' in history) history.scrollRestoration = 'manual';
    window.addEventListener('hashchange', activate);
    el.addEventListener('click', function (event) {
      var a = event.target.closest ? event.target.closest('a') : null;
      if (a === links[current]) {
        event.preventDefault();
        window.scrollTo(0, 0);
      }
    });
    return {
      el: el, pages: pages, mark: mark, activate: activate, links: links,
      current: function () { return current; },
      place: function () { if (current) placePill(current); }
    };
  }

  function signalNode() {
    var tpl = doc.getElementById('signal');
    return tpl ? tpl.content.cloneNode(true) : null;
  }

  function summaryCard(host) {
    var glyph = h('span', { class: 'glyph' });
    var title = h('h2', { 'aria-live': 'polite', text: '正在检查' });
    var detail = h('p');
    var actions = h('div', { class: 'actions' });
    var facts = ['客户端', '已在线', '监听端口'].map(function (label) {
      var dd = h('dd', { text: '—' });
      return { dd: dd, el: h('div', { class: 'fact' }, h('dt', { text: label }), dd) };
    });
    var el = h('section', { class: 'hero neutral' },
      h('div', { class: 'hero-main' },
        h('div', { class: 'eyebrow' }, glyph, h('span', { class: 'eyebrow-text', text: host + ' · Satori v1' })),
        title, detail, actions),
      signalNode(),
      h('dl', { class: 'facts' }, facts.map(function (f) { return f.el; })));
    var glyphs = { neutral: 'info', success: 'ok', warning: 'warning', error: 'error' };
    var key = '', toneKey = '';
    return {
      el: el,
      set: function (info, values) {
        var tone = info.tone || 'neutral';
        if (toneKey !== tone) {
          toneKey = tone;
          attr(el, 'class', 'hero ' + tone);
          replace(glyph, icon(glyphs[tone] || 'info'));
        }
        setText(title, info.title);
        setText(detail, info.detail || '');
        values.forEach(function (value, i) { setText(facts[i].dd, String(value)); });
        var list = info.actions || [];
        var next = list.map(function (a) { return a.label; }).join('|');
        if (next !== key) {
          key = next;
          replace(actions, list.map(function (a, i) { return button(a.label, i ? 'tonal' : 'filled', a.run, a.icon); }));
        }
      }
    };
  }

  var TONES = { ok: ['check', '正常'], wait: ['wait', '等待'], fail: ['error', '异常'], info: ['pending', '待确认'] };

  function connectionPath(labels) {
    var steps = labels.map(function (label) {
      return h('li', { class: 'step' }, h('span', { class: 'step-icon' }), h('b', { text: label }), h('span', { class: 'step-sub' }));
    });
    var el = h('ol', { class: 'chain', 'aria-label': '连接链路' }, steps);
    return {
      el: el,
      set: function (values) {
        values.forEach(function (v, i) {
          var step = steps[i];
          var tone = v.tone;
          if (step.dataset.tone !== tone) {
            step.dataset.tone = tone;
            replace(step.firstChild, icon((TONES[tone] || TONES.info)[0]));
          }
          setText(step.lastChild, v.sub || (TONES[tone] || TONES.info)[1]);
        });
      }
    };
  }

  // 筛选仅改变可见行，复制报告始终使用完整快照。
  function diagnostics(report) {
    var all = button('全部', 'filter', function () { select(false); });
    var issues = button('需关注', 'filter', function () { select(true); });
    attr(all, 'aria-pressed', 'true');
    attr(issues, 'aria-pressed', 'false');
    var filters = h('div', { class: 'filters', role: 'group', 'aria-label': '诊断筛选' }, all, issues);
    var summaryText = h('span', { class: 'summary-text' });
    var summary = h('p', { class: 'diag-summary' }, h('span', { class: 'summary-dot' }), summaryText);
    var groupsEl = h('div', { class: 'diag-groups' });
    var empty = note('本次检查没有需要关注的项目。');
    hide(empty, true);
    var rows = [], groups = {}, order = [], filtered = false, count = 0;
    var el = h('div', { class: 'diag' },
      heading('运行诊断', button('复制报告', 'tonal', function () { copy(report(), '诊断报告'); }, 'copy')),
      h('div', { class: 'diag-tools' }, summary, filters),
      groupsEl, empty,
      note('报告不含令牌、账号、消息内容或原始日志。'));
    function groupBox(name) {
      var g = groups[name];
      if (!g) {
        var list = h('dl', { class: 'data' });
        var box = name
          ? h('section', { class: 'diag-group' }, h('h3', { class: 'diag-group-title', text: name }), list)
          : h('section', { class: 'diag-group' }, list);
        g = groups[name] = { el: box, list: list, rows: [] };
        order.push(name);
        groupsEl.append(box);
      }
      return g;
    }
    function select(v) {
      filtered = v;
      attr(all, 'aria-pressed', !v ? 'true' : 'false');
      attr(issues, 'aria-pressed', v ? 'true' : 'false');
      for (var i = 0; i < rows.length; i++) {
        var r = rows[i];
        hide(r.el, v && !r.problem);
      }
      for (var j = 0; j < order.length; j++) {
        var g = groups[order[j]];
        var visible = 0;
        for (var k = 0; k < g.rows.length; k++) if (!v || g.rows[k].problem) visible++;
        hide(g.el, v && visible === 0);
      }
      hide(empty, !v || count > 0);
    }
    return {
      el: el,
      set: function (values) {
        var problems = 0, errors = 0;
        values.forEach(function (value, i) {
          var tone = value.tone || 'neutral', detail = value.detail || '';
          var r = rows[i];
          if (!r) {
            var g = groupBox(value.group || '');
            var marker = h('span', { class: 'marker' });
            var valueEl = h('dd');
            var rowEl = h('div', { class: 'diag-row' }, h('dt', {}, marker, value.label), valueEl);
            r = rows[i] = { el: rowEl, marker: marker, value: valueEl, detail: null, problem: false, group: g };
            g.list.append(rowEl);
            g.rows.push(r);
          }
          if (r.el.dataset.tone !== tone) {
            r.el.dataset.tone = tone;
            r.problem = tone === 'error' || tone === 'warn';
            if (r.problem) {
              replace(r.marker, icon(tone === 'error' ? 'error' : 'warning'));
              attr(r.marker, 'role', 'img');
              attr(r.marker, 'aria-label', tone === 'error' ? '异常' : '提醒');
            } else {
              r.marker.textContent = '';
              r.marker.removeAttribute('role');
              r.marker.removeAttribute('aria-label');
            }
          }
          if (r.problem) { problems++; if (tone === 'error') errors++; }
          setText(r.value, String(value.value || '—'));
          if (detail) {
            if (!r.detail) { r.detail = h('dd', { class: 'diag-detail mono' }); r.el.append(r.detail); }
            setText(r.detail, detail);
          } else if (r.detail) {
            r.detail.remove();
            r.detail = null;
          }
        });
        count = problems;
        setText(all.lastChild, '全部 ' + rows.length);
        setText(issues.lastChild, '需关注 ' + count);
        attr(summary, 'class', 'diag-summary' + (problems ? (errors ? ' error' : ' warn') : ''));
        setText(summaryText, rows.length + ' 项检查 · ' + (problems ? problems + ' 项需关注' : '全部正常'));
        select(filtered);
        return count;
      }
    };
  }

  function field(id, title, props, trailing) {
    var hint = h('span', { class: 'hint', id: id + '-hint' });
    var input = h('input', Object.assign({}, props, { id: id, autocomplete: 'off', 'aria-describedby': id + '-hint', enterkeyhint: 'done' }));
    var el = h('div', { class: 'field' }, h('label', { for: id, text: title }),
      h('div', { class: 'box' }, input, trailing), hint);
    return {
      el: el, input: input,
      explain: function (error, help) {
        attr(input, 'aria-invalid', !!error);
        el.classList.toggle('invalid', !!error);
        setText(hint, error || help);
      }
    };
  }

  function editor(app, nav, reload) {
    var restartLabel = app.host === 'QQ' ? '重启 QQ' : '重启微信';
    var port = field('port', '本机端口', { inputmode: 'numeric', placeholder: String(app.defaultPort) });
    var eye = iconButton('eye', '显示令牌', function () { reveal(token.input.type === 'password'); });
    var token = field('token', '连接令牌', { type: 'password', autocapitalize: 'off', spellcheck: 'false',
      class: 'mono', placeholder: app.optional ? '留空则不校验' : '请输入或生成令牌' }, eye);
    function reveal(show) {
      var type = show ? 'text' : 'password';
      if (token.input.type === type) return;
      token.input.type = type;
      eye.title = show ? '隐藏令牌' : '显示令牌';
      attr(eye, 'aria-label', eye.title);
      replace(eye, icon(show ? 'eyeOff' : 'eye'));
    }
    var toggles = (app.options || []).map(function (o) {
      return { key: o[0], row: switchItem({ title: o[1], sub: o[2], onChange: validate }) };
    });
    var save = button('保存设置', 'filled', submit, 'check');
    var reset = button('撤销更改', 'text', function () { restore(); validate(); });
    var generate = button('生成新令牌', 'text', function () {
      var bytes = crypto.getRandomValues(new Uint8Array(32));
      token.input.value = Array.from(bytes, function (b) { return b.toString(16).padStart(2, '0'); }).join('');
      reveal(false);
      validate();
      snack('已生成令牌，保存前可撤销');
    }, 'key');
    var status = h('p', { class: 'applied', role: 'status' });
    var el = h('div', { class: 'form' },
      h('div', { class: 'field-row' }, port.el, token.el),
      h('div', { class: 'form-tools' }, generate, reset),
      toggles.map(function (t) { return t.row.el; }), status, save);
    var current = null, base = '', busy = false;
    function value() {
      return JSON.stringify([port.input.value.trim(), token.input.value].concat(toggles.map(function (t) { return t.row.input.checked; })));
    }
    function dirty() { return !!base && base !== value(); }
    function restore() {
      port.input.value = String(current.port);
      token.input.value = current.token;
      toggles.forEach(function (t) { t.row.checked(current[t.key] !== false); });
      base = value();
      current.conflict = false;
      reveal(false);
    }
    function validate() {
      var available = current && current.writable;
      var p = port.input.value.trim(), t = token.input.value;
      var portError = /^\d+$/.test(p) && +p >= 1024 && +p <= 65535 ? '' : '请输入 1024–65535 的整数';
      var tokenError = app.tokenError(t);
      var changed = dirty();
      port.explain(available && portError, '范围 1024–65535');
      token.explain(available && tokenError, app.tokenHelp);
      [port.input, token.input, reset, eye].forEach(function (input) { disable(input, busy || !available); });
      toggles.forEach(function (option) { option.row.disabled(busy || !available); });
      disable(generate, busy || !available || !window.crypto || !window.crypto.getRandomValues);
      disable(save, busy || !available || !!portError || !!tokenError || (!changed && !current.repair));
      hide(reset, !changed);
      nav.mark('connection', changed ? '有未保存的更改' : '');
      var info = !current ? { text: '正在读取设置', tone: 'neutral' }
        : busy ? { text: '正在保存设置…', tone: 'neutral' }
        : changed && current.conflict ? { text: '设备配置已变更，撤销可载入最新设置。', tone: 'warn' }
        : changed ? { text: '有未保存的更改，切换页面仍会保留。', tone: 'warn' } : current.applied;
      setText(status, info.text);
      attr(status, 'class', 'applied ' + info.tone);
    }
    function submit() {
      if (save.disabled || busy) return;
      var gate = current.conflict || current.repair ? confirmDialog({
        title: '覆盖设备上的设置？',
        body: current.repair ? '当前配置文件无法读取，保存会重建配置。' : '设备上的设置在编辑期间发生了变化。保存将用当前输入覆盖对应的值。',
        ok: '覆盖', danger: true
      }) : Promise.resolve(true);
      gate.then(function (yes) {
        if (!yes || save.disabled || busy) return;
        var draft = { port: Number(port.input.value.trim()), token: token.input.value };
        toggles.forEach(function (t) { draft[t.key] = t.row.input.checked; });
        busy = true;
        validate();
        app.persist(draft).then(function (result) {
          if (!result.ok || result.kv.ok !== '1') {
            snack(result.kv.error || '保存失败，已保留更改');
            return;
          }
          current = Object.assign({}, current, draft, { conflict: false, repair: false,
            applied: { text: '已保存，重启应用后生效。', tone: 'warn' } });
          restore();
          snack('已保存，重启应用后生效', { label: restartLabel, run: app.restart });
          reload();
        }).then(function () {
          busy = false;
          validate();
        }, function () {
          busy = false;
          validate();
        });
      });
    }
    [port.input, token.input].forEach(function (input) {
      input.addEventListener('input', validate);
      input.addEventListener('keydown', function (event) {
        if (event.key === 'Enter' && !event.isComposing) { event.preventDefault(); submit(); }
      });
    });
    window.addEventListener('hashchange', function () { reveal(false); });
    doc.addEventListener('visibilitychange', function () { if (doc.hidden) reveal(false); });
    function sync(next) {
      if (busy) return;
      var incoming = JSON.stringify([String(next.port), next.token].concat(toggles.map(function (t) { return next[t.key] !== false; })));
      var editing = dirty() || [port.input, token.input].indexOf(doc.activeElement) >= 0;
      var conflict = editing && next.writable && incoming !== base;
      if (!next.writable) reveal(false);
      current = Object.assign({}, next, { conflict: conflict });
      if (next.writable && incoming !== base && (!editing || incoming === value())) restore();
      validate();
    }
    return { el: el, sync: sync };
  }

  function copyRow(glyph, label, run) {
    var copyIco = icon('copy', 'trail');
    var checkIco = icon('check', 'trail');
    hide(checkIco, true);
    var row = item({ icon: glyph, mono: true, onClick: run, trailing: h('span', { class: 'trail-slot' }, copyIco, checkIco) });
    attr(row.el, 'aria-label', label);
    row.el.classList.add('copy-item');
    var timer = 0;
    row.el.addEventListener('click', function () {
      if (row.el.disabled) return;
      hide(copyIco, true);
      hide(checkIco, false);
      row.el.classList.add('copied');
      vibrate(6);
      clearTimeout(timer);
      timer = setTimeout(function () {
        hide(copyIco, false);
        hide(checkIco, true);
        row.el.classList.remove('copied');
      }, 1400);
    });
    return row;
  }

  function dashboard(app) {
    var host = app.host;
    var hostSuffix = host === 'QQ' ? ' QQ' : host;
    var hostInline = host === 'QQ' ? ' QQ ' : host;
    var nav = navigation(onActivate);
    var overview = nav.pages.overview, pageConnection = nav.pages.connection,
      pageManage = nav.pages.manage, pageDiag = nav.pages.diagnostics;
    var summary = summaryCard(host);
    var chain = connectionPath(app.labels);
    var version = h('span', { class: 'version' });
    var pill = h('a', { class: 'status', href: '#overview' });
    var reload = iconButton('refresh', '刷新状态', function () {
      if (reload.disabled) return;
      disable(reload, true);
      attr(reload, 'aria-busy', true);
      Promise.all([refresh(), new Promise(function (resolve) { setTimeout(resolve, 420); })]).then(function () {
        disable(reload, false);
        attr(reload, 'aria-busy', false);
      });
    });
    var header = h('header', { class: 'bar' }, h('div', { class: 'bar-inner' },
      h('div', { class: 'brand' }, appLogo(), h('h1', { text: app.name }), version),
      nav.el,
      h('div', { class: 'bar-end' }, pill, reload)));
    var pendingLink = h('a', { class: 'update-link', hidden: true, href: '#manage',
      onclick: function () { window.addEventListener('hashchange', function () { window.scrollTo(0, 0); }, { once: true }); } },
      icon('update'), h('span'), icon('chevron'));
    var up = updates(app.name, function () { refresh(); }, function (message) {
      hide(pendingLink, !message);
      setText(pendingLink.children[1], message);
      nav.mark('manage', message);
    });
    var notice = h('p');
    var alert = h('section', { class: 'alert-card', hidden: true, 'aria-live': 'polite' },
      icon('warning'), notice, button('通知设置', 'text', app.notify));
    function go(text, id) {
      return h('a', { class: 'more', href: '#' + id, 'aria-label': id === 'connection' ? '连接设置' : text },
        h('span', { text: text }), icon('chevron'));
    }
    var settingsPending = h('a', { class: 'pending-link', hidden: true, href: '#connection' },
      icon('wait'), '新设置待生效', icon('chevron'));
    var saved = { port: app.defaultPort, token: '' };
    function address() { return 'http://127.0.0.1:' + saved.port; }
    var endpoint = copyRow('link', '复制连接地址', function () { copy(address(), '连接地址'); });
    var tokenRow = copyRow('key', '复制令牌', function () { if (saved.token) copy(saved.token, '令牌'); });
    var yaml = button('复制 Koishi 配置', 'filled', function () {
      var value = saved.token.replace(/'/g, "''");
      copy("plugins:\n  server:\n    port: 5140\n    selfUrl: 'http://127.0.0.1:5140'\n  assets-local: {}\n  adapter-satori:\n    endpoint: '" + address() + "'\n    token: '" + value + "'", 'Koishi 配置');
    }, 'copy');
    var open = button('打开' + hostSuffix, 'tonal', app.open, 'open');
    var diagLink = go('查看诊断', 'diagnostics');
    var log = h('pre', { class: 'diag-log' });
    overview.append(summary.el, pendingLink, alert,
      h('div', { class: 'columns' },
        h('section', { class: 'block' }, heading('连接链路', diagLink), chain.el),
        h('section', { class: 'block' }, heading('客户端接入', go('设置', 'connection')), settingsPending,
          group(endpoint, tokenRow), h('div', { class: 'row shortcuts' }, yaml, open))));

    var built = { overview: true, connection: false, manage: false, diagnostics: false };
    var form = null, diag = null, logs = null, http = null, ws = null, apply = null;
    var moduleSwitch = null, guardSwitch = null, restart = null, notify = null, background = null, stop = null, themeSeg = null;
    var last = null, cached = loadSnapshot(), snapKey = '', snapAt = 0;

    // 上次成功的状态快照：打开页面先画出来（stale-while-revalidate），探测返回后立即刷新。
    function loadSnapshot() {
      var c = parseJson(pref('snapshot'));
      if (!c || typeof c.t !== 'number' || Date.now() - c.t > 600000 || !c.info || !c.info.title) return null;
      return c;
    }
    function paintCached(c) {
      if (c.version) setText(version, c.version);
      attr(pill, 'class', 'status ' + c.info.tone);
      setText(pill, c.info.title);
      attr(pill, 'aria-label', c.info.title + '，返回概览');
      summary.set(c.info, c.stats || ['—', '—', '—']);
      if (c.steps) chain.set(c.steps);
      if (c.notice) { hide(alert, false); setText(notice, c.notice); }
      hide(settingsPending, !c.pending);
      if (c.rows) {
        var n = 0;
        for (var i = 0; i < c.rows.length; i++) if (c.rows[i].tone === 'error' || c.rows[i].tone === 'warn') n++;
        setText(diagLink.firstChild, n ? '需关注 ' + n + ' 项' : '查看诊断');
        attr(diagLink, 'aria-label', n ? '查看诊断，需关注 ' + n + ' 项' : '查看诊断');
      }
    }

    function themeControl() {
      var opts = [['auto', '自动'], ['light', '浅色'], ['dark', '深色']];
      var btns = opts.map(function (o) {
        var b = h('button', { type: 'button', class: 'seg-btn', text: o[1], 'aria-pressed': String(currentTheme() === o[0]) });
        b.setAttribute('data-value', o[0]);
        b.addEventListener('click', function () {
          setTheme(o[0]);
          themeSeg.sync();
          vibrate(4);
        });
        return b;
      });
      return {
        el: h('div', { class: 'seg', role: 'group', 'aria-label': '外观主题' }, btns),
        sync: function () {
          btns.forEach(function (b) { attr(b, 'aria-pressed', String(currentTheme() === b.getAttribute('data-value'))); });
        }
      };
    }

    function buildConnection() {
      form = editor(app, nav, function () { refresh(); });
      http = copyRow('link', '复制 HTTP API 地址', function () { copy(address() + '/v1', 'HTTP API 地址'); });
      ws = copyRow('pulse', '复制 WebSocket 地址', function () { copy(address().replace('http:', 'ws:') + '/v1/events', '事件地址'); });
      apply = button('重启' + hostInline + '使设置生效', 'tonal', app.restart, 'restart');
      pageConnection.append(h('div', { class: 'columns' },
        h('section', { class: 'block' }, heading('连接设置'), form.el, apply),
        h('section', { class: 'block' }, heading('接口地址'), group(http, ws),
          note('地址来自已保存的配置，仅供本机客户端使用。设置令牌后，客户端也要填写相同的令牌。'),
          note('保存后请重启' + hostSuffix + '。概览页可直接复制 Koishi 配置。'))));
    }

    function buildManage() {
      moduleSwitch = switchItem({ icon: 'power', title: '模块开关', onChange: app.enable });
      guardSwitch = switchItem({ icon: 'shield', title: '保活看守', onChange: app.guard });
      restart = item({ icon: 'restart', title: '重启' + hostSuffix, sub: '应用新设置，连接会短暂中断', onClick: app.restart });
      notify = item({ icon: 'bell', title: '通知设置', sub: '通知权限与「' + app.name + '服务状态」', onClick: app.notify });
      background = app.background ? item({ icon: 'settings', title: '后台运行设置', sub: '调整微信的后台耗电限制', onClick: app.background }) : null;
      stop = item({ icon: 'power', title: '停止保活并关闭' + hostSuffix, sub: '暂停自动拉起，直到再次开启看守', onClick: app.stop, danger: true });
      themeSeg = themeControl();
      var runList = group(moduleSwitch, guardSwitch, restart, notify);
      if (background) runList.append(background.el);
      pageManage.append(up.cards[0], up.cards[1],
        h('div', { class: 'columns' },
          h('section', { class: 'block' },
            heading('运行管理'), runList,
            note('关闭管理页不影响服务。常驻通知和唤醒锁由模块自动管理。')),
          h('section', { class: 'block' },
            heading('模块更新'), up.list,
            note('优先从阿里云检查更新，失败时切换到 GitHub。安装后需重启手机。'),
            heading('外观'), themeSeg.el,
            heading('停止运行'), group(stop))));
    }

    function buildDiagnostics() {
      diag = diagnostics(app.report);
      logs = h('details', { class: 'logs', hidden: true }, h('summary', { text: '最近日志（仅本机可见）' }), log);
      pageDiag.append(diag.el, logs);
    }

    function onActivate(id) {
      if (!built[id]) {
        built[id] = true;
        if (id === 'connection') buildConnection();
        else if (id === 'manage') buildManage();
        else if (id === 'diagnostics') buildDiagnostics();
        if (last) render();
        else if (cached && id === 'diagnostics') diag.set(cached.rows || []);
      }
      scheduleLayoutSync();
    }

    function render() {
      var data = app.view();
      last = data;
      var info = data.info, config = data.config, module = data.module, installed = data.installed,
        running = data.running, guard = data.guard, rows = data.rows;
      saved = config;
      setText(version, data.version || '');
      attr(pill, 'class', 'status ' + info.tone);
      setText(pill, info.title);
      attr(pill, 'aria-label', info.title + '，返回概览');
      summary.set(info, data.stats);
      chain.set(data.steps);
      hide(alert, !data.notice);
      if (data.notice) setText(notice, data.notice);
      var unavailable = !config.copyable;
      endpoint.title(unavailable ? '地址不可用' : address()).sub(unavailable ? 'Satori 地址暂不可用' : 'Satori 地址 · 仅本机').disabled(unavailable);
      tokenRow.title(unavailable ? '暂不可用' : config.token ? '已设置 · ' + config.token.length + ' 位' : '未设置')
        .sub(unavailable ? '连接令牌暂不可用' : config.token ? '连接令牌 · 点按复制' : '无需令牌 · 点按复制')
        .disabled(unavailable || !config.token);
      disable(yaml, unavailable);
      disable(open, !installed);
      hide(settingsPending, !data.pending);
      if (built.connection) {
        http.title(unavailable ? '地址不可用' : address() + '/v1').sub(unavailable ? '地址不可用' : 'HTTP API · 仅本机').disabled(unavailable);
        ws.title(unavailable ? '地址不可用' : address().replace('http:', 'ws:') + '/v1/events').sub(unavailable ? '地址不可用' : 'WebSocket 事件 · 仅本机').disabled(unavailable);
        hide(apply, !data.pending || !installed || !running);
        disable(apply, data.restarting);
        form.sync(config);
      }
      if (built.manage) {
        moduleSwitch.checked(running).disabled(!module)
          .sub(!module ? '模块不可用' : running ? '已开启 · 服务随' + hostInline + '启动' : '已关闭 · 服务、通知和保活已停止');
        guardSwitch.checked(guard.on).disabled(!module || !guard.available || !running).sub(guard.text);
        restart.disabled(!installed || !running || data.restarting);
        notify.disabled(!installed);
        if (background) background.disabled(!installed);
        stop.disabled(!installed || !guard.available);
        themeSeg.sync();
      }
      var issues = 0;
      for (var i = 0; i < rows.length; i++) if (rows[i].tone === 'error' || rows[i].tone === 'warn') issues++;
      if (diag) issues = diag.set(rows);
      setText(diagLink.firstChild, issues ? '需关注 ' + issues + ' 项' : '查看诊断');
      attr(diagLink, 'aria-label', issues ? '查看诊断，需关注 ' + issues + ' 项' : '查看诊断');
      if (built.diagnostics) {
        hide(logs, !data.log);
        setText(log, data.log || '');
        if (!data.log && logs.open) logs.open = false;
      }
      cached = null;
      // 缓存快照：结构变化立即写，只有在线时长在变时每分钟最多写一次，避免每轮轮询都写 localStorage。
      var snapInfo = { tone: info.tone, title: info.title, detail: info.detail || '' };
      var key = JSON.stringify([data.version, snapInfo, data.stats[0], data.stats[2], data.steps, rows, data.pending, data.notice, running, module, installed, guard, data.restarting]);
      if (key !== snapKey || Date.now() - snapAt > 60000) {
        snapKey = key;
        snapAt = Date.now();
        pref('snapshot', JSON.stringify({ t: snapAt, version: data.version, info: snapInfo, stats: data.stats, steps: data.steps,
          rows: rows, pending: data.pending, notice: data.notice, running: running, module: module, installed: installed,
          guard: guard, restarting: data.restarting }));
      }
    }

    var stable = 0, lastCheck = 0;
    var refresh = poll(function (obsolete) {
      return app.probe().then(function (result) {
        if (obsolete()) return;
        lastCheck = Date.now();
        var snapshot = app.read(result);
        up.sync(snapshot);
        render();
        stable = app.ready() ? stable + 1 : 0;
      });
    }, function () { return stable >= 3 && nav.current() !== 'diagnostics' ? 12000 : 4000; });
    window.addEventListener('hashchange', function () {
      if (nav.current() === 'diagnostics' && Date.now() - lastCheck > 4000) refresh();
    });
    var startup = doc.querySelector('.startup');
    if (startup) startup.remove();
    doc.body.append(header, h('main', {}, overview, pageConnection, pageManage, pageDiag));
    nav.activate();
    // Android 的文字缩放可以独立于视口宽度。比较实际标题字号，超大字切换为纵向链路。
    var headingText = header.querySelector('h1'), measureQueued = false;
    function measure() {
      var em = parseFloat(getComputedStyle(headingText).fontSize) / 1.3125;
      var height = innerHeight - header.getBoundingClientRect().height - nav.el.getBoundingClientRect().height;
      var small = innerWidth < 800 && em <= 17;
      doc.body.classList.toggle('large-type', innerWidth < em * 17.5);
      doc.body.classList.toggle('compact', small && height < 760);
      doc.body.classList.toggle('short', small && height < 670);
    }
    // 一帧只做一次「绘制后读取」：rAF → setTimeout(0) 落在本帧绘制完成之后。
    var layoutQueued = false;
    function scheduleLayoutSync() {
      if (layoutQueued) return;
      layoutQueued = true;
      requestAnimationFrame(function () {
        setTimeout(function () { layoutQueued = false; measure(); nav.place(); }, 0);
      });
    }
    window.addEventListener('resize', scheduleLayoutSync);
    if (window.ResizeObserver) new ResizeObserver(scheduleLayoutSync).observe(headingText);
    if (cached) paintCached(cached);
    render();
    scheduleLayoutSync();
    refresh();
    return { refresh: refresh, render: render };
  }

  initTheme();

  return {
    ctl: ctl, kv: kv, fromB64: fromB64, toB64: toB64, parseJson: parseJson, pref: pref,
    icon: icon, h: h, snack: snack, confirmDialog: confirmDialog, copy: copy,
    ago: ago, duration: duration, setTheme: setTheme, currentTheme: currentTheme,
    dashboard: dashboard
  };
})();
