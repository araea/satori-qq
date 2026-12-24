'use strict';

// 只检查 HTTP、当前登录、静态接口与 WebSocket 信令。报告仅含版本、状态和计数。
const { SatoriClient } = require('./satori-client');
const version = v => typeof v === 'string' && /^\d+(?:\.\d+)+$/.test(v) ? v : '';
const count = v => Number.isSafeInteger(v) && v >= 0 ? v : null;

async function probe(result) {
  let client;
  let stage = 'config';
  try {
    client = new SatoriClient({ captureEvents: false });
    stage = 'http';
    const [health, login] = await Promise.all([client.health(), client.call('login.get', {}, 5000)]);
    const hz = health.json || {};
    const account = login.json || {};
    result.health_status = health.http_status;
    result.login_status = login.http_status;
    result.http = [200, 503].includes(health.http_status) && hz.name === 'satori-qq' && hz.listening === true
      && login.http_status === 200 && typeof account.status === 'number';
    result.online = health.http_status === 200 && hz.online === true && account.status === 1;
    result.version = version(hz.version);
    result.qq_version = version(hz.qq_version);
    result.qq_version_code = count(hz.qq_version_code);
    result.platform = account.platform === 'red' ? 'red' : '';
    const audit = hz.compat || {};
    const passed = count(audit.passed), total = count(audit.total), missing = count(audit.missing);
    const ok = audit.ok === true && audit.error === undefined && total > 0 && passed === total && missing === 0;
    result.compat = { ok, passed, total, missing };
    if ([401, 403].includes(login.http_status)) return 'auth';
    if (!result.http) return 'http';

    stage = 'ready';
    const ready = await client.connect(5000);
    const peer = Array.isArray(ready.logins) && ready.logins[0];
    result.ready = !!peer;
    if (!result.ready) return 'ready';
    result.online = result.online && peer.status === 1;
    const id = account.user?.id;
    result.login = account.adapter === 'satori-qq' && peer.adapter === account.adapter
      && account.platform === 'red' && peer.platform === account.platform
      && typeof id === 'string' && /^[1-9]\d*$/.test(id) && id === peer.user?.id && id === String(hz.self_id)
      && (account.self_id == null || account.self_id === id) && (peer.self_id == null || peer.self_id === id);
    stage = 'pong';
    await client.pingPong();
    result.pong = true;
    if (!result.login) return 'identity';
    if (!result.online) return 'offline';
    if (!result.version || !result.qq_version || !result.qq_version_code) return 'version';
    if (!ok) return 'compat';
    return '';
  } catch {
    return stage;
  } finally {
    client?.close();
  }
}

const summary = { satori: 'error', http: false, online: false, ready: false, pong: false, login: false, compat: null };
probe(summary).then(error => {
  if (error) {
    summary.error = error;
    process.exitCode = { config: 2, http: 3, auth: 4, compat: 7 }[error] || 1;
  } else {
    summary.satori = 'ok';
  }
  console.log(JSON.stringify(summary));
});
