// 知弦管理页：先回答「好了没有、卡在哪、下一步做什么」，再给连接地址、设置、开关、守护、更新与诊断。
// 在线判定不把「端口在监听」偷换成「已经在线」：拿不到实时数据时只说未连接，不用上一次的结论。
import {
  ctl, fromB64, toB64, parseJson, h, icon, setText, section, note, group, item, switchItem, button, iconButton,
  barButton, hero as makeHero, stepper, dataList, snack, confirmDialog, copy, topBar, poll, duration, updates,
} from './kit.js';

const DEFAULT_PORT = 3001;
/** 本模块点名的 QQ 内核接口面构建号；桥接未就绪时用来提示「可能随 QQ 更新变化」。 */
const SUPPORTED_QQ_CODE = 17430;
/** 管理页能改的开关：键、标题、说明。其余键（高级选项）保存时原样保留。 */
const SWITCHES = [
  ['manual_self_messages', '投递手机上手动发的消息', '你在 QQ 里亲手发的消息也作为事件投递，作者为独立身份 qq-client:账号，方便测试机器人。'],
];

// ---------------------------------------------------------------- 一次检查

const S = { checked: false, bridge: true, d: null, config: null, configBad: false, health: null, healthPort: 0, guard: null,
  relaunching: false, zygisk: '', so: true, kernelLog: '', stage: '' };

function readProbe(r) {
  const p = r.kv;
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
  S.configBad = text != null && !S.config;
  S.health = parseJson(fromB64(p.health));
  S.healthPort = Number(p.health_port) || 0;
  S.guard = parseJson(fromB64(p.guard));
  S.zygisk = p.zygisk || '';
  S.so = p.so !== '0';
  S.kernelLog = fromB64(p.kernel_log) || '';
  S.stage = fromB64(p.stage) || '';
  return p;
}

const cfg = () => S.config || {};
const port = () => (Number.isInteger(cfg().port) ? cfg().port : DEFAULT_PORT);
const revision = () => Number(cfg().revision) || 0;
const detail = () => S.health?.online_detail || {};
const qqCode = () => Number(S.health?.qq_version_code || S.d?.qqCode) || 0;
const qqMismatch = () => qqCode() > 0 && qqCode() !== SUPPORTED_QQ_CODE;

function stageInfo() {
  const text = S.stage || '';
  const pid = Number((/pid=(\d+)/.exec(text) || [])[1]) || 0;
  const step = ((/step=([^\n]+)/.exec(text) || [])[1] || '').trim();
  return { pid, step, same: pid > 0 && pid === S.d?.pid };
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
    const si = stageInfo();
    if (si.same) {
      if (si.step === 'disabled') return 'disabled';
      if (si.step === 'config-invalid') return 'config-bad';
      if (/^(failed|bootstrap-error|start-error):/.test(si.step)) return 'start-failed';
    }
    if (S.zygisk === 'missing' || !si.same) return 'not-injected';
    return d.installed ? (d.pid ? (d.frozen ? 'frozen' : 'unreachable') : 'stopped') : 'no-qq';
  }
  if (hz.config_status === 'module-invalid') return 'config-bad';
  if (!hz.listening) return 'not-listening';
  if (!hz.online) {
    const reason = detail().reason || '';
    if (['session-missing', 'msg-service-missing', 'listener-missing'].includes(reason)) return 'bridge-wait';
    if (reason === 'account-unknown') return 'identifying';
    if (!reason && hz.session && !String(hz.session).startsWith('ready')) return 'bridge-wait';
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
  refresh();
  return r;
}

const openQQ = () => act(['open'], '没能打开 QQ');
const openNotifySettings = () => act(['notify-settings'], '没能打开通知设置');

async function relaunch() {
  S.relaunching = true;
  render();
  await act(['relaunch'], '没能重新启动 QQ');
  setTimeout(() => { S.relaunching = false; refresh(); }, 4000);
}

