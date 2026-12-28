// 用合成快照运行真实的 WebUI。服务只监听本机，不读设备账号，也不执行任何 ctl.sh 命令。
const assert = require('node:assert/strict');
const http = require('node:http');
const fs = require('node:fs');
const path = require('node:path');
const puppeteer = require('puppeteer-core');
const root = path.join(__dirname, '..');
const webroot = process.env.WEBROOT || path.join(root, 'webroot');
const prop = Object.fromEntries(fs.readFileSync(path.join(root, 'module.prop'), 'utf8')
  .trim().split('\n').map(line => line.split('=')));
const wx = prop.id === 'satori_wx';
const port = wx ? 5601 : 3001;
const version = prop.version;
const token = 'test' + 'a'.repeat(60);
const config = { port, token, revision: 5, manual_self_messages: true, example: 'keep' };
const b64 = value => Buffer.from(typeof value === 'string' ? value : JSON.stringify(value)).toString('base64');
const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));
const health = {
  version, connections: 2, online: true, listening: true, self_id: '123456789',
  online_since_epoch_ms: Date.now() - 8192000,
  session: { id: 'qq-session-01', epoch: 7, sequence: 42 },
  platform_extension: { session_diag: 'ready/NT [ok/getWrapperSession]' },
  notice: 'posted=yes', wakelock: 'cpu=held/wifi=held', config_status: 'module', config_revision: 5,
  android: '11 (API 30)', compat: { ok: true, passed: 383, total: 383, missing: 0 }, online_detail: { reason: 'ready' },
  qq_upgrade: { from: '9.5.0', from_code: 17430, to: '9.5.5', to_code: 17558 },
};
const status = {
  version: version.slice(1), send: { state: 'ready', sent: 28, media: 3, last_age_ms: 56000, last_ok: true },
  events: { watching: true, emitted: 123 }, event_replay: true, replay_capacity: 4096,
  keepalive: { enabled: true, clients: 2, uptime_ms: 8192000, notify: 'posted', notification: true, cpu_held: true, wifi_held: true },
};

function sample() {
  const base = { module: 1, enabled: 1, pid: 2026, version, version_code: prop.versionCode, installed: 1, zygisk: 'loaded', so: 1 };
  if (wx) return {
    ...base, conf: b64('port=' + port + '\ntoken=' + token + '\n'), wechat_version: '8.0.81', wechat_version_code: 3240,
    android_version: 11, android_sdk: 30, guard: 'ARMED', guard_running: 1, guard_watch: 1, auth: 1, http: 200,
    meta: JSON.stringify({ logins: [{ status: 1, user: { id: 'wx_demo', nick: '林间月' }, features: Array(37).fill('a') }] }),
    status: JSON.stringify(status),
  };
  return {
    ...base, qq_version: '9.5.5', qq_version_code: 17558, guard: JSON.stringify({ mode: 'ARMED', running: true }),
    config: b64(config), health_port: port, stage: 'pid=2026 step=running', health: JSON.stringify(health),
  };
}

function mock(probe, id) {
  if (!location.origin.startsWith('http')) return;
  localStorage.setItem(id + '.auto', '0');
  window.snapshot = probe;
  window.calls = [];
  window.apatch = { exec(cmd, opts, callback) {
    const [, action, , arg] = cmd.split("'");
    calls.push(action);
    const lines = Object.entries(snapshot).map(([k, v]) => k + '=' + v).join('\n');
    const reply = () => {
      let text = 'ok=1';
      if (action === 'probe') text = lines;
      if (action === 'update-check') text = arg === 'cloud' ? 'error=offline' : 'manifest=' + window.manifest;
      if (action === 'write-config' || action === 'write-conf') {
        if (window.failWrite) text = 'error=写入失败';
        else snapshot[action === 'write-conf' ? 'conf' : 'config'] = arg;
      }
      window[callback](0, text, '');
    };
    if (window.hold === action) window.release = reply;
    else setTimeout(reply, 1);
  } };
  Object.defineProperty(navigator, 'clipboard', { value: { writeText: async t => { window.copied = t; } } });
}

