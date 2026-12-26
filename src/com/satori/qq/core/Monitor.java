package com.satori.qq.core;

import android.content.Context;
import android.content.ContextWrapper;
import android.os.Build;
import com.satori.qq.Cfg;
import com.satori.qq.L;
import com.satori.qq.Paths;
import com.satori.qq.Stage;
import com.satori.qq.net.HttpServer;
import com.satori.qq.packet.PacketSvc;
import com.satori.qq.qq.Compat;
import com.satori.qq.qq.EnvProbe;
import com.satori.qq.qq.Keepalive;
import com.satori.qq.qq.QQClient;
import com.satori.qq.qq.WakeLockCtl;
import com.satori.qq.xp.Xp;
import java.io.FileInputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 服务的生命与健康：每秒一拍的状态循环（在线状态、心跳、换号、常驻通知与唤醒锁），
 * 以及 {@code /healthz}、{@code internal/status}、{@code internal/version} 报出去的诊断。
 */
final class Monitor {
    /** 静态自检不快，但也不必每次探针都跑；换了个 QQ 版本或过了 10 分钟就重算。 */
    private static final long COMPAT_TTL_MS = 10 * 60 * 1000L;

    private final Cfg cfg;
    private final QQClient qq;
    private final Identity identity;
    private final Events events;
    private final OutboundGate gate;
    private final Inbound inbound;
    private final MsgStore store;
    private final Resources resources;
    private final Runnable clearAccountState;
    private volatile HttpServer server;
    private volatile StatusNotice notice;
    /** 自动持有的 CPU / Wi-Fi 唤醒锁；Monitor 是它唯一的申请者。 */
    private volatile WakeLockCtl wakeLock;
    /** True while the master switch is on and the listener/status loop are supposed to run. */
    private volatile boolean serving;
    /** Bumped on every on/off transition so a loop from the previous generation exits. */
    private volatile long generation;
    private volatile boolean watching;

    private final QqUpgrade upgrade = new QqUpgrade();
    private volatile JSONObject compatCache;
    private volatile long compatCacheMs;
    private volatile long compatCacheEpoch = -1;

    /** READY 里报出去的账号。换了号就要通知并回收客户端——旧 id 在新账号下会被判成别的登录。 */
    private long advertisedUin;
    private long pendingUin;
    private int pendingUinTicks;

    private volatile long lastNameGuardMs;
    private volatile String nameGuard = "idle";
    private final long bootAtMs = System.currentTimeMillis();
    private String stageWritten = "";

    Monitor(Cfg cfg, QQClient qq, Identity identity, Events events, OutboundGate gate, Inbound inbound,
            MsgStore store, Resources resources, Runnable clearAccountState) {
        this.resources = resources;
        this.cfg = cfg;
        this.qq = qq;
        this.identity = identity;
        this.events = events;
        this.gate = gate;
        this.inbound = inbound;
        this.store = store;
        this.clearAccountState = clearAccountState;
    }

    /** 等 QQ 的 Application 建好、拿到 Context，再拉起 HTTP 端口与状态循环。 */
    void start(HttpServer httpServer) {
        server = httpServer;
        Thread bootstrap = Workers.daemon(Workers.BOOTSTRAP, () -> {
            try {
                // QQ hooks are installed immediately by Main. Only the listener waits for a Context.
                Context context = qq.appContext();
                for (int retry = 0; !contextReady(context) && retry < 200; retry++) {
                    try {
                        Thread.sleep(50);
                    } catch (InterruptedException stopped) {
                        return;
                    }
                    context = qq.appContext();
                }
                if (contextReady(context)) cfg.enabled = readEnabled(context, cfg.enabled);
                if (cfg.enabled) startServing(); else enterStandby();
            } catch (Throwable t) {
                L.e("monitor bootstrap", t);
                stage("bootstrap-error:" + t.getClass().getSimpleName());
                // A context/notification hiccup must never leave the listener down.
                try {
                    if (!serving && cfg.enabled) startServing();
                } catch (Throwable again) {
                    L.e("monitor bootstrap fallback", again);
                }
            }
            watchSwitch();
        });
        bootstrap.start();
    }

