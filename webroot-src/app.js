// 知弦特有的状态判定、诊断与配置格式。公共交互见 ui.js。
(function () {
'use strict';
var UI = window.Satori;
var ctl = UI.ctl, fromB64 = UI.fromB64, toB64 = UI.toB64, parseJson = UI.parseJson, snack = UI.snack,
  confirmDialog = UI.confirmDialog, copy = UI.copy, duration = UI.duration, dashboard = UI.dashboard;

const DEFAULT_PORT = 3001;
// 精确匹配版本和构建号。其他构建单独标识，是否有接口缺失看本机自检。
const VERIFIED_QQ = { 17430: '9.5.0', 17558: '9.5.5' };
/** 管理页能改的开关：键、标题、说明。其余键（高级选项）保存时原样保留。 */
const SWITCHES = [
  ['manual_self_messages', '投递手动发送的消息', '以 qq-client:账号 的身份投递手机上发出的消息。'],
];

// ---------------------------------------------------------------- 一次检查

const S = { checked: false, bridge: true, d: null, config: null, configBad: false, health: null, healthPort: 0, guard: null,
  relaunching: false, zygisk: '', so: true, kernelLog: '', stage: '' };

function readProbe(r) {
  const p = r.ok ? r.kv : {};
  S.checked = true;
  S.bridge = r.bridge;
  if (!r.bridge || p.version === undefined) {
    S.d = null;
    S.config = null;
    S.configBad = false;
    S.health = null;
    S.guard = null;
    S.zygisk = '';
    S.so = true;
    S.kernelLog = '';
    S.stage = '';
    return p;
  }
  S.d = {
    module: p.module === '1', disabled: p.disabled === '1', removing: p.removing === '1', updatePending: p.update === '1',
    version: p.version || '', updateVersion: p.update_version || '', enabled: p.enabled !== '0',
    installed: p.installed === '1', qqVersion: p.qq_version || '', qqCode: p.qq_version_code || '', pid: Number(p.pid) || 0, frozen: p.frozen === '1',
  };
  const text = fromB64(p.config);
  S.config = parseJson(text);
  S.configBad = p.config !== undefined && (!S.config || Array.isArray(S.config)
    || (S.config.token != null && typeof S.config.token !== 'string')
    || (S.config.port != null && (!Number.isInteger(S.config.port) || S.config.port < 1024 || S.config.port > 65535)));
  if (S.configBad) S.config = null;
  S.health = healthSummary(parseJson(p.health));
  S.healthPort = Number(p.health_port) || 0;
  S.guard = parseJson(p.guard);
  S.zygisk = p.zygisk || '';
  S.so = p.so !== '0';
  S.kernelLog = fromB64(p.kernel_log) || '';
  S.stage = p.stage || '';
  return p;
}

const cfg = () => S.config || {};
const port = () => (Number.isInteger(cfg().port) ? cfg().port : DEFAULT_PORT);
const revision = () => Number(cfg().revision) || 0;
const detail = () => (S.health && S.health.online_detail) || {};

/** satori-link/v1 把平台诊断放进 platform_extension；缺省字段回退到顶层，兼容旧构建。 */
function healthSummary(hz) {
  if (!hz || typeof hz !== 'object' || Array.isArray(hz)) return null;
  const ext = hz.platform_extension;
  if (ext && typeof ext === 'object' && !Array.isArray(ext)) {
    for (const key of Object.keys(ext)) {
      if (hz[key] === undefined) hz[key] = ext[key];
    }
  }
  return hz;
}

/** 内核会话现场：0.66 起移到 platform_extension.session_diag，旧快照的 session 是字符串。 */
function kernelSession(hz) {
  if (!hz) return '';
  if (typeof hz.session_diag === 'string' && hz.session_diag) return hz.session_diag;
  const ext = hz.platform_extension;
  if (ext && typeof ext.session_diag === 'string' && ext.session_diag) return ext.session_diag;
  return typeof hz.session === 'string' ? hz.session : '';
}
function qqBuild() {
  const hz = S.health || {}, d = S.d || {};
  const name = hz.qq_version || d.qqVersion || '';
  const code = Number(hz.qq_version_code || (name === d.qqVersion && d.qqCode)) || 0;
  const verified = !!name && VERIFIED_QQ[code] === name;
  const label = name ? name + (code ? `（${code}）` : '') : d.installed ? '已安装' : '未知';
  return { name, code, verified, label };
}

function clientRow() {
  const { name, code, verified, label } = qqBuild();
  if (S.d && !S.d.installed && !name) return { value: '未安装', tone: 'neutral' };
  if (!verified) return { value: label + (name && code ? ' · 未验证' : ''), tone: 'neutral' };
  const change = S.health && S.health.qq_upgrade;
  let value = label;
  if (change && change.to === name && change.to_code === code && /^\d+(\.\d+)+$/.test(change.from)) {
    if (change.from !== name) value = `${change.from} → ${label}`;
    else if (Number.isSafeInteger(change.from_code) && change.from_code > 0 && change.from_code !== code)
      value = `${name}（${change.from_code} → ${code}）`;
  }
  return { value, tone: 'ok' };
}

function compatRow(c, shared) {
  if (!c) return { value: S.health ? '待检查' : '—', tone: 'neutral' };
  if (c.error) return { value: shared ? '自检异常' : `自检异常 · ${String(c.error).slice(0, 120)}`, tone: 'error' };
  const { passed, total, missing, ok } = c;
  if (!Number.isSafeInteger(total) || total <= 0 || !Number.isSafeInteger(passed) || passed < 0 || passed > total
      || typeof ok !== 'boolean' || ok !== (passed === total)
      || !Number.isSafeInteger(missing) || missing < 0 || ok !== (missing === 0)) {
    return { value: '自检结果不完整', tone: 'warn' };
  }
  if (ok) return { value: `${passed} / ${total} 通过`, tone: 'ok' };
  // 一个结构体可缺少多个字段。单列未通过的检查数，避免把字段数误作检查数。
  const first = typeof c.first_missing === 'string' && /^[A-Za-z_$][\w.$]{0,159}$/.test(c.first_missing)
    ? c.first_missing.replace(/^com\.tencent\.qqnt\.kernel(public)?\.nativeinterface\./, '') : '';
  const area = /^IKernel(\w+?)(Service|Listener)\./.exec(first);
  const topic = area && { Msg: '消息', Group: '群组', Buddy: '好友', Profile: '资料',
    Search: '搜索', RichMedia: '文件与媒体', RecentContact: '最近会话' }[area[1]];
  return { value: `${total - passed} 项未通过` + (topic ? ` · ${topic}` : ''), detail: first, tone: 'warn' };
}

function stageInfo() {
  const text = S.stage || '';
  const pid = Number((/pid=(\d+)/.exec(text) || [])[1]) || 0;
  const step = ((/step=([^\n|]+)/.exec(text) || [])[1] || '').trim();
  return { pid, step, same: pid > 0 && pid === (S.d && S.d.pid) };
}

function state() {
  if (!S.checked) return 'checking';
  const d = S.d;
  if (!d) return S.bridge ? 'probe-failed' : 'no-root';
  if (!d.module) return d.updatePending ? 'module-pending' : 'no-module';
  if (d.disabled || d.removing) return 'module-off';
  if (!d.enabled) return 'disabled';
  if (S.configBad) return 'config-bad';
  if (S.relaunching) return 'relaunching';
  const hz = S.health;
  if (!hz) {
    if (!S.so) return 'module-broken';
    if (!d.installed) return 'no-qq';
    if (!d.pid) return 'stopped';
    if (d.frozen) return 'frozen';
    const si = stageInfo();
    if (si.same) {
      if (si.step === 'disabled') return 'disabled';
      if (si.step === 'config-invalid') return 'config-bad';
      if (/^(failed|bootstrap-error|start-error):/.test(si.step)) return 'start-failed';
    }
    if (S.zygisk === 'missing' || !si.same) return 'not-injected';
    return 'unreachable';
  }
  if (hz.config_status === 'module-invalid') return 'config-bad';
  if (!hz.listening) return 'not-listening';
  if (!hz.online) {
    const reason = detail().reason || '';
    if (['session-missing', 'msg-service-missing', 'listener-missing'].includes(reason)) return 'bridge-wait';
    if (reason === 'account-unknown') return 'identifying';
    if (!reason) {
      const diag = kernelSession(hz), info = detail();
      if (diag ? !diag.startsWith('ready') : (info.session === false || info.listener === false)) return 'bridge-wait';
    }
    return 'logged-out';
  }
  return 'ready';
}

/** 已保存的设置有没有被运行中的服务采用：Zygisk 只在 QQ 启动时读 config.json。 */
function pending() {
  const hz = S.health;
  if (!hz || !S.config) return false;
  return hz.config_status !== 'module' || (Number(hz.config_revision) || 0) !== revision() || S.healthPort !== port();
}

// ---------------------------------------------------------------- 动作

async function act(args, fail, done) {
  const r = await ctl(...args);
  if (!r.ok || r.kv.error) snack(r.kv.error || fail);
  else if (done) snack(done);
  ui.refresh();
  return r;
}

const openQQ = () => act(['open'], '没能打开 QQ');
const openNotifySettings = () => act(['notify-settings'], '没能打开通知设置');

async function relaunch() {
  if (S.relaunching) return;
  S.relaunching = true;
  ui.render();
  await act(['relaunch'], '没能重新启动 QQ');
  setTimeout(() => { S.relaunching = false; ui.refresh(); }, 4000);
}

const setEnabled = (on) => act(['set-enabled', on ? '1' : '0'], '没能写入模块开关', on ? '模块已开启' : '模块已关闭');
const setGuard = (on) => act(['guard', on ? 'start' : 'stop'], '看守没有响应', on ? '常驻守护已开启' : '常驻守护已暂停');

async function stopQQ() {
  if (await confirmDialog({ title: '停止保活并关闭 QQ？', body: '看守转为暂停，QQ 被强行停止；之后不会自动拉起，直到重新开启守护。', ok: '关闭 QQ', danger: true })) {
    act(['guard', 'kill'], '看守没有响应', 'QQ 已关闭，守护已暂停');
  }
}

// ---------------------------------------------------------------- 结论

const copyDiagAction = { label: '复制诊断', icon: 'copy', kind: 'tonal', run: () => copy(report(), '诊断报告') };

function bridgeDetail(reason) {
  const { code, verified, label } = qqBuild();
  if (S.d.updatePending) return '新模块还未生效。请先重启手机，再打开 QQ 查看连接状态。';
  if (reason === 'msg-service-missing') {
    return 'QQ 内核会话已经拿到，但消息服务还没有返回。通常是在 QQ 启动过程中，稍等片刻或重新启动 QQ 即可。';
  }
  if (reason === 'listener-missing') {
    const err = detail().listener_error ? `现场：${String(detail().listener_error).slice(0, 120)}。` : '';
    return `QQ 内核会话已经拿到，但消息监听还没有挂上。${err}重新启动 QQ 通常可以恢复；若反复出现，请复制诊断报告反馈。`;
  }
  if (code && !verified) {
    return `QQ ${label} 尚未验证。请重新启动 QQ，若仍无法取得内核会话，请复制诊断报告反馈。`;
  }
  return `正在等待 QQ ${label} 的内核会话。若长时间没有连接，请重新启动 QQ。`;
}

function heroLine() {
  const hz = S.health;
  const open = { label: '打开 QQ', run: openQQ, icon: 'open' };
  const restart = { label: '重新启动 QQ', run: relaunch, icon: 'restart' };
  switch (state()) {
    case 'checking': return { tone: 'neutral', title: '正在检查', detail: '正在连接 QQ 里的知弦服务…' };
    case 'no-root': return { tone: 'error', title: '需要在 root 管理器里打开', detail: '这个页面通过 KernelSU / APatch 的模块网页界面执行 root 命令；在模块列表里点知弦打开它。' };
    case 'probe-failed': return { tone: 'error', title: '读取模块状态失败', detail: 'root 命令已经执行，但没有读到模块信息。重新打开管理页；若仍失败，检查模块目录 /data/adb/modules/satori_qq 是否完整。' };
    case 'module-pending': return { tone: 'warning', title: '重启手机后启用', detail: '知弦模块已经刷入，重启手机后生效。' };
    case 'no-module': return { tone: 'error', title: '没有安装知弦模块', detail: '用 KernelSU 或 Magisk 刷入 SatoriQQ-module.zip，然后重启手机。模块依赖 Zygisk。' };
    case 'module-off': return S.d.removing
      ? { tone: 'warning', title: '模块将被卸载', detail: '知弦模块已标记为卸载，重启手机后移除。要保留它，在模块列表里撤销卸载。' }
      : { tone: 'warning', title: '模块已停用', detail: '在模块列表里重新启用知弦，然后重启手机。' };
    case 'disabled': return { tone: 'neutral', title: '已关闭', detail: '模块开关已关闭：不监听端口、不显示通知、不保活，和没有安装时一样。', actions: [{ label: '开启模块', run: () => setEnabled(true), icon: 'power' }] };
    case 'relaunching': return { tone: 'neutral', title: '正在重新启动 QQ', detail: '新设置随 QQ 启动生效；服务恢复后，客户端会自动重连。' };
    case 'no-qq': return { tone: 'error', title: '没有安装 QQ', detail: '知弦运行在 QQ 里，请先安装 QQ。' };
    case 'stopped': return { tone: 'warning', title: 'QQ 没有在运行', detail: '知弦服务随 QQ 启动。打开 QQ 后服务随之恢复。', actions: [open] };
    case 'frozen': return { tone: 'warning', title: 'QQ 被系统冻结了', detail: 'QQ 退到后台后被系统冻结，服务随之暂停。开启常驻守护后，看守会在冻结时立即解冻。', actions: [open] };
    case 'module-broken': return {
      tone: 'error', title: '模块文件缺失',
      detail: '模块目录里的 zygisk/arm64-v8a.so 不见了或无法读取。重新刷入完整的 SatoriQQ-module.zip，然后重启手机。',
      actions: [copyDiagAction],
    };
    case 'not-injected': {
      const si = stageInfo();
      return {
        tone: 'error', title: '模块未被加载',
        detail: S.zygisk === 'missing'
          ? 'QQ 在运行，但 Zygisk Next 的已加载列表里没有知弦。请确认 Zygisk Next 已安装并启用、模块作用域包含 QQ、知弦模块处于启用状态，然后重启手机。'
          : si.pid > 0 && !si.same
            ? `Zygisk 已预载知弦，但当前 QQ 进程（${S.d.pid || '?'}）里没有模块启动记录，上一次记录来自进程 ${si.pid}（${si.step || '未知阶段'}）。请重新启动 QQ；若仍无效，重启手机后再试。`
            : 'QQ 在运行，但当前进程里没有知弦的启动记录。请确认 Zygisk Next 已启用应用模块、知弦模块处于启用状态，然后重启手机。',
        actions: [restart, copyDiagAction],
      };
    }
    case 'start-failed': {
      const step = stageInfo().step;
      return {
        tone: 'error', title: '服务启动失败',
        detail: `知弦已注入 QQ，但桥接在启动阶段报错（${step.replace(/^(failed|bootstrap-error|start-error):/, '')}）。重新启动 QQ 后再试；若反复出现，请复制诊断报告反馈。`,
        actions: [restart, copyDiagAction],
      };
    }
    case 'unreachable': {
      const si = stageInfo();
      let detail;
      if (S.d.updatePending) detail = '模块更新已经刷入但还没生效。重启手机后再试。';
      else if (si.same && si.step.startsWith('running')) {
        detail = `知弦报告正在运行，但本机端口 ${port()} 的健康检查没有响应。可能连接设置里的主机 / 端口与实际监听不一致，检查设置后重新启动 QQ。`;
      } else if (si.same && si.step.startsWith('listen-error:')) {
        detail = `知弦已加载，但端口 ${port()} 绑定失败：${si.step.slice('listen-error:'.length).slice(0, 140)}。端口可能被其他应用占用，换一个端口并重新启动 QQ。`;
      } else if (si.same && si.step.startsWith('not-listening')) {
        detail = `知弦已加载，但本机端口 ${port()} 还没有开始监听。端口可能被占用或状态循环未启动；重新启动 QQ，若仍无效请复制诊断报告反馈。`;
      } else if (si.same && si.step === 'boot') {
        detail = '知弦已注入 QQ，但桥接初始化中途停住（配置或运行环境异常）。请复制诊断报告反馈。';
      } else if (si.same && si.step === 'started') {
        detail = '知弦桥接已启动，但本机端口还没有就绪。重新启动 QQ；若仍无效请复制诊断报告反馈。';
      } else {
        detail = S.zygisk === 'loaded'
          ? 'Zygisk 已经加载知弦，但 QQ 里的本机端口没有响应。可能是启动时桥接报错或端口被占用；先重新启动 QQ，若仍无效请复制诊断报告反馈。'
          : 'QQ 在运行，但没有连上里面的知弦服务。刚刷入模块时需要重启手机；若重启 QQ 仍未恢复，请检查 Zygisk Next 是否已启用应用模块。';
      }
      return { tone: 'error', title: '未连接', detail, actions: [restart, copyDiagAction] };
    }
    case 'config-bad': return {
      tone: 'error', title: '设置文件无效',
      detail: '模块目录里的 config.json 读不出来，服务保持关闭。在连接设置里重新保存一次，再重新启动 QQ。',
      actions: [{ label: '前往设置', run: () => { location.hash = 'connection'; }, icon: 'settings' }, restart],
    };
    case 'not-listening': return { tone: 'warning', title: '服务端口未就绪', detail: `模块已经加载，但本机端口 ${S.healthPort || port()} 还没有就绪。重新启动 QQ 通常可以恢复。`, actions: [restart, copyDiagAction] };
    case 'bridge-wait': return {
      tone: 'error', title: '内核通道未就绪',
      detail: bridgeDetail(detail().reason || 'session-missing'),
      actions: S.d.updatePending ? [copyDiagAction] : [restart, copyDiagAction],
    };
    case 'identifying': return {
      tone: 'warning', title: '正在识别账号',
      detail: 'QQ 内核已经接通，正在读取当前账号信息。通常一两秒内完成；若长时间停留，重新启动 QQ。',
      actions: [restart, copyDiagAction],
    };
    case 'logged-out': {
      const reason = detail().reason || '';
      const text = reason === 'login-screen'
        ? 'QQ 正停在登录页。完成登录后服务会自动恢复。'
        : reason === 'runtime-logout'
          ? 'QQ 已退出登录。在 QQ 里重新登录后，客户端就能收发消息。'
          : '本机服务已就绪，但 QQ 还没有可用的登录账号。打开 QQ 登录后自动恢复。';
      return { tone: 'warning', title: '等待登录', detail: text, actions: [open] };
    }
    default: {
      return {
        tone: 'success', title: '连接就绪',
        detail: hz.self_id ? `已登录 · ${hz.self_id}` : 'QQ 已登录',
      };
    }
  }
}

function chainItems() {
  const hz = S.health;
  const st = state();
  if (!hz || ['disabled', 'module-off', 'config-bad', 'relaunching', 'module-pending', 'no-module'].includes(st)) {
    const text = { disabled: '已关闭', 'module-off': '已停用', checking: '检查中', relaunching: '重启中',
      'config-bad': '配置无效', stopped: '未启动', frozen: '已冻结', 'no-qq': '未安装' }[st];
    return [{ tone: 'info', sub: '—' }, { tone: text ? 'wait' : 'fail', sub: text || '未连接' }, { tone: 'info', sub: '—' }];
  }
  const account = { 'bridge-wait': '等待内核', identifying: '识别中', 'logged-out': '待登录' };
  return [
    { tone: hz.online ? 'ok' : 'wait', sub: hz.online ? '已登录' : account[st] || '未登录' },
    { tone: hz.listening ? 'ok' : 'fail', sub: hz.listening ? '监听中' : '未就绪' },
    { tone: hz.connections ? 'ok' : 'wait', sub: hz.connections ? '已接入' : '等待接入' },
  ];
}

function guardText() {
  const g = S.guard;
  if (!g) return S.d ? '不可用：没有找到 qqguard' : '正在读取守护状态…';
  if (g.mode !== 'ARMED') return '已暂停，QQ 退出后不会被自动拉起';
  return `保活中${g.running ? '' : '，但看守进程未运行'}${g.qq_frozen ? '；QQ 当前被系统冻结' : ''}`;
}

const REASON_LABEL = {
  ready: '正常',
  'ready-nt': '正常（内核已确认）',
  'session-missing': '内核会话未取得（session-missing）',
  'msg-service-missing': '消息服务未返回（msg-service-missing）',
  'listener-missing': '消息监听未挂上（listener-missing）',
  'login-screen': 'QQ 停在登录页（login-screen）',
  'account-unknown': '账号尚未识别（account-unknown）',
  'runtime-logout': 'QQ 已退出登录（runtime-logout）',
  initial: '等待首次检测（initial）',
};

function sessionInfo(hz) {
  if (!hz) return { value: '—', tone: 'neutral', detail: '' };
  const raw = kernelSession(hz);
  if (raw) {
    // 形如 ready/CppProxy [ok/getWrapperSession]；方括号后的现场放进详情行，首屏只留结论。
    const cut = raw.indexOf(' [');
    const head = cut >= 0 ? raw.slice(0, cut) : raw;
    const detail = cut >= 0 ? raw.slice(cut + 1).trim() : '';
    if (head === 'ready' || head.startsWith('ready/')) {
      const cls = head.slice(6);
      return { value: '已就绪' + (cls ? `（${cls}）` : ''), tone: 'ok', detail };
    }
    if (head === 'session-no-listener' || head.startsWith('session-no-listener/')) {
      const cls = head.slice('session-no-listener'.length).replace(/^\//, '');
      return { value: '会话已取得，监听未挂上' + (cls ? `（${cls}）` : ''), tone: 'warn', detail };
    }
    if (head === 'no-session' || head.startsWith('no-session/')) {
      const rest = head.slice('no-session'.length).replace(/^\//, '');
      return { value: '未取得' + (rest ? `（${rest}）` : ''), tone: 'error', detail };
    }
    return { value: raw, tone: 'error', detail: '' };
  }
  const info = detail();
  if (info.session === true) {
    const listener = info.listener !== false;
    return { value: listener ? '已就绪' : '会话已取得，监听未挂上', tone: listener ? 'ok' : 'warn', detail: '' };
  }
  if (info.session === false) return { value: '未取得', tone: 'error', detail: '' };
  return { value: '—', tone: 'neutral', detail: '' };
}

function noticeInfo(hz) {
  const ns = String((hz && hz.notice) || '');
  if (!ns) return { value: '—', tone: 'neutral', issue: '' };
  if (ns.includes('posted=yes')) return { value: '已显示', tone: 'ok', issue: '' };
  if (ns.includes('posted=unknown')) return { value: '已请求显示（系统不回报校验）', tone: 'ok', issue: '' };
  if (ns.startsWith('disabled/') || ns.startsWith('no-nm')) return { value: 'QQ 通知权限关闭', tone: 'warn', issue: 'permission' };
  if (ns.includes('/chan=BLOCKED')) return { value: '知弦通知渠道被关闭', tone: 'warn', issue: 'channel' };
  if (ns.includes('/chan=MISSING')) return { value: '知弦通知渠道不可用', tone: 'warn', issue: 'channel' };
  if (ns === 'off') return { value: '模块已关闭', tone: 'neutral', issue: '' };
  if (ns === 'pending-context') return { value: '等待 QQ Application', tone: 'warn', issue: 'pending' };
  return { value: '未显示', tone: 'warn', issue: 'unknown' };
}

function noticeAlertText(issue) {
  if (issue === 'permission') return 'QQ 的通知权限被关闭，知弦的常驻状态通知无法显示。允许 QQ 发送通知后，通知会自动补发。';
  if (issue === 'channel') return '知弦的通知渠道被关闭或不可用。打开系统通知设置，启用「知弦服务状态」渠道即可恢复。';
  if (issue === 'pending') return '服务已经启动，正在等待 QQ 的 Application 上下文；常驻通知稍后会自动出现。';
  return '常驻状态通知当前未显示。检查 QQ 的通知权限与「知弦服务状态」渠道后，通知会自动补发。';
}

function diagnosticRows(shared = false) {
  const hz = S.health;
  const dd = S.d;
  let module = !dd ? '未知' : !dd.module ? '未安装' : dd.version || '已安装';
  if (dd && dd.updateVersion) module = `${dd.updateVersion} · 待重启手机`;
  let running = !dd ? '未知' : !dd.enabled ? '已关闭' : '未连接', notice, wake = '—', failures = '—', sessionErrors = '—';
  let noticeTone = 'neutral', wakeTone = 'neutral', failTone = 'neutral', serrTone = 'neutral';
  let online = '—', onlineTone = 'neutral', session = '—', sessionTone = 'neutral', sessionDetail = '';
  let zygisk = '—', zygiskTone = 'neutral';
  let loader = (hz && hz.loader) ? String(hz.loader) : '—', loaderTone = 'neutral';
  if (hz && hz.loader) loaderTone = String(hz.loader).startsWith('app=') ? 'ok' : String(hz.loader).startsWith('no-app') ? 'warn' : 'neutral';
  const si = stageInfo();
  let stageText = '—', stageTone = 'neutral';
  if (si.pid > 0) {
    stageText = `${si.same ? '' : `上次进程 ${si.pid} · `}${si.step || '未知阶段'}`;
    stageTone = si.same ? (hz ? 'ok' : 'warn') : 'neutral';
  } else {
    stageText = '无记录';
    stageTone = S.zygisk === 'missing' ? 'error' : 'neutral';
  }
  if (hz) {
    zygisk = '已加载（服务运行中）'; zygiskTone = 'ok';
  } else if (!S.so) {
    zygisk = '模块原生库缺失'; zygiskTone = 'error';
  } else if (S.zygisk === 'loaded') {
    zygisk = '已加载（Zygisk Next）'; zygiskTone = 'ok';
  } else if (S.zygisk === 'missing') {
    zygisk = '未加载（Zygisk Next）'; zygiskTone = 'error';
  } else if (S.zygisk) {
    zygisk = S.zygisk; zygiskTone = 'neutral';
  } else if (S.so) {
    zygisk = '状态未知（非 Zygisk Next 或未提供列表）'; zygiskTone = 'neutral';
  }
  if (hz) {
    running = hz.version || '未知';
    if (dd && !dd.updateVersion && dd.version && dd.version !== hz.version) running += ' · 重启手机后更新';
    const ni = noticeInfo(hz);
    notice = ni.value; noticeTone = ni.tone;
    const wk = String(hz.wakelock || '');
    wake = wk === 'off' ? '模块已关闭' : wk === 'pending-context' ? '等待 QQ Application'
      : wk.includes('cpu=held') && wk.includes('wifi=held') ? '自动持有（CPU · Wi-Fi）'
      : wk.includes('cpu=held') ? '自动持有（仅 CPU）' : wk.includes('wifi=held') ? '自动持有（仅 Wi-Fi）' : '未持有';
    wakeTone = wk === 'off' ? 'neutral' : (wk.includes('held') ? 'ok' : 'warn');
    const fails = Number((hz.sso && hz.sso.failures) || 0);
    const serrs = Number((hz.sso && hz.sso.session_errors) || 0);
    failures = `${fails} 次`; sessionErrors = `${serrs} 次`;
    failTone = fails > 0 ? 'warn' : 'ok';
    serrTone = serrs > 0 ? 'warn' : 'ok';
    const od = detail();
    const reason = od.reason || '';
    online = hz.online ? (REASON_LABEL[reason] || '正常') : (REASON_LABEL[reason] || '未登录');
    if (od.reason === 'listener-missing' && od.listener_error) online += ` · ${String(od.listener_error).slice(0, 80)}`;
    onlineTone = hz.online ? 'ok' : ['account-unknown', 'login-screen', 'runtime-logout'].includes(reason) ? 'warn' : 'error';
    const sinfo = sessionInfo(hz);
    session = sinfo.value; sessionTone = sinfo.tone; sessionDetail = sinfo.detail;
  }
  const g = S.guard;
  const keeper = !g ? '不可用' : `${g.mode === 'ARMED' ? '保活中' : '已暂停'} · 1 小时内重启 ${g.restarts_1h || 0} 次${g.mode === 'ARMED' && !g.running ? ' · 看守未运行' : ''}`;
  const guardTone = !g ? 'neutral' : g.mode === 'ARMED' ? (g.running ? 'ok' : 'warn') : 'neutral';
  const source = !hz ? '—' : { module: `管理页（第 ${hz.config_revision} 版）`, default: '默认值', 'module-invalid': 'config.json 无效' }[hz.config_status]
    || String(hz.config_status || '—').replace(/^file:/, '文件 ');
  const android = (hz && hz.android) ? String(hz.android) : '—';
  const moduleTone = !dd ? 'neutral' : dd.module ? (dd.updateVersion ? 'warn' : 'ok') : 'error';
  const runningTone = !dd || !dd.enabled ? 'neutral' : !hz ? 'error' : dd.updateVersion ? 'neutral'
    : (dd.version && dd.version !== hz.version) ? 'warn' : 'ok';
  const sourceTone = !hz ? 'neutral' : hz.config_status === 'module-invalid' ? 'error' : pending() ? 'warn' : 'neutral';
  const switchTone = !dd ? 'neutral' : dd.enabled ? 'ok' : 'neutral';
  // 分享时舍去宿主异常、路径和日志等不可控文本。屏幕仍保留本机排障细节。
  if (shared) {
    // running online=1、listen-error:... 等后续现场只留阶段名，不带细节。
    const stageName = si.step.split(/[:\s]/)[0];
    stageText = /^(boot|started|running|disabled|start-error|bootstrap-error|failed|config-invalid|not-listening|listen-error)$/.test(stageName)
      ? stageName : '—';
    loader = { ok: '已加载', warn: '未就绪' }[loaderTone] || '—';
    online = REASON_LABEL[detail().reason] || (hz ? hz.online ? '正常' : '未登录' : '—');
    session = { ok: '已就绪', warn: '等待监听', error: '未取得' }[sessionTone] || '—';
    sessionDetail = '';
  }
  const rows = [
    { group: '运行状态', label: '模块开关', value: !dd ? '未知' : dd.enabled ? '开启' : '已关闭', tone: switchTone },
    { group: '运行状态', label: '已安装的模块', value: module, tone: moduleTone },
    { group: '运行状态', label: '运行中的模块', value: running, tone: runningTone },
    { group: '运行状态', label: '设置来源', value: shared && hz && !['module', 'default', 'module-invalid'].includes(hz.config_status) ? '外部设置' : source, tone: sourceTone },
    { group: '运行状态', label: '启动阶段', value: stageText, tone: stageTone },
    { group: '运行状态', label: '常驻守护', value: keeper, tone: guardTone },
    { group: '连接与内核', label: 'QQ 版本', ...clientRow() },
    { group: '连接与内核', label: '内核接口', ...compatRow(hz && hz.compat, shared) },
    { group: '连接与内核', label: '在线判定', value: online, tone: onlineTone },
    { group: '连接与内核', label: '内核会话', value: session, tone: sessionTone, detail: sessionDetail || undefined },
    { group: '连接与内核', label: 'Zygisk 加载', value: zygisk, tone: zygiskTone },
    { group: '连接与内核', label: '类加载器', value: loader, tone: loaderTone },
    { group: '设备与资源', label: '系统版本', value: android, tone: (hz && hz.android) ? 'ok' : 'neutral' },
    { group: '设备与资源', label: '状态通知', value: notice, tone: noticeTone },
    { group: '设备与资源', label: '唤醒锁', value: wake, tone: wakeTone },
    { group: '设备与资源', label: '请求失败', value: failures, tone: failTone },
    { group: '设备与资源', label: '会话错误', value: sessionErrors, tone: serrTone },
  ];
  return rows;
}

function report() {
  const info = heroLine();
  const lines = ['知弦 · 诊断报告', `检查时间：${new Date().toLocaleString('zh-CN', { hour12: false })}`, `结论：${info.title}`];
  diagnosticRows(true).forEach(row => lines.push(`${row.label}：${row.value}` + (row.detail ? `（${row.detail}）` : '')));
  lines.push('报告只含版本、状态与错误计数，不含令牌、QQ 账号或消息内容。');
  return lines.join('\n');
}

function appliedInfo() {
  if (!S.d) return { text: '无法读取模块设置。', tone: 'neutral' };
  if (!S.d.module) return { text: '安装模块并重启手机后才能保存设置。', tone: 'warn' };
  if (S.configBad) return { text: '设置文件无效，保存可重建配置。', tone: 'error' };
  if (!S.health) return { text: '保存后，重启 QQ 时生效。', tone: 'neutral' };
  if (pending()) return { text: 'QQ 仍在使用旧设置，重启 QQ 后生效。', tone: 'warn' };
  return S.config ? { text: '已生效，QQ 正在使用这份配置。', tone: 'ok' }
    : { text: '正在使用默认设置。', tone: 'neutral' };
}

function view() {
  const d = S.d || {};
  const hz = d.enabled && !d.disabled && !d.removing && !S.relaunching ? S.health : null;
  const ni = noticeInfo(hz);
  const version = (hz && hz.version) || d.version;
  return {
    info: heroLine(), version: version && 'v' + version,
    installed: d.installed, module: d.module,
    running: d.enabled, restarting: S.relaunching, pending: pending(),
    stats: [hz ? hz.connections || 0 : '—',
      hz && state() === 'ready' && hz.online_since_epoch_ms > 0 ? duration(Date.now() - hz.online_since_epoch_ms) : '—',
      hz && hz.listening ? S.healthPort || port() : '—'],
    steps: chainItems(),
    notice: hz && d.enabled && !d.disabled && !d.removing && ni.issue ? noticeAlertText(ni.issue) : '',
    config: {
      port: port(), token: cfg().token || '', manual_self_messages: cfg().manual_self_messages,
      writable: !!d.module, repair: S.configBad, copyable: !!d.module && !S.configBad, applied: appliedInfo(),
    },
    guard: { available: !!S.guard, on: S.guard && S.guard.mode === 'ARMED', text: guardText() },
    rows: diagnosticRows(), log: !hz && S.kernelLog ? S.kernelLog.split('\n').slice(-16).join('\n') : '',
  };
}

const ui = dashboard({
  name: '知弦', host: 'QQ', labels: ['QQ 账号', '本机服务', 'Satori 客户端'],
  defaultPort: DEFAULT_PORT, options: SWITCHES, optional: true, tokenHelp: '最多 128 位可见 ASCII 字符，留空则无需令牌',
  tokenError(token) {
    if (token.length > 128) return `最多 128 位，当前 ${token.length} 位`;
    return /^[\x21-\x7e]*$/.test(token) ? '' : '请使用英文字母、数字或半角符号，不能含空格';
  },
  async persist(draft) {
    const next = { ...cfg(), ...draft, revision: revision() + 1 };
    for (const key of ['enabled', 'status_notification', 'wake_lock_control', 'wake_lock_auto', 'wifi_sustain',
      'request_battery_exemption']) delete next[key];
    const result = await ctl('write-config', toB64(JSON.stringify(next, null, 2)));
    if (result.ok && result.kv.ok === '1') { S.config = next; S.configBad = false; }
    return result;
  },
  open: openQQ, notify: openNotifySettings, stop: stopQQ, restart: relaunch,
  enable: setEnabled, guard: setGuard, probe: () => ctl('probe'), read: readProbe, view, report,
  ready: () => state() === 'ready' && !pending(),
});

})();