async function run(page, url) {
  const errors = [];
  page.on('pageerror', error => { errors.push(error.message); console.error(error); });
  await page.evaluateOnNewDocument(mock, sample(), prop.id);
  page.setDefaultTimeout(6000);
  const viewport = (width, height) => page.setViewport({ width, height, deviceScaleFactor: 1, isMobile: true, hasTouch: true });
  const go = async id => {
    await page.evaluate(id => document.querySelector('nav a[href="#' + id + '"]').click(), id);
    await page.waitForFunction(id => document.body.dataset.page === id, {}, id);
  };
  const click = selector => page.$eval(selector, el => el.click());
  const input = (selector, value) => page.$eval(selector, (el, value) => {
    el.value = value;
    el.dispatchEvent(new Event('input'));
  }, value);
  const read = selector => page.$eval(selector, el => el.textContent);
  const refresh = async data => {
    await page.evaluate(data => {
      window.snapshot = data;
      document.dispatchEvent(new Event('visibilitychange'));
    }, data);
    await sleep(50);
  };
  const screen = async name => {
    if (!process.env.SHOTS) return;
    const cdp = await page.target().createCDPSession();
    const { data } = await cdp.send('Page.captureScreenshot', { format: 'png' });
    await cdp.detach();
    fs.mkdirSync(process.env.SHOTS, { recursive: true });
    fs.writeFileSync(path.join(process.env.SHOTS, name + '.png'), Buffer.from(data, 'base64'));
  };
  const checkLayout = async () => {
    const problems = await page.evaluate(() => {
      const result = [];
      if (document.documentElement.scrollWidth > innerWidth) result.push('横向溢出');
      for (const el of document.querySelectorAll('button, a, input, summary')) {
        if (!el.offsetHeight || getComputedStyle(el).visibility === 'hidden') continue;
        if (el.offsetWidth < 48 || el.offsetHeight < 48) result.push('触控区域过小 ' + el.outerHTML.slice(0, 80));
      }
      if (document.getAnimations && document.getAnimations().length) result.push('减少动态效果时仍有动画');
      return result;
    });
    assert.deepEqual(problems, []);
  };
  for (const [width, height, font, theme] of [
    [320, 640, 16, 'light'], [320, 640, 24, 'dark'], [320, 640, 32, 'light'], [360, 800, 16, 'light'],
    [412, 915, 16, 'dark'], [800, 600, 16, 'light'], [1280, 820, 16, 'dark'],
  ]) {
    await viewport(width, height);
    await page.emulateMediaFeatures([{ name: 'prefers-color-scheme', value: theme }, { name: 'prefers-reduced-motion', value: 'reduce' }]);
    await page.goto(url);
    await page.waitForSelector('.hero.success');
    await page.evaluate(font => { document.documentElement.style.fontSize = font + 'px'; }, font);
    await sleep(60);
    if (width === 320 && font === 16) {
      assert.ok(await page.evaluate(() => document.querySelector('.shortcuts').getBoundingClientRect().bottom
        <= document.querySelector('nav').getBoundingClientRect().top));
    }
    if (width === 360) {
      const metrics = await page.evaluate(async () => {
        const top = Math.round(document.querySelector('.overview .item').getBoundingClientRect().top);
        const bottom = document.querySelector('.shortcuts').getBoundingClientRect().bottom;
        const nav = document.querySelector('nav').getBoundingClientRect().top;
        let writes = 0;
        const observer = new MutationObserver(records => { writes += records.length; });
        observer.observe(document.body, { subtree: true, attributes: true, characterData: true, childList: true });
        for (let i = 0; i < 3; i++) {
          document.dispatchEvent(new Event('visibilitychange'));
          await new Promise(resolve => setTimeout(resolve, 50));
        }
        observer.disconnect();
        return { top, bottom, nav, writes, probes: calls.filter(c => c === 'probe').length };
      });
      console.log('360×800', metrics);
      assert.ok(metrics.top <= 520 && metrics.bottom <= metrics.nav);
      assert.equal(metrics.probes, 4);
      assert.equal(metrics.writes, 0);
      await page.evaluate(() => {
        const s = document.documentElement.style;
        s.setProperty('--window-inset-top', '27px');
        s.setProperty('--window-inset-bottom', '28px');
      });
      await page.waitForFunction(() => document.querySelector('.shortcuts').getBoundingClientRect().bottom
        <= document.querySelector('nav').getBoundingClientRect().top);
      await page.evaluate(() => {
        document.documentElement.style.removeProperty('--window-inset-top');
        document.documentElement.style.removeProperty('--window-inset-bottom');
      });
      await sleep(60);
    }
    const audit = process.env.AXE && [360, 412].includes(width);
    if (audit) await page.addScriptTag({ path: require.resolve('axe-core/axe.min.js') });
    for (const id of ['overview', 'connection', 'manage', 'diagnostics']) {
      await go(id);
      await checkLayout();
      if (audit) {
        const violations = await page.evaluate(async () => {
          const results = await axe.run({ runOnly: ['wcag2a', 'wcag2aa', 'wcag21a', 'wcag21aa', 'wcag22aa'] });
          return results.violations.map(v => [v.id, v.nodes.map(n => n.target)]);
        });
        assert.deepEqual(violations, []);
      }
      await screen(width + '-' + font + '-' + id);
    }
  }
  console.log('布局与减少动画通过');
  await viewport(360, 800);
  await page.goto(url);
  await page.waitForSelector('.hero.success');
  // 诊断页在第一次打开时才建 DOM（首屏懒构建）。
  await go('diagnostics');
  assert.equal(await page.$$eval('.diag-row', rows => rows.length), wx ? 18 : 17);
  await go('overview');
  const result = await page.evaluate(async () => {
    const initial = calls.length;
    const fire = () => document.dispatchEvent(new Event('visibilitychange'));
    Object.defineProperty(document, 'hidden', { configurable: true, value: true });
    fire();
    const paused = calls.length === initial;
    delete document.hidden;
    window.hold = 'probe';
    const clean = snapshot;
    window.snapshot = { ...clean, enabled: 0 };
    fire();
    window.snapshot = clean;
    fire();
    fire();
    const writes = [];
    const title = document.querySelector('.hero h2');
    const observer = new MutationObserver(() => writes.push(title.textContent));
    observer.observe(title, { childList: true });
    window.hold = '';
    window.release();
    await new Promise(resolve => setTimeout(resolve, 80));
    observer.disconnect();
    return { paused, count: calls.length - initial, writes };
  });
  assert.deepEqual(result, { paused: true, count: 2, writes: [] });
  await click('.shortcuts .filled');
  assert.ok(await page.evaluate(t => copied.includes(t), token));
  await click('.overview .more[href="#connection"]');
  await page.waitForSelector('#port', { visible: true });
  await click('[aria-label="复制 WebSocket 地址"]');
  assert.equal(await page.evaluate(() => copied), 'ws://127.0.0.1:' + port + '/v1/events');
  await input('#port', '80');
  assert.ok(await page.$eval('.form .filled', b => b.disabled));
  await input('#port', '65535');
  await input('#token', '  bad');
  assert.ok(await page.$eval('.form .filled', b => b.disabled));
  await click('.form-tools .btn');
  assert.equal(await page.$eval('#token', el => el.value.length), 64);
  await click('.field .icon-btn');
  await go('manage');
  await refresh(sample());
  await go('connection');
  assert.ok(await page.$eval('#token', el => el.type === 'password'));
  assert.equal(await page.$eval('#port', el => el.value), '65535');
  await click('.form-tools .btn:last-child');
  assert.equal(await page.$eval('#port', el => el.value), String(port));
  await input('#port', '5603');
  if (!wx) await click('.form input[type="checkbox"]');
  await page.evaluate(() => { window.failWrite = true; });
  await click('.form .filled');
  await page.waitForFunction(() => document.querySelector('.snack-text').textContent === '写入失败');
  assert.equal(await page.$eval('#port', el => el.value), '5603');
  const action = wx ? 'write-conf' : 'write-config';
  await page.evaluate(action => { window.failWrite = false; window.hold = action; }, action);
  await click('.form .filled');
  await click('.form .filled');
  assert.ok(await page.$eval('#port', el => el.disabled));
  await page.evaluate(() => { window.hold = ''; window.release(); });
  await page.waitForFunction(() => !document.getElementById('port').disabled);
  await sleep(60);
  assert.equal(await page.evaluate(action => calls.filter(c => c === action).length, action), 2);
  const output = await page.evaluate(wx => atob(wx ? snapshot.conf : snapshot.config), wx);
  if (wx) assert.equal(output, 'port=5603\ntoken=' + token + '\n');
  else assert.deepEqual(JSON.parse(output), { ...config, manual_self_messages: false, port: 5603, revision: 6 });
  assert.equal(await page.$eval('#port', el => el.value), '5603');
  await input('#port', '5604');
  await refresh(sample());
  await click('.form .filled');
  await page.waitForSelector('dialog[open]');
  await click('dialog .text');
  await page.waitForSelector('dialog', { hidden: true });
  await click('.form-tools .btn:last-child');
  assert.equal(await page.$eval('#port', el => el.value), String(port));
  await go('manage');
  await click('.manage .danger');
  await page.waitForSelector('dialog[open]');
  await page.keyboard.press('Escape');
  await page.waitForSelector('dialog', { hidden: true });
  assert.ok(await page.evaluate(() => !calls.includes('guard')));
  // 外观主题切换、导航胶囊与诊断分组
  await click('.seg-btn[data-value="dark"]');
  assert.equal(await page.evaluate(() => document.documentElement.dataset.theme), 'dark');
  await click('.seg-btn[data-value="light"]');
  assert.equal(await page.evaluate(() => document.documentElement.dataset.theme), 'light');
  await click('.seg-btn[data-value="auto"]');
  assert.equal(await page.evaluate(() => document.documentElement.dataset.theme),
    await page.evaluate(() => matchMedia('(prefers-color-scheme: dark)').matches ? 'dark' : 'light'));
  assert.equal(await page.evaluate(() => document.querySelector('nav').classList.contains('has-pill')), true);
  assert.equal(await page.$$eval('.diag-group', g => g.length), 3);
  console.log('复制、校验、草稿、并发保存、冲突与取消通过');

  const next = wx ? 'v9.0.0' : '9.0.0';
  const tag = wx ? next : '999-' + next;
  const file = wx ? 'satori-wx-server-' + tag + '.zip' : 'SatoriQQ-module.zip';
  const manifest = b64({ version: next, versionCode: 999, tag, sha256: 'a'.repeat(64), size: 1024,
    zipUrl: 'https://github.com/araea/' + prop.id.replace('_', '-') + '/releases/download/' + tag + '/' + file });
  await page.evaluate(m => { window.manifest = m; }, manifest);
  await click('.manage .group [aria-busy]');
  await page.waitForSelector('.card.update:not([hidden])');
  await click('.update .filled');
  await click('dialog .text');
  await page.waitForSelector('dialog', { hidden: true });
  assert.ok(await page.evaluate(() => !calls.includes('update-install')));
  await refresh({ ...sample(), update: 1, update_code: 999, update_version: next });
  assert.equal(await page.$eval('.card.boot', el => el.hidden), false);
  await go('overview');
  const original = sample();
  if (!wx) {
    const row = label => page.$$eval('.diag-row', (rows, label) => {
      const r = rows.find(x => x.firstChild.textContent === label);
      return [r.dataset.tone, ...Array.from(r.querySelectorAll('dd'), e => e.textContent)];
    }, label);
    const probe = changes => refresh({ ...original, health: JSON.stringify({ ...health, ...changes }) });
    await refresh(original);
    await go('diagnostics');
    assert.deepEqual(await row('QQ 版本'), ['ok', '9.5.0 → 9.5.5（17558）']);
    assert.deepEqual(await row('内核接口'), ['ok', '383 / 383 通过']);
    assert.equal(await read('.filter:last-child'), '需关注 0');
    assert.deepEqual(await row('内核会话'), ['ok', '已就绪（NT）', '[ok/getWrapperSession]']);
    assert.ok(!(await page.$$eval('.diag-row', rows => rows.map(r => r.textContent))).some(t => t.includes('[object Object]')));
    await click('.diagnostics .btn.tonal');
    assert.ok(await page.evaluate(id => copied.includes('内核会话：已就绪') && copied.includes('启动阶段：running')
      && !copied.includes('[object Object]') && !copied.includes(id) && !copied.includes('[ok/getWrapperSession]'), 'qq-session-01'));
    const probeHealth = hz => refresh({ ...original, health: JSON.stringify(hz) });
    await probeHealth({ ...health, platform_extension: { session_diag: 'session-no-listener/NT [ok/getWrapperSession] err=private-' + token } });
    assert.deepEqual(await row('内核会话'), ['warn', '会话已取得，监听未挂上（NT）', '[ok/getWrapperSession] err=private-' + token]);
    assert.equal(await read('.filter:last-child'), '需关注 1');
    await click('.diagnostics .btn.tonal');
    assert.ok(await page.evaluate(t => copied.includes('内核会话：等待监听') && !copied.includes(t)
      && !copied.includes('[object Object]'), token));
    await probeHealth({ ...health, platform_extension: { session_diag: 'no-session [no-session]' } });
    assert.deepEqual(await row('内核会话'), ['error', '未取得', '[no-session]']);
    await click('.diagnostics .btn.tonal');
    assert.ok(await page.evaluate(() => copied.includes('内核会话：未取得')));
    await probeHealth({ ...health, session: 'ready/NT [legacy/probe]', platform_extension: undefined });
    assert.deepEqual(await row('内核会话'), ['ok', '已就绪（NT）', '[legacy/probe]']);
    await probeHealth({ ...health, session: { id: 'secret-session', epoch: 9, sequence: 10 },
      platform_extension: undefined, online: false, online_detail: { reason: '', session: true, listener: false } });
    assert.deepEqual(await row('内核会话'), ['warn', '会话已取得，监听未挂上']);
    await go('overview');
    assert.match(await read('.hero h2'), /内核通道未就绪/);
    await probeHealth({ ...health, session: { id: 'secret-session', epoch: 9, sequence: 10 },
      platform_extension: undefined, online: false, online_detail: { reason: '', session: true, listener: true } });
    assert.match(await read('.hero h2'), /等待登录/);
    await refresh(original);
    await go('diagnostics');
    await probe({ qq_version: '9.5.0', qq_version_code: 17430 });
    assert.deepEqual(await row('QQ 版本'), ['ok', '9.5.0（17430）']);
    await probe({ qq_version: '9.5.5', qq_version_code: 17559 });
    assert.deepEqual(await row('QQ 版本'), ['neutral', '9.5.5（17559） · 未验证']);
    await probe({ qq_version: '9.6.0', qq_version_code: 17558 });
    assert.equal((await row('QQ 版本'))[0], 'neutral');
    await probe({ qq_upgrade: { from: '9.5.5', from_code: 17550, to: '9.5.5', to_code: 17558 } });
    assert.deepEqual(await row('QQ 版本'), ['ok', '9.5.5（17550 → 17558）']);
    for (const changes of [{ passed: 0, total: 0 }, { passed: 384 }, { ok: false },
      { missing: 1 }, { missing: -1 }, { passed: '383' }, { passed: 382.5 }]) {
      await probe({ compat: { ...health.compat, ...changes } });
      assert.deepEqual(await row('内核接口'), ['warn', '自检结果不完整']);
    }
    await probe({ compat: { error: 'private-' + token } });
    assert.equal((await row('内核接口'))[0], 'error');
    await click('.diagnostics .btn.tonal');
    assert.ok(await page.evaluate(t => copied.includes('自检异常') && !copied.includes(t), token));
    await probe({ compat: { ok: false, passed: 382, total: 383, missing: 2, first_missing: 'IKernelGroupService.reqToJoinGroup' } });
    assert.equal(await read('.filter:last-child'), '需关注 1');
    await click('.filter:last-child');
    assert.equal(await page.$$eval('.diag-row:not([hidden])', rows => rows.length), 1);
    assert.deepEqual(await row('内核接口'), ['warn', '1 项未通过 · 群组', 'IKernelGroupService.reqToJoinGroup']);
    await checkLayout();
    if (process.env.SHOTS) await page.waitForSelector('.snackbar', { hidden: true });
    await screen('compat-gap');
    await click('.diagnostics .btn.tonal');
    assert.ok(await page.evaluate(() => copied.includes('IKernelGroupService.reqToJoinGroup')));
    await click('.filter:first-child');
    await refresh({ ...original, update: 1, update_version: version, health: JSON.stringify({ ...health, version: '0.62.5' }) });
    assert.deepEqual(await row('内核接口'), ['ok', '383 / 383 通过']);
    assert.equal(await read('.bar .version'), 'v0.62.5');
    assert.equal(await read('.filter:last-child'), '需关注 1');
    assert.deepEqual(await row('已安装的模块'), ['warn', version + ' · 待重启手机']);
    await go('overview');
    const waiting = { online: false, online_detail: { reason: 'session-missing' } };
    await probe(waiting);
    assert.ok(!(await read('.hero')).includes('尚未验证'));
    await probe({ ...waiting, qq_version_code: 17559 });
    assert.match(await read('.hero'), /17559.*尚未验证/);
    await refresh({ ...original, update: 1, update_version: version, health: JSON.stringify({ ...health, ...waiting }) });
    assert.match(await read('.hero'), /重启手机/);
    assert.ok(!(await read('.hero')).includes('重新启动 QQ'));
    console.log('QQ 构建、自检缺项、同名升级、待重启与报告脱敏通过');
  }
  const down = { ...original, pid: 0, http: 0, health: '', status: '', meta: '', kernel_log: b64('private-' + token) };
  await refresh(down);
  assert.match(await read('.hero h2'), /没有在运行/);
  await go('diagnostics');
  await click('.filter:last-child');
  const count = await page.$$eval('.diag-row:not([hidden])', rows => rows.length);
  assert.ok(count > 0 && count < 17);
  await click('.diagnostics .btn.tonal');
  const report = await page.evaluate(() => copied);
  assert.ok(report.includes('系统版本') && !report.includes(token) && !report.includes('private-'));
  await go('overview');
  await refresh({ ...down, installed: 0 });
  assert.match(await read('.hero h2'), /没有安装/);
  await refresh({ ...down, pid: 2026, frozen: 1 });
  assert.match(await read('.hero h2'), /冻结/);
  await refresh({ ...original, enabled: 0, http: 0, health: '' });
  assert.equal(await read('.hero h2'), '已关闭');
  await refresh(wx ? { ...original, meta: '' } : { ...original, health: JSON.stringify({ ...health, online: false, online_detail: { reason: 'account-unknown' } }) });
  assert.match(await read('.hero h2'), /账号状态未知|正在识别账号/);
  await refresh(wx ? { ...original, status: JSON.stringify({ ...status, keepalive: { enabled: true, notify: 'disabled' } }) }
    : { ...original, health: JSON.stringify({ ...health, notice: 'disabled/channel' }) });
  assert.equal(await page.$eval('.alert-card', el => el.hidden), false);
  await refresh(wx ? { ...original, status: JSON.stringify({ ...status, send: { state: 'incompatible', detail: 'private-' + token } }) }
    : { ...original, health: JSON.stringify({ ...health, online: false, online_detail: { reason: 'listener-missing', listener_error: token } }) });
  await go('diagnostics');
  await click('.diagnostics .btn.tonal');
  assert.ok(await page.evaluate(t => !copied.includes(t), token));
  await go('overview');
  await refresh(original);
  await go('diagnostics');
  await click('.diagnostics .btn.tonal');
  const ready = await page.evaluate(() => copied);
  assert.ok(!ready.includes(token) && !/林间月|wx_demo|123456789/.test(ready));
  assert.ok(!ready.includes('[object Object]'));
  await go('overview');
  await refresh(wx ? { ...original, conf: '!!' } : { ...original, config: b64('[]') });
  assert.match(await read('.hero h2'), /无效/);
  assert.ok(await page.$eval('.shortcuts .filled', b => b.disabled));
  await click('.hero .actions button');
  await page.waitForSelector('#port', { visible: true });
  await go('overview');
  await page.evaluate(() => { delete window.ksu; delete window.apatch; });
  await refresh(original);
  assert.match(await read('.hero h2'), /root 管理器/);
  assert.ok(await page.$eval('.shortcuts .filled', b => b.disabled));
  assert.deepEqual(errors, []);
  console.log('更新回退、诊断筛选、脱敏、通知、离线与无桥接通过');
}