const setEnabled = (on) => act(['set-enabled', on ? '1' : '0'], '没能写入模块开关', on ? '模块已开启' : '模块已关闭');
const setGuard = (on) => act(['guard', on ? 'start' : 'stop'], '看守没有响应', on ? '常驻守护已开启' : '常驻守护已暂停');

async function stopQQ() {
  if (await confirmDialog({ title: '停止保活并关闭 QQ？', body: '看守转为暂停，QQ 被强行停止；之后不会自动拉起，直到重新开启守护。', ok: '关闭 QQ', danger: true })) {
    act(['guard', 'kill'], '看守没有响应', 'QQ 已关闭，守护已暂停');
  }
}

const copyYaml = () => copy(`plugins:
  server:
    port: 5140
    selfUrl: 'http://127.0.0.1:5140'
  assets-local: {}
  adapter-satori:
    endpoint: 'http://127.0.0.1:${port()}'
    token: '${cfg().token || ''}'`, 'Koishi 接入配置');

// ---------------------------------------------------------------- 结论

const copyDiagAction = { label: '复制诊断', icon: 'copy', kind: 'tonal', run: () => copy(report(), '诊断报告') };

function bridgeDetail(reason) {
  const hz = S.health || {};
  const version = `${hz.qq_version || S.d?.qqVersion || '未知'}${hz.qq_version_code || S.d?.qqCode ? `（${hz.qq_version_code || S.d?.qqCode}）` : ''}`;
  if (reason === 'msg-service-missing') {
    return 'QQ 内核会话已经拿到，但消息服务还没有返回。通常是在 QQ 启动过程中，稍等片刻或重新启动 QQ 即可。';
  }
  if (reason === 'listener-missing') {
    const err = detail().listener_error ? `现场：${String(detail().listener_error).slice(0, 120)}。` : '';
    return `QQ 内核会话已经拿到，但消息监听还没有挂上。${err}重新启动 QQ 通常可以恢复；若反复出现，请复制诊断报告反馈。`;
  }
  if (qqMismatch()) {
    return `知弦已注入并监听端口，但还没拿到 QQ ${version} 的 NT 会话。当前模块按 QQ 9.5.0（17430）适配，QQ 更新后内核入口可能变化；请先重新启动 QQ，仍无恢复就复制诊断报告反馈。`;
  }
  return `知弦已注入并监听端口，但还没拿到 QQ ${version} 的 NT 会话。重新启动 QQ 通常可以恢复；若 QQ 刚升级，可能需要等待模块适配。`;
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
            ? `Zygisk 已预载知弦，但当前 QQ 进程（${S.d?.pid || '?'}）里没有模块启动记录，上一次记录来自进程 ${si.pid}（${si.step || '未知阶段'}）。请重新启动 QQ；若仍无效，重启手机后再试。`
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
      detail: '模块目录里的 config.json 读不出来，服务保持关闭。在下面的设置里重新保存一次，再重新启动 QQ。',
      actions: [{ label: '前往设置', run: () => jumpTo('connection'), icon: 'settings' }, restart],
    };
    case 'not-listening': return { tone: 'warning', title: '服务端口未就绪', detail: `模块已经加载，但本机端口 ${S.healthPort || port()} 还没有就绪。重新启动 QQ 通常可以恢复。`, actions: [restart, copyDiagAction] };
    case 'bridge-wait': return {
      tone: 'error', title: '内核通道未就绪',
      detail: bridgeDetail(detail().reason || 'session-missing'),
      actions: [restart, copyDiagAction],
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
      const clients = hz?.connections || 0;
      return {
        tone: 'success', title: '连接就绪',
        detail: clients ? `${clients} 个 Satori 客户端已接入。` : 'QQ 与本机服务都已就绪，正在等待 Satori 客户端接入。',
      };
    }
  }
}