    /**
     * 主开关：关掉时不监听端口、不发常驻通知、不持唤醒锁、不重启 QQ 的核心服务；打开时逐项恢复。
     * 开关值由模块管理页（ctl.sh set-enabled）写进 QQ 数据目录的 files/.svc/enabled，这里每秒多读一次，
     * 所以拨动后一两秒内生效，不用重启 QQ。
     */
    private synchronized void startServing() {
        if (serving) return;
        // 管理页写坏的配置不能让服务带着默认值（无令牌）跑起来：保持关闭，等配置修好、重启 QQ。
        if ("module-invalid".equals(cfg.source)) {
            L.w("module config invalid; staying off");
            stage("config-invalid");
            return;
        }
        serving = true;
        final long gen = ++generation;
        try {
            Keepalive.setEnabled(true);
            // 先拿锁再开端口：客户端可能在第一拍状态循环之前就发来请求。
            try {
                WakeLockCtl wake = wakeLock();
                if (wake != null) wake.hold(true);
            } catch (Throwable t) {
                L.e("wake lock init", t);
            }
            HttpServer s = server;
            if (s != null) s.start();
            Workers.start(Workers.STATUS_MONITOR, () -> loop(gen));
        } catch (Throwable t) {
            serving = false;
            L.e("start serving", t);
            stage("start-error:" + t.getClass().getSimpleName());
        }
    }

    private synchronized void enterStandby() {
        serving = false;
        ++generation;
        HttpServer s = server;
        if (s != null) s.stop();
        Keepalive.setEnabled(false);
        StatusNotice n = notice;
        if (n != null) n.cancel();
        WakeLockCtl w = wakeLock;
        if (w != null) w.off();
        try {
            qq.sustainKernel(false);
        } catch (Throwable ignore) {
            // A wedged kernel call must not keep the switch from turning the rest off.
        }
        releaseKernelForeground();
        stage("disabled");
        L.i("master switch off: listener, notice, wake lock and keepalive stopped");
    }

    /**
     * QQ's kernel-foreground lease is ref-counted by in-flight sends: the first call may defer the
     * release. Retry briefly in the background so turning the switch off really restores the
     * background state, without waiting for a monitor tick that no longer exists.
     */
    private void releaseKernelForeground() {
        Workers.start(Workers.FOREGROUND_RELEASE, () -> {
            for (int attempt = 0; attempt < 60; attempt++) {
                try {
                    qq.sustainKernel(false);
                } catch (Throwable ignore) {
                    // keep trying; the next pass may succeed
                }
                if ("idle".equals(qq.kernelForegroundDiag())) return;
                try {
                    Thread.sleep(1000L);
                } catch (InterruptedException stop) {
                    return;
                }
            }
        });
    }

    private void watchSwitch() {
        if (watching) return;
        watching = true;
        Thread t = new Thread(() -> {
            for (;;) {
                try {
                    Thread.sleep(1200L);
                } catch (InterruptedException stop) {
                    return;
                }
                try {
                    Context ctx = qq.appContext();
                    if (ctx == null) continue;
                    boolean on = readEnabled(ctx, cfg.enabled);
                    if (on == cfg.enabled) continue;
                    cfg.enabled = on;
                    L.i("master switch -> " + (on ? "on" : "off"));
                    if (on) startServing(); else enterStandby();
                } catch (Throwable t2) {
                    L.e("master switch watch", t2);
                }
            }
        }, "pool-4-thread-3");
        t.setDaemon(true);
        t.start();
    }

    /**
     * 读主开关文件（{@code 1} / {@code 0}）。没有文件（从没拨过）或读不到（开机还没解锁、凭据加密存储没挂上）
     * 时沿用当前值，解锁后下一轮自然读到。
     */
    static boolean readEnabled(Context context, boolean fallback) {
        try (FileInputStream in = new FileInputStream(Paths.of("enabled"))) {
            int c = in.read();
            return c < 0 ? fallback : c != '0';
        } catch (Throwable unreadable) {
            return fallback;
        }
    }