async function main() {
  for (const file of fs.readdirSync(webroot).filter(f => f.endsWith('.js'))) {
    const code = fs.readFileSync(path.join(webroot, file), 'utf8');
    require('acorn').parse(code, { ecmaVersion: 2018, sourceType: 'module' });
  }
  const server = http.createServer((req, res) => {
    const file = req.url === '/' ? 'index.html' : req.url.slice(1);
    if (req.url === '/internal/insets.css') { res.writeHead(200, { 'Content-Type': 'text/css' }); return res.end(); }
    if (!/^[a-z]+\.(html|js|css)$/.test(file)) { res.writeHead(404); return res.end(); }
    res.setHeader('Content-Type', file.endsWith('.js') ? 'text/javascript' : file.endsWith('.css') ? 'text/css' : 'text/html');
    res.end(fs.readFileSync(path.join(webroot, file)));
  });
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  let browser, page;
  try {
    browser = process.env.BROWSER_URL ? await puppeteer.connect({ browserURL: process.env.BROWSER_URL, defaultViewport: null })
      : await puppeteer.launch({ executablePath: process.env.CHROMIUM || 'chromium-browser', headless: true,
        args: ['--disable-gpu', '--hide-scrollbars', '--disable-background-networking', ...(process.env.NO_SANDBOX ? ['--no-sandbox'] : [])] });
    page = await browser.newPage();
    console.log(prop.id, await browser.version());
    await run(page, 'http://127.0.0.1:' + server.address().port + '/');
  } finally {
    server.close();
    if (page) await page.close();
    if (browser) {
      if (process.env.BROWSER_URL) browser.disconnect();
      else await browser.close();
    }
  }
}

main().catch(error => { console.error(error); process.exitCode = 1; });