function chainItems() {
  const hz = S.health;
  const st = state();
  const od = detail();
  if (!hz || ['disabled', 'checking', 'no-module', 'module-pending', 'module-off', 'no-root', 'probe-failed', 'relaunching', 'config-bad', 'not-injected', 'module-broken', 'start-failed', 'unreachable', 'stopped', 'frozen'].includes(st)) {
    const off = st === 'disabled' || st === 'module-off';
    const bad = st === 'not-injected' || st === 'module-broken' || st === 'start-failed' || st === 'config-bad';
    const values = off ? ['—', '模块未运行', '—']
      : bad ? ['—', '未启动', '—']
      : st === 'checking' || st === 'relaunching' ? ['检查中', '检查中', '检查中']
      : st === 'stopped' || st === 'frozen' ? ['—', '随 QQ 启动', '—']
      : ['未知', '未连接', '未知'];
    const tones = ['info', off || bad ? 'wait' : st === 'unreachable' ? 'fail' : 'info', 'info'];
    return ['QQ 账号', '本机服务', 'Satori 客户端'].map((title, i) => ({ tone: tones[i], title, sub: values[i] }));
  }
  const p = S.healthPort || port();
  const clients = Number(hz.connections) || 0;
  let account;
  if (hz.online) account = { tone: 'ok', sub: `已登录${hz.self_id ? `（${hz.self_id}）` : ''}` };
  else if (od.reason === 'login-screen') account = { tone: 'wait', sub: '停在登录页' };
  else if (od.reason === 'runtime-logout') account = { tone: 'wait', sub: '已退出登录' };
  else if (od.reason === 'account-unknown') account = { tone: 'wait', sub: '正在识别账号' };
  else if (['session-missing', 'msg-service-missing', 'listener-missing'].includes(od.reason)) {
    account = { tone: 'info', sub: hz.self_id ? `已识别（${hz.self_id}）` : '等待内核就绪' };
  } else if (hz.self_id) account = { tone: 'info', sub: `已识别（${hz.self_id}）` };
  else account = { tone: 'info', sub: '等待 QQ 登录' };
  return [
    { ...account, title: 'QQ 账号' },
    { tone: hz.listening ? 'ok' : 'fail', title: '本机服务',
      sub: hz.listening ? `端口 ${p} · v${hz.version || '?'}` : `端口 ${p} 未就绪` },
    { tone: clients ? 'ok' : hz.listening ? 'wait' : 'info', title: 'Satori 客户端',
      sub: clients ? `${clients} 个已接入` : hz.listening ? '等待接入' : '未知' },
  ];
}

function guardText() {
  const g = S.guard;
  if (!g) return S.d ? '不可用：没有找到 qqguard' : '正在读取守护状态…';
  if (g.mode !== 'ARMED') return '已暂停，QQ 退出后不会被自动拉起';
  return `保活中${g.running ? '' : '，但看守进程未运行'}${g.qq_frozen ? '；QQ 当前被系统冻结' : ''}`;
}

const REASON_LABEL = {
  ready: '正常（ready）',
  'ready-nt': '正常（ready-nt 交叉核对）',
  'session-missing': '内核会话未取得（session-missing）',
  'msg-service-missing': '消息服务未返回（msg-service-missing）',
  'listener-missing': '消息监听未挂上（listener-missing）',
  'login-screen': 'QQ 停在登录页（login-screen）',
  'account-unknown': '账号尚未识别（account-unknown）',
  'runtime-logout': 'QQ 已退出登录（runtime-logout）',
  initial: '等待首次检测（initial）',
};

function sessionValue(hz) {
  const s = String(hz?.session || '');
  if (!s) return '—';
  if (s.startsWith('ready/')) return `已就绪（${s.slice(6)}）`;
  if (s.startsWith('session-no-listener')) {
    const rest = s.slice('session-no-listener'.length).replace(/^[/ ]/, '');
    return `会话已取得，监听未挂上${rest ? `（${rest}）` : ''}`;
  }
  if (s.startsWith('no-session')) return `未取得 ${s.replace(/^no-session\s*/, '')}`;
  return s;
}