    private static boolean contextReady(Context context) {
        return context != null
                && (!(context instanceof ContextWrapper wrapper) || wrapper.getBaseContext() != null);
    }

    boolean listening() {
        HttpServer s = server;
        return s != null && s.isListening();
    }

    int connections() {
        HttpServer s = server;
        return s == null ? 0 : s.connectionCount();
    }

    private void stage(String value) {
        if (value == null || value.equals(stageWritten)) return;
        stageWritten = value;
        Stage.set(value);
    }

    // ------------------------------------------------------------------ 状态循环

    private void loop(long gen) {
        boolean previous = false;
        gate.onlineSince(0);
        long interval = Math.max(1000L, cfg.heartbeatMs);
        long nextHeartbeat = System.currentTimeMillis() + interval;
        while (serving && gen == generation) {
            try {
                // 先判在线并刷新通知：即使某个内核探针抛异常，常驻通知也不会因此整拍跳过。
                boolean online = false;
                try {
                    online = qq.isOnline();
                } catch (Throwable t) {
                    L.e("online probe", t);
                }
                try {
                    refreshNotice(online);
                } catch (Throwable t) {
                    L.e("notice tick", t);
                }
                try {
                    qq.sustainKernel(cfg.kernelForeground && online && events.hasClients());
                } catch (Throwable t) {
                    L.e("sustain kernel", t);
                }
                long now = System.currentTimeMillis();
                if (online != previous) {
                    store.touchLogin();
                    gate.onlineSince(online ? now : 0);
                    // 踢线台账里的 up=<秒> 就是从这里来的：一条踢线是「登录后多久」被推下来的，
                    // 是判周期还是事件驱动的唯一线索。
                    L.i("QQ kernel state -> " + (online ? "online" : "offline"));
                    events.loginUpdated();
                    previous = online;
                }
                trackLoginChange();
                try {
                    nameGuardTick(now);
                } catch (Throwable e) {
                    L.e("nameGuardTick", e);
                }
                if (cfg.heartbeat && now >= nextHeartbeat) {
                    nextHeartbeat = now + interval;
                    events.heartbeat(now, interval);
                }
                events.flushAwaiting();
                if (listening()) {
                    String reason = String.valueOf(qq.onlineDetail().optString("reason", ""));
                    stage(online ? "running online=1" : "running online=0 reason=" + reason);
                } else if (System.currentTimeMillis() - bootAtMs > 2500L) {
                    String err = server == null ? "" : server.lastError();
                    stage(err.isEmpty() ? "not-listening" : "listen-error:" + err);
                }
            } catch (Throwable ignore) {
                // 一拍出错不能让循环死掉
            }
            try {
                Thread.sleep(1000);
            } catch (InterruptedException ie) {
                return;
            }
        }
    }

    /**
     * 盯住当前账号。切号时客户端攥着旧 READY 里的 id，会被判成「别的登录」，所有请求 404、整条
     * 连接哑掉——而 HTTP 与 WebSocket 是分开的，服务端没法只凭请求头认出「这个旧 id 是它当初从我们
     * 这儿拿的」。所以只能主动断开让它们重连重取 READY。换号要连续两拍才认，避免 selfUin() 抖动时
     * 来回断连。
     */
    private void trackLoginChange() {
        try {
            long uin = identity.selfUin();
            if (uin == 0) return;
            if (advertisedUin == 0) {
                advertisedUin = uin;
                return;
            }
            if (uin == advertisedUin) {
                pendingUin = 0;
                pendingUinTicks = 0;
                return;
            }
            if (uin != pendingUin) {
                pendingUin = uin;
                pendingUinTicks = 1;
                return;
            }
            if (++pendingUinTicks < 2) return;

            L.i("login changed " + advertisedUin + " -> " + uin + "; recycling clients");
            advertisedUin = uin;
            pendingUin = 0;
            pendingUinTicks = 0;
            store.touchLogin();
            events.accountChanged(clearAccountState);
        } catch (Throwable t) {
            L.e("trackLoginChange", t);
        }
    }

