# 知弦管理页设计 · 兼容与实测

## 设计系统「弦仪」

管理页是一台安放在 root 管理器里的「信号仪」：安静、精密、读数优先，让状态、链路与下一步动作一屏可读。

- **结构**：顶部品牌栏 + 状态胶囊；状态仪（结论、说明、可执行按钮、三项读数、信号波）；连接链路；客户端接入；四页底部导航（宽屏移到顶栏，内容双栏）。诊断按「运行状态 / 连接与内核 / 设备与资源」三组呈现。
- **颜色**：知弦紫 `#6750A4` 为主色、暖杏 `#E7A35C` 为信号色，顶条与信号波共用一条品牌渐变；语义色（成功 / 提醒 / 错误）只用于状态与容器。浅色与深色各自定义完整的 surface 五级、前景、容器与描边角色；正文与辅助文字对比度均 ≥ 4.5:1。
- **文字与数字**：系统字体栈（MiSans / Roboto / Noto Sans SC / system-ui），全部 rem 跟随 Android 字号缩放；读数与地址用等宽数字（`tabular-nums`）与等宽字体。
- **图标**：一套自绘 24 栅格线性图标（1.85 线宽、圆头圆角），随文字颜色变化，体积只有字符子集而非整套图标库。
- **动效**：只在交互与换页时做短过渡——导航胶囊滑动（弹簧 `cubic-bezier(.34,1.45,.64,1)`，首帧定位不触发过渡）、按钮与列表按压回弹、开关滑块、复制行对勾切换、对话框缩放进入、成功态信号波淡入。没有常驻循环动画；`prefers-reduced-motion: reduce` 下全部动画与过渡为 `none`。
- **主题**：默认跟随系统；可在「管理 → 外观」选择 自动 / 浅色 / 深色。首帧前内联脚本解析 `data-theme`，避免 WebView 白闪。
- **可访问性**：所有操作目标 ≥ 48 × 48 CSS 像素；`role="switch"` 原生复选框、`aria-live="polite"` 只播报状态结论、`aria-pressed` 筛选、原生 `<dialog>` 焦点约束与回退、`:focus-visible` 描边、`prefers-contrast` 与 `forced-colors` 增强。
- **运行时**：页面源码在 `webroot-src/`（`index.html`、`ui.css`、`ui.js`、`app.js`）。`scripts/build-webui.sh` 用 esbuild 把 CSS/JS 压成 `webroot/` 下的最终文件（`--target=chrome89` / `es2018`）。页面用两个 classic `defer` 脚本（`ui.js` + `app.js`）加载，没有 ES module 依赖瀑布与外部请求。
- **性能设计**：连接 / 管理 / 诊断三页在第一次打开时才建立 DOM（首屏只建概览，初始节点约 480，重构前 737）；上次成功的状态快照存本机（10 分钟有效），打开页面先画快照再等探测刷新；探测返回时的渲染做差异写入（相同快照 0 次 DOM 写入）；布局维护合并为每个绘制帧一次（`rAF → setTimeout` 后再读尺寸），不在启动路径上读计算样式。

## 探测协议与耗时

`ctl.sh probe` 不再把服务返回的单行 JSON（`health` / `status` / `meta` / `published` / `guard` / `stage`）包一层 base64，直接作为 `key=value` 的一行输出；只有多行的 `config` / `conf` 保留 base64。`ctl.sh` 在进程内直接完成：

- 看守状态：从 `/data/adb/satori-qq/guard.*` 拼出与 `qqguard.sh status --json` 相同字段的 JSON（不再启动 qqguard.sh，省 ~250 ms / 次）；
- `pidof` 有结果即视为已安装，跳过 `pm path`；
- 无 `/healthz` 时用 `dumpsys package` 取 QQ 版本，并缓存 5 分钟到 `/data/adb/satori-qq/pkg.cache`；
- `module.prop`、`config.json`、cgroup `frozen`、`modules_info`、`stage` 均用 shell 内建 `read` / 参数展开解析。

同一台设备、真实运行中的 QQ 服务上 5 次实测（含 1 次冷启动）：

| 指标 | 0.66.1 | 0.67.0 |
| --- | ---: | ---: |
| `ctl.sh probe` 一次耗时 | 592–885 ms | 107–152 ms |

## 实测（Chromium 159）

相同模拟在线快照、360 × 800 视口、默认字号、浅色主题：

| 指标 | 0.66.1 | 0.67.0 |
| --- | ---: | ---: |
| 接入地址（首个复制行）距视口顶端 | 500 px | 425 px |
| 快捷按钮底部距视口顶端 | 700 px | 596 px |
| 首屏初始 DOM 节点数 | 737 | ~480 |
| 静态文件总量（html + css + js） | 117,410 B | 90,345 B |
| 连续 3 次相同快照造成的 DOM 变更记录 | 0 | 0 |
| 打开诊断页后建立的检查项 | 17（随首屏建立） | 17（首次进入时建立） |

在 Android Termux 上以 CDP 4× / 6× CPU 节流的无头 Chromium 测量首屏时，设备负载会让绝对值抖动很大；可稳定复现的结论是文件更小、首屏节点更少、样式重算与布局都在绘制后合并为每帧一次且无常驻动画。

`AXE=1` 在 360 宽浅色与 412 宽深色下对四个页面的 WCAG A / AA 自动检查未报告违规；未在目标小米实体机上核验厂商 WebView、输入法、系统返回手势与耗电。

## 复验

先在仓库根目录生成压缩后的 `webroot/`（需要 `esbuild`，Termux 可 `pkg install esbuild`）：

```bash
./scripts/build-webui.sh
```

再在临时目录安装测试依赖并运行浏览器回归（`CHROMIUM` 指向本机 Chromium）。测试从 `module.prop` 读取版本号，用 acorn 校验 `webroot/*.js` 的 ES2018 语法，模拟 APatch 接口与剪贴板，覆盖 320–1280 像素宽、100% / 150% / 200% 字号、窗口安全区、深浅主题与自动主题切换、减少动画、复制、校验、并发保存、写入失败、配置冲突、诊断分组与筛选、更新回退与取消、失去管理器连接：

```bash
deps=$(mktemp -d)
npm install --prefix "$deps" --ignore-scripts puppeteer-core@22.15.0 acorn@8 axe-core@4.10.3
export NODE_PATH="$deps/node_modules"
CHROMIUM="$(command -v chromium-browser)" AXE=1 node tests/webui.cjs
```

- `WEBROOT` 可指向解压出的 `webroot` 目录，`SHOTS` 可指定截图目录，`BROWSER_URL` 可复用已启动的旧版测试浏览器（Chromium 89 配 `puppeteer-core@8.0.0`，不要用它访问外部网页）。
- 浏览器测试使用与 `ctl.sh probe` 相同的新协议（`health` / `guard` / `stage` 为原始文本）。`tests/webui.cjs` 不运行设备命令，不收发消息。