function noticeInfo(hz) {
  const ns = String(hz?.notice || '');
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

function diagnosticRows() {
  const hz = S.health;
  const dd = S.d;
  let module = !dd ? '未知' : !dd.module ? '未安装' : dd.version || '已安装';
  if (dd?.updateVersion) module += `（${dd.updateVersion} 待重启手机）`;
  let running = '未连接', compat = '—', notice, wake = '—', failures = '—', sessionErrors = '—';
  let compatTone = 'neutral', noticeTone = 'neutral', wakeTone = 'neutral', failTone = 'neutral', serrTone = 'neutral';
  let online = '—', onlineTone = 'neutral', session = '—', sessionTone = 'neutral';
  let zygisk = '—', zygiskTone = 'neutral';
  let loader = hz?.loader ? String(hz.loader) : '—', loaderTone = 'neutral';
  if (hz?.loader) loaderTone = String(hz.loader).startsWith('app=') ? 'ok' : String(hz.loader).startsWith('no-app') ? 'warn' : 'neutral';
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
    if (dd?.version && dd.version !== hz.version) running += '（与已安装的模块不同，重启手机后更新）';
    const c = hz.compat;
    if (!c) { compat = '待检查'; compatTone = 'neutral'; }
    else if (c.error) { compat = `自检异常：${String(c.error).slice(0, 120)}`; compatTone = 'error'; }
    else if (typeof c.passed !== 'number' || typeof c.total !== 'number') { compat = '自检结果不完整'; compatTone = 'warn'; }
    else { compat = `${c.passed} / ${c.total}${c.passed >= c.total ? '，全部可用' : `，缺 ${c.total - c.passed} 项`}`; compatTone = c.passed >= c.total ? 'ok' : 'warn'; }
    const ni = noticeInfo(hz);
    notice = ni.value; noticeTone = ni.tone;
    const wk = String(hz.wakelock || '');
    wake = wk === 'off' ? '模块已关闭' : wk === 'pending-context' ? '等待 QQ Application'
      : wk.includes('cpu=held') && wk.includes('wifi=held') ? '自动持有（CPU · Wi-Fi）'
      : wk.includes('cpu=held') ? '自动持有（仅 CPU）' : wk.includes('wifi=held') ? '自动持有（仅 Wi-Fi）' : '未持有';
    wakeTone = wk === 'off' ? 'neutral' : (wk.includes('held') ? 'ok' : 'warn');
    const fails = Number(hz.sso?.failures || 0);
    const serrs = Number(hz.sso?.session_errors || 0);
    failures = `${fails} 次`; sessionErrors = `${serrs} 次`;
    failTone = fails > 0 ? 'warn' : 'ok';
    serrTone = serrs > 0 ? 'warn' : 'ok';
    const od = detail();
    const reason = od.reason || '';
    online = hz.online ? (REASON_LABEL[reason] || '正常') : (REASON_LABEL[reason] || '未登录');
    if (od.reason === 'listener-missing' && od.listener_error) online += ` · ${String(od.listener_error).slice(0, 80)}`;
    onlineTone = hz.online ? 'ok' : ['account-unknown', 'login-screen', 'runtime-logout'].includes(reason) ? 'warn' : 'error';
    session = sessionValue(hz);
    sessionTone = session.startsWith('已就绪') ? 'ok' : session.startsWith('会话已取得') ? 'warn' : session === '—' ? 'neutral' : 'error';
  }
  const g = S.guard;
  const keeper = !g ? '不可用' : `${g.mode === 'ARMED' ? '保活中' : '已暂停'} · 1 小时内重启 ${g.restarts_1h || 0} 次${g.mode === 'ARMED' && !g.running ? ' · 看守未运行' : ''}`;
  const guardTone = !g ? 'neutral' : g.mode === 'ARMED' ? (g.running ? 'ok' : 'warn') : 'neutral';
  const source = !hz ? '—' : { module: `管理页（第 ${hz.config_revision} 版）`, default: '默认值', 'module-invalid': 'config.json 无效' }[hz.config_status]
    || String(hz.config_status || '—').replace(/^file:/, '文件 ');
  const version = dd?.qqVersion || hz?.qq_version;
  const build = dd?.qqCode || hz?.qq_version_code;
  const client = version ? `${version}${build ? `（${build}）` : ''}` : (dd?.installed ? '已安装' : '未安装');
  const versionTone = qqMismatch() ? 'warn' : version ? 'ok' : 'neutral';
  const android = hz?.android ? String(hz.android) : '—';
  const moduleTone = !dd ? 'neutral' : dd.module ? (dd.updateVersion ? 'warn' : 'ok') : 'error';
  const runningTone = !hz ? 'error' : (dd?.version && dd.version !== hz.version) ? 'warn' : 'ok';
  const sourceTone = !hz ? 'neutral' : hz.config_status === 'module-invalid' ? 'error' : pending() ? 'warn' : 'neutral';
  const switchTone = !dd ? 'neutral' : dd.enabled ? 'ok' : 'neutral';
  const rows = [
    { label: '模块开关', value: !dd ? '未知' : dd.enabled ? '开启' : '已关闭', tone: switchTone },
    { label: '已安装的模块', value: module, tone: moduleTone },
    { label: '运行中的模块', value: running, tone: runningTone },
    { label: 'QQ 版本', value: client, tone: versionTone },
    { label: '系统版本', value: android, tone: hz?.android ? 'ok' : 'neutral' },
    { label: '在线判定', value: online, tone: onlineTone },
    { label: '内核会话', value: session, tone: sessionTone },
    { label: '启动阶段', value: stageText, tone: stageTone },
    { label: 'Zygisk 加载', value: zygisk, tone: zygiskTone },
    { label: '类加载器', value: loader, tone: loaderTone },
    { label: '内核接口', value: compat, tone: compatTone },
    { label: '设置来源', value: source, tone: sourceTone },
    { label: '状态通知', value: notice, tone: noticeTone },
    { label: '唤醒锁', value: wake, tone: wakeTone },
    { label: '请求失败', value: failures, tone: failTone },
    { label: '会话错误', value: sessionErrors, tone: serrTone },
    { label: '常驻守护', value: keeper, tone: guardTone },
  ];
  return rows;
}