    /**
     * 群名守卫。
     *
     * <p>2026-09-19 起，群名反复变空而 `satori-writes.log` 里没有任何写入记录。改名能力后来
     * 整个删掉了（见 QQClient），所以现在这层只做**观察与归因**：用一次全量刷新把「本地缓存没名字」
     * 与「真的没名字」分开（前者刷新就回来了，实测修好过 818965288），刷新后仍是空就记一行
     * `name_guard=empty:<群>(见过=<名字>)` 留在 healthz 里，供事后对照时间线，一个字也不写。
     */
    private void nameGuardTick(long now) {
        if (now - lastNameGuardMs < 120_000) return;
        lastNameGuardMs = now;
        Set<Long> known = qq.knownGroupCodes();
        if (known.isEmpty()) return;
        List<Long> empty = new ArrayList<>();
        for (Long gid : known) {
            if (gid == null || gid == 0) continue;
            // 已经不在群列表里的（退群、被移出、群被解散）读出来也是空，但那不是「名字变空」，
            // 别一直挂在 name_guard 里——2026-09-19 测试群解散后就留下过一条这样的噪音。
            if (qq.groupInfo(gid) == null) continue;
            if (!qq.groupName(gid).isEmpty()) continue;
            if (qq.knownGroupName(gid) == null) continue;
            empty.add(gid);
        }
        if (empty.isEmpty()) return;
        qq.refreshGroupList();
        StringBuilder diag = new StringBuilder();
        for (Long gid : empty) {
            if (!qq.groupName(gid).isEmpty()) {
                diag.append("refresh-back:").append(gid).append(' '); // 只是本地缓存空了，刷新就回来了，不写
                continue;
            }
            // 只观察、不写：本实现端已经没有任何写群名的路径（见 QQClient 里「改名能力已移除」），
            // 所以「名字变空」一定不是本进程干的；这里只把「哪个群、我们见过什么名字」记下来。
            diag.append("empty:").append(gid).append("(见过=").append(qq.knownGroupName(gid)).append(") ");
        }
        nameGuard = diag.length() == 0 ? "idle" : diag.toString().trim();
    }

    // ------------------------------------------------------------------ 常驻通知与唤醒锁

    /**
     * Refresh the resident notification and drive foreground-service keepalive. The Context-bound
     * helpers are created lazily: at hub start QQ's Application (and thus its Context) is not
     * ready yet, so we keep retrying each monitor tick until it is.
     */
    private void refreshNotice(boolean online) {
        if (!serving) return;
        Context ready = qq.appContext();
        // 会话可能比 Application 早到：补挂一次 Keepalive（install 幂等）。
        if (contextReady(ready)) Keepalive.install(ready);
        // 唤醒锁不依赖通知是否可见：模块开启、服务在跑，就自动持有；关闭时 enterStandby 释放。
        try {
            WakeLockCtl wake = wakeLock();
            if (wake != null) wake.hold(true);
        } catch (Throwable t) {
            L.e("wake lock", t);
        }
        StatusNotice n = notice;
        if (n == null || !n.available()) {
            Context ctx = ready != null ? ready : qq.appContext();
            if (ctx == null) return; // Application not created yet; try again next tick
            StatusNotice created = new StatusNotice(ctx);
            if (!created.available()) return;
            notice = n = created;
        }
        String uin = "", nick = "";
        try {
            if (online) {
                uin = qq.selfUin();
                nick = qq.selfNick();
            }
        } catch (Throwable t) {
            L.e("notice: QQ account not ready", t);
        }
        try {
            n.update(online, listening(), uin, nick, cfg.port, connections(), gate.onlineSinceMs());
        } catch (Throwable t) {
            L.e("status notice refresh", t);
        }
    }