function report() {
  const info = heroLine();
  const lines = ['知弦 · 诊断报告', `检查时间：${new Date().toLocaleString('zh-CN', { hour12: false })}`, `结论：${info.title}`];
  diagnosticRows().forEach((row) => lines.push(`${row.label}：${row.value}`));
  if (S.kernelLog && !S.health) {
    lines.push('最近模块日志：');
    lines.push(S.kernelLog.split('\n').slice(-16).join('\n'));
  }
  lines.push('报告只含版本、状态与错误计数，不含令牌、QQ 账号或消息内容。');
  return lines.join('\n');
}

// ---------------------------------------------------------------- 页面

const refreshBtn = iconButton('refresh', '刷新状态', () => refresh());
const pillText = h('span', { class: 'txt', text: '检查中' });
const statusPill = h('span', { class: 'status-pill neutral', 'aria-live': 'polite' }, h('span', { class: 'dot' }), pillText);

function jumpTo(id) {
  const target = document.getElementById(id);
  if (!target) return;
  target.focus({ preventScroll: true });
  target.scrollIntoView({ block: 'start', behavior: matchMedia('(prefers-reduced-motion: reduce)').matches ? 'auto' : 'smooth' });
}

const heroCard = makeHero('本机服务', {
  stats: [{ label: '客户端' }, { label: '连续在线' }, { label: '监听端口' }, { label: '当前账号' }],
});
const chain = stepper(['QQ 账号', '本机服务', 'Satori 客户端']);