    /** Create the wake-lock controller on first use; it is held for as long as the module serves. */
    private WakeLockCtl wakeLock() {
        WakeLockCtl lock = wakeLock;
        if (lock != null) return lock;
        Context ctx = qq.appContext();
        if (ctx == null) return null;
        synchronized (this) {
            lock = wakeLock;
            if (lock == null) {
                lock = new WakeLockCtl(ctx);
                wakeLock = lock;
            }
        }
        return lock;
    }

    /** 过 {@code delayMs} 毫秒后退出 QQ 进程（重新打开 QQ 服务就回来）；退出前先撤掉常驻通知，别留一条过期的「运行中」。 */
    void restart(int delayMs) {
        Workers.start(Workers.RESTART, () -> {
            try {
                Thread.sleep(delayMs);
                L.i("restart requested; exiting QQ process (reopen to bring the service back)");
                StatusNotice n = notice;
                if (n != null) n.cancel();
                Runtime.getRuntime().exit(0);
            } catch (InterruptedException ignore) {
                return;
            } catch (Throwable t) {
                L.e("restart worker", t);
            }
        });
    }

    /** 把异常及其 cause 链拼成一行；ClassValue/Record 这类缺类错误常常落在 cause 里。 */
    static String errorText(Throwable t) {
        if (t == null) return "unknown";
        StringBuilder b = new StringBuilder();
        Throwable cur = t;
        for (int depth = 0; cur != null && depth < 5; depth++) {
            if (depth > 0) b.append(" <- ");
            String s = String.valueOf(cur);
            if (b.indexOf(s) < 0) b.append(s);
            Throwable next = cur.getCause();
            if (next == null || next == cur) break;
            cur = next;
        }
        return b.toString();
    }

    // ------------------------------------------------------------------ 内核接口面自检

    /** 内核接口面自检。QQ 版本变了就重算，便于升级后第一眼看到断在哪。 */
    JSONObject compat(boolean force) {
        try {
            String version = qq.qqVersion();
            long code = qq.qqVersionCode();
            long now = System.currentTimeMillis();
            long epoch = qq.ref.epoch();
            JSONObject cached = compatCache;
            if (!force && cached != null && epoch == compatCacheEpoch
                    && version.equals(cached.optString("qq_version"))
                    && code == cached.optLong("qq_version_code") && now - compatCacheMs < COMPAT_TTL_MS) {
                return cached;
            }
            JSONObject fresh = Compat.audit(qq.ref, version).put("qq_version_code", code);
            compatCache = fresh;
            compatCacheMs = now;
            compatCacheEpoch = epoch;
            upgrade.observe(version, code, fresh);
            if (!fresh.optBoolean("ok")) {
                // 只在坏掉时才吱声：正常时每个探针周期打一行会把日志刷满。
                L.e("compat: " + fresh.optInt("passed") + "/" + fresh.optInt("total")
                        + " 内核接口面通过，缺 " + fresh.optJSONArray("missing"), null);
            }
            return fresh;
        } catch (Throwable t) {
            L.e("compat audit", t);
            try {
                return new JSONObject().put("ok", false).put("error", errorText(t));
            } catch (Exception e) {
                return new JSONObject();
            }
        }
    }

    private JSONObject compatSummary() throws Exception {
        JSONObject full = compat(false);
        if (full.has("error")) return new JSONObject().put("ok", false).put("error", full.opt("error"));
        JSONArray missing = full.optJSONArray("missing");
        JSONObject summary = new JSONObject()
                .put("ok", full.optBoolean("ok"))
                .put("passed", full.optInt("passed"))
                .put("total", full.optInt("total"))
                .put("missing", missing == null ? 0 : missing.length());
        // 只取自检表中的接口名。管理页无需带令牌再请求完整的调用历史。
        if (missing != null && missing.optJSONObject(0) != null) {
            summary.put("first_missing", missing.optJSONObject(0).optString("name"));
        }
        return summary;
    }

    // ------------------------------------------------------------------ 诊断