const endpoint = item({ icon: 'open', title: `http://127.0.0.1:${DEFAULT_PORT}`, sub: 'Satori 地址 · 只供本机客户端使用',
  trailing: iconButton('copy', '复制连接地址', () => copy(`http://127.0.0.1:${port()}`, '连接地址')) });
const tokenRow = item({ icon: 'key', title: '令牌', sub: '读取中',
  trailing: iconButton('copy', '复制令牌', () => (cfg().token ? copy(cfg().token, '令牌') : snack('没有设置令牌'))) });
const copyYamlBtn = button('复制 Koishi 接入配置', 'tonal', copyYaml, 'copy');

const noticeTitle = h('b', { text: '常驻通知未显示' });
const noticeBody = h('p');
const noticeAlert = h('section', { class: 'alert-card', hidden: true, 'aria-live': 'polite' },
  h('span', { class: 'alert-glyph' }, icon('warning')),
  h('div', { class: 'alert-text' }, noticeTitle, noticeBody),
  button('通知设置', 'tonal', openNotifySettings, 'settings'));

const portField = h('input', { inputmode: 'numeric', autocomplete: 'off', placeholder: String(DEFAULT_PORT) });
const tokenField = h('input', { type: 'password', autocomplete: 'off', spellcheck: 'false', class: 'mono', placeholder: '留空则不校验' });
const portHint = h('span', { class: 'hint', text: '1024–65535。改了端口，客户端里的地址也要一起改。' });
const tokenHint = h('span', { class: 'hint', text: '最多 128 个无空格的英文字母、数字或符号；留空则客户端无需令牌。' });
const eye = iconButton('eye', '显示令牌', () => {
  const show = tokenField.type === 'password';
  tokenField.type = show ? 'text' : 'password';
  eye.replaceChildren(icon(show ? 'eyeOff' : 'eye'));
});
const toggles = SWITCHES.map(([key, title, sub]) => {
  const row = switchItem({ title, sub, onChange: () => validate() });
  row.key = key;
  row.input = row.el.querySelector('input');
  return row;
});
const saveBtn = button('保存', 'filled', save, 'check');
const appliedText = h('p', { class: 'applied neutral', role: 'status' });

const moduleSwitch = switchItem({ icon: 'power', title: '模块开关', onChange: setEnabled });
const guardSwitch = switchItem({ icon: 'shield', title: '保持 QQ 在线', onChange: setGuard });
const openRow = item({ icon: 'open', title: '打开 QQ', sub: '服务随 QQ 主进程运行', onClick: openQQ });
const relaunchRow = item({ icon: 'restart', title: '重新启动 QQ', sub: '应用新设置；客户端会短暂断开', onClick: relaunch });
const killRow = item({ icon: 'power', title: '停止保活并关闭 QQ', sub: '之后不会自动拉起，直到重新开启守护', onClick: stopQQ, danger: true });
const DIAG = ['模块开关', '已安装的模块', '运行中的模块', 'QQ 版本', '系统版本', '在线判定', '内核会话', '启动阶段', 'Zygisk 加载', '类加载器',
  '内核接口', '设置来源', '状态通知', '唤醒锁', '请求失败', '会话错误', '常驻守护'].map((label) => ({ label }));
const diag = dataList(DIAG);
const kernelLog = h('pre', { class: 'diag-log', hidden: true, 'aria-label': '最近模块日志' });
const up = updates('知弦', () => refresh());

/** 表单最近一次从文件载入的值；与它不同即为草稿，草稿期间轮询不覆盖输入。 */
let formBase = null;
const formValue = () => JSON.stringify([portField.value, tokenField.value, toggles.map((t) => t.input.checked)]);

const bannerStack = h('div', { class: 'banner-stack', hidden: true }, up.cards);