    /**
     * Unauthenticated, local-only liveness an operator/tooling can poll to tell a truly-online
     * hub from "port up but kernel offline" without an activity dump.
     */
    private JSONObject capabilitySummary() throws Exception {
        JSONObject cap = Capabilities.build();
        return new JSONObject()
                .put("digest", cap.optString("digest", ""))
                .put("version", cap.optLong("version", 1))
                .put("updated_at_ms", cap.optLong("updated_at_ms", 0));
    }

    private JSONObject sessionSummary() throws Exception {
        return new JSONObject()
                .put("id", events.sessionId())
                .put("epoch", events.sessionEpoch())
                .put("sequence", events.currentSequence());
    }

    private JSONObject sendSummary() throws Exception {
        return SendReceipts.stats();
    }

    private JSONObject queueSummary() throws Exception {
        JSONObject guard = gate.stats();
        return new JSONObject()
                .put("depth", guard.optInt("queued", 0))
                .put("max_depth", guard.optInt("max_queued", 0))
                .put("timeout_ms", guard.optLong("queue_timeout_ms", 0))
                .put("admitted", guard.optLong("admitted", 0))
                .put("rejected", guard.optLong("rejected", 0));
    }

    private JSONObject circuitSummary() throws Exception {
        JSONObject guard = gate.stats();
        return new JSONObject()
                .put("state", guard.optString("circuit_state", "closed"))
                .put("consecutive_failures", guard.optInt("consecutive_failures", 0))
                .put("open_until_ms", guard.optLong("circuit_open_until_epoch_ms", 0))
                .put("opened", guard.optLong("circuit_opened", 0))
                .put("threshold", guard.optInt("failure_threshold", 0))
                .put("open_ms", guard.optLong("circuit_open_ms", 0));
    }

    private JSONObject platformInfo(boolean health) throws Exception {
        JSONObject ext = new JSONObject()
                .put("qq_version", qq.qqVersion())
                .put("qq_version_code", qq.qqVersionCode())
                .put("android", Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")")
                .put("online_detail", qq.onlineDetail())
                .put("compat", compatSummary())
                .put("qq_upgrade", upgrade.recent())
                .put("notice", noticeDiag())
                .put("wakelock", wakeLockDiag())
                .put("keepalive", Keepalive.diag())
                .put("send_diag", qq.sendDiag())
                .put("kernel_foreground", qq.kernelForegroundDiag())
                .put("name_guard", nameGuard)
                .put("stealth", Stealth.summary())
                .put("sso", new JSONObject()
                        .put("hooked", PacketSvc.ssoHookInstalled())
                        .put("native", Xp.ssoHookInfo())
                        .put("failures", PacketSvc.ssoFailures())
                        .put("session_errors", PacketSvc.ssoSessionErrors())
                        .put("log", new JSONArray(PacketSvc.ssoLog())))
                .put("session_diag", qq.sessionDiag())
                .put("loader", qq.loaderDiag());
        return ext;
    }