document.body.append(
  topBar('知弦', 'QQ · Satori v1', statusPill, [
    barButton('settings', '连接设置', () => jumpTo('connection')),
    barButton('update', '检查更新', () => jumpTo('updates')),
    refreshBtn,
  ]),
  h('main', {},
    bannerStack,
    heroCard.el,
    noticeAlert,
    h('div', { class: 'columns' },
      h('div', { class: 'col' },
        section('连接链路'), chain.el,
        section('连接'), group(endpoint, tokenRow), h('div', { class: 'row compact' }, copyYamlBtn),
        section('连接设置', 'connection'),
        h('div', { class: 'form card-surface' },
          h('div', { class: 'field-row' },
            h('div', { class: 'field-wrap' },
              h('label', { class: 'field' }, portField, h('span', { text: '本机端口' })), portHint),
            h('div', { class: 'field-wrap' },
              h('label', { class: 'field' }, tokenField, h('span', { text: '连接令牌' }), eye), tokenHint)),
          appliedText,
          h('div', { class: 'row' }, saveBtn, button('重新启动 QQ', 'tonal', relaunch, 'restart'))),
        section('运行偏好'), group(...toggles),
        note('常驻通知与唤醒锁由服务自动管理：模块开启时自动发布状态通知、自动持有 CPU 与 Wi-Fi 锁；关闭模块时一起撤销，不需要在通知里点按。')),
      h('div', { class: 'col' },
        section('模块'), group(moduleSwitch),
        section('常驻守护'), group(guardSwitch, openRow, relaunchRow, killRow),
        note('看守 qqguard 在 root 侧运行：QQ 被冻结时解冻、异常退出时按预算拉起。KernelSU 模块列表里知弦的「操作」按钮同样切换它。'),
        section('更新', 'updates'), up.list,
        note('优先使用阿里云，失败时切换到 GitHub。安装前核对 SHA-256，重启手机后生效。'))),
    section('诊断'), diag.el, kernelLog,
    h('div', { class: 'row' }, button('复制报告', 'tonal', () => copy(report(), '诊断报告'), 'copy')),
    note('报告只含版本、状态与错误计数，不含令牌、QQ 账号或消息内容。'),
    h('p', { class: 'note footer', text: '关闭这个页面不影响服务：服务随 QQ 一起工作。' }),
  ),
);

portField.addEventListener('input', validate);
tokenField.addEventListener('input', validate);

function validate() {
  const p = portField.value.trim();
  const portOk = /^\d+$/.test(p) && +p >= 1024 && +p <= 65535;
  const t = tokenField.value;
  const tokenOk = t.length <= 128 && /^[\x21-\x7e]*$/.test(t);
  portField.parentElement.classList.toggle('invalid', !portOk);
  tokenField.parentElement.classList.toggle('invalid', !tokenOk);
  portHint.className = `hint${portOk ? '' : ' error'}`;
  tokenHint.className = `hint${tokenOk ? '' : ' error'}`;
  saveBtn.disabled = !(portOk && tokenOk) || !S.d?.module || (!!S.config && formValue() === formBase);
  return portOk && tokenOk;
}

async function save() {
  if (!validate()) return;
  saveBtn.disabled = true;
  // 只改管理页负责的键；高级选项（host、限速、转发模式…）原样保留。
  const next = { ...(S.config || {}), port: +portField.value.trim(), token: tokenField.value, revision: revision() + 1 };
  for (const t of toggles) next[t.key] = t.input.checked;
  delete next.enabled; // 主开关只认 QQ 数据目录里的开关文件
  // 这几个键已由自动策略取代，保存时顺手从旧设置里清掉。
  for (const k of ['status_notification', 'wake_lock_control', 'wake_lock_auto', 'wifi_sustain',
    'request_battery_exemption']) delete next[k];
  const r = await ctl('write-config', toB64(JSON.stringify(next, null, 2)));
  if (r.kv.ok === '1') {
    S.config = next;
    portField.value = String(next.port);
    formBase = formValue();
    snack('已保存。重新启动 QQ 后生效');
  } else {
    snack(r.kv.error || '保存失败');
  }
  refresh();
}