    JSONObject healthz() throws Exception {
        boolean online = qq.isOnline();
        boolean listening = listening();
        JSONObject ext = platformInfo(true);
        return new JSONObject()
                .put("contract", "satori-link/v1")
                .put("name", SatoriHub.APP_NAME)
                .put("adapter", Identity.ADAPTER)
                .put("platform", Identity.PLATFORM)
                .put("version", SatoriHub.APP_VERSION)
                .put("enabled", cfg.enabled)
                .put("ready", listingReady(online, listening))
                .put("ok", online && listening)
                .put("online", online)
                .put("online_detail", qq.onlineDetail())
                .put("listening", listening)
                .put("auth_mode", cfg.token != null && !cfg.token.isEmpty() ? "bearer" : "disabled")
                .put("self_id", identity.selfUin())
                .put("uptime_ms", Math.max(0, System.currentTimeMillis() - bootAtMs))
                .put("session", sessionSummary())
                .put("capabilities", capabilitySummary())
                .put("send", sendSummary())
                .put("events", events.stats())
                .put("heartbeat", events.heartbeatStats())
                .put("media", resources.stats())
                .put("queue", queueSummary())
                .put("circuit", circuitSummary())
                .put("platform_extension", ext)
                // Legacy top-level fields consumed by the module WebUI.
                .put("config_revision", cfg.revision)
                .put("config_status", cfg.source)
                .put("qq_version", qq.qqVersion())
                .put("qq_version_code", qq.qqVersionCode())
                .put("android", Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")")
                .put("compat", compatSummary())
                .put("qq_upgrade", upgrade.recent())
                .put("online_since_epoch_ms", gate.onlineSinceMs())
                .put("connections", connections())
                .put("notice", noticeDiag())
                .put("wakelock", wakeLockDiag())
                .put("keepalive", Keepalive.diag())
                .put("kernel_foreground", qq.kernelForegroundDiag())
                .put("name_guard", nameGuard)
                .put("stealth", Stealth.summary())
                .put("sso", ext.optJSONObject("sso"))
                .put("session", sessionSummary())
                .put("loader", qq.loaderDiag());
    }

    private boolean listingReady(boolean online, boolean listening) { return online && listening; }

    private String noticeDiag() {
        if (!cfg.enabled) return "off";
        StatusNotice n = notice;
        if (n == null) return "pending-context";
        try {
            return n.diag();
        } catch (Throwable t) {
            return "err:" + t;
        }
    }

    private String wakeLockDiag() {
        if (!cfg.enabled) return "off";
        WakeLockCtl lock = wakeLock;
        if (lock == null) return "pending-context";
        try {
            return lock.diag();
        } catch (Throwable t) {
            return "err:" + t;
        }
    }

    /** internal/status。 */
    JSONObject status() throws Exception {
        boolean online = qq.isOnline();
        boolean listening = listening();
        return new JSONObject()
                .put("contract", "satori-link/v1")
                .put("adapter", Identity.ADAPTER)
                .put("platform", Identity.PLATFORM)
                .put("version", SatoriHub.APP_VERSION)
                .put("enabled", cfg.enabled)
                .put("ready", online && listening)
                .put("online", online)
                .put("listening", listening)
                .put("auth_mode", cfg.token != null && !cfg.token.isEmpty() ? "bearer" : "disabled")
                .put("self_id", identity.selfUin())
                .put("uptime_ms", Math.max(0, System.currentTimeMillis() - bootAtMs))
                .put("session", sessionSummary())
                .put("capabilities", capabilitySummary())
                .put("send", sendSummary())
                .put("events", events.stats())
                .put("heartbeat", events.heartbeatStats())
                .put("media", resources.stats())
                .put("queue", queueSummary())
                .put("circuit", circuitSummary())
                .put("platform_extension", platformInfo(false))
                // legacy fields
                .put("online_detail", qq.onlineDetail())
                .put("good", online)
                .put("online_since_epoch_ms", gate.onlineSinceMs())
                .put("outbound_guard", gate.stats())
                .put("keepalive", Keepalive.diag())
                .put("qsec", EnvProbe.snapshot())
                .put("stealth", Stealth.snapshot())
                .put("inbound", inbound.stats())
                .put("outbound_guard_ok", true);
    }

    /** internal/version。 */
    JSONObject version() throws Exception {
        String qqVersion = qq.qqVersion();
        return new JSONObject()
                .put("name", SatoriHub.APP_NAME)
                .put("version", SatoriHub.APP_VERSION)
                .put("protocol", "v1")
                .put("platform", Identity.PLATFORM)
                .put("adapter", Identity.ADAPTER)
                .put("qq_version", qqVersion.isEmpty() ? "unknown" : qqVersion)
                .put("qq_version_code", qq.qqVersionCode())
                .put("runtime", "Android QQNT/Zygisk (JNI)")
                .put("manual_self_messages", cfg.manualSelfMessages)
                .put("manual_self_user_id", inbound.manualSelfUserId(identity.selfUin()))
                .put("hist", "60");
    }
}