function appliedInfo() {
  if (!S.d) return { text: '', tone: 'neutral' };
  if (!S.d.module) return { text: '安装模块并重启手机后才能保存设置。', tone: 'warn' };
  if (S.configBad) return { text: '设置文件无效：保存一次即可用上面的设置重写它。', tone: 'error' };
  if (!S.health) return { text: '设置在 QQ 启动时读取；保存后重新启动 QQ 生效。', tone: 'neutral' };
  if (pending()) return { text: '已保存，重新启动 QQ 后生效：QQ 仍在使用旧设置，客户端会短暂断开。', tone: 'warn' };
  return S.config
    ? { text: '设置已生效：QQ 正在使用最近一次保存的设置。', tone: 'ok' }
    : { text: '正在使用默认设置；保存一次后由这里管理。', tone: 'neutral' };
}

function setPill(tone, text) {
  statusPill.className = `status-pill ${tone}`;
  setText(pillText, text);
}

function render() {
  const info = heroLine();
  heroCard.set(info);
  const hz = S.health;
  const st = state();
  const ready = st === 'ready';
  setPill(info.tone, info.title);
  heroCard.setStat(0, hz ? String(hz.connections || 0) : '—');
  heroCard.setStat(1, ready && hz.online_since_epoch_ms > 0 ? duration(Date.now() - hz.online_since_epoch_ms) : '—');
  heroCard.setStat(2, hz ? String(S.healthPort || port()) : String(port()));
  heroCard.setStat(3, hz?.online && hz?.self_id ? String(hz.self_id) : '—');
  chain.set(chainItems());

  endpoint.title(`http://127.0.0.1:${port()}`);
  tokenRow.sub(cfg().token ? '已设置，客户端须填写相同令牌' : '未设置，客户端无需令牌');

  const dd = S.d;
  const off = !dd || !dd.module;
  const ni = noticeInfo(hz);
  const showNotice = !!hz && !!dd?.enabled && !dd.disabled && !dd.removing && !!ni.issue;
  noticeAlert.hidden = !showNotice;
  if (showNotice) setText(noticeBody, noticeAlertText(ni.issue));

  bannerStack.hidden = up.cards.every((card) => card.hidden);

  const focused = [portField, tokenField].includes(document.activeElement);
  if ((formBase === null || formValue() === formBase) && !focused && S.d) {
    // 没有设置文件时，表单显示服务实际在用的值（或默认值）。
    const c = S.config || {};
    portField.value = String(port());
    tokenField.value = c.token || '';
    toggles.forEach((t) => { t.input.checked = c[t.key] !== false; });
    formBase = formValue();
  }
  validate();
  const applied = appliedInfo();
  setText(appliedText, applied.text);
  appliedText.className = `applied ${applied.tone}`;

  moduleSwitch.checked(dd?.enabled ?? true).disabled(off)
    .sub(!dd ? '读取中' : dd.enabled ? '开启：服务、通知与保活都在运行' : '已关闭：端口、通知与保活都已停下');
  const g = S.guard;
  guardSwitch.checked(g?.mode === 'ARMED').disabled(off || !g || !dd.enabled).sub(guardText());
  openRow.disabled(!dd?.installed);
  relaunchRow.disabled(!dd?.installed || !dd.enabled || S.relaunching);
  killRow.disabled(!g || !dd?.installed);
  const rows = diagnosticRows();
  diag.set(rows.map((row) => row.value), rows.map((row) => row.tone));
  const logText = !hz && S.kernelLog ? S.kernelLog.split('\n').slice(-16).join('\n') : '';
  kernelLog.hidden = !logText;
  if (logText) setText(kernelLog, logText);
}

async function probe() {
  refreshBtn.classList.add('spin');
  const r = await ctl('probe');
  const p = readProbe(r);
  refreshBtn.classList.remove('spin');
  up.sync(p);
  render();
}

const refresh = poll(probe, 4000);
render();
refresh();
