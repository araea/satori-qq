# 知弦管理页验证记录

## 设计与兼容范围

管理器直接加载本地 HTML、CSS、JavaScript 和内嵌矢量图。安装包无需额外前端框架、在线字体或 CDN。主题参考 [Material 3 Expressive](https://developer.android.com/develop/ui/compose/designsystems/material3)，按 [Android 无障碍设计指南](https://developer.android.com/design/ui/mobile/guides/foundations/accessibility)留出至少 48 × 48 CSS 像素的操作区域。使用[空间与视觉效果分开的动效思路](https://developer.android.com/reference/kotlin/androidx/compose/material3/MotionScheme)，只在用户交互或切换页面时做短过渡，尊重系统的减少动态效果设置。

管理页按 `satori-link/v1` 读取 `/healthz`：0.66 起会话摘要是 `{id, epoch, sequence}` 对象，QQ 内核会话现场在 `platform_extension.session_diag`。诊断行将内核现场拆为结论与详情，并兼容旧版字符串 `session` 快照；复制报告只输出脱敏后的结论与阶段名，不含会话 ID、原始错误或日志。

目标按 MIUI 12.5 与较老的 Android WebView 处理。0.63.0 的发布包在 ARM64 Linux Chromium 89.0.4389.114 和 Chromium 158.0.8127.107 上通过浏览器回归，模拟管理器返回的状态。尚未在目标小米实体机上核验厂商 WebView、输入法、系统返回手势、管理器授权和实际耗电。原生模块仍面向 Android 8.0 及以上的 arm64 设备。

## 实测

用相同的模拟在线快照、360 × 800 视口、默认字号和浅色主题对比提交 `2db2406`（0.62.5）与 0.63.0。下表来自 Chromium 158。位置以视口顶部为零点，统计时没有额外的系统安全区。

| 指标 | 0.62.5 | 0.63.0 |
| --- | ---: | ---: |
| 接入地址行距顶端的 CSS 像素 | 611 | 500 |
| 连续 3 次相同快照造成的 DOM 变更记录 | 96 | 0 |

DOM 计数由 `MutationObserver` 覆盖整个 `body` 的属性、子节点和文本变化。手动刷新指示器、发生变化的在线时间及计数仍会更新。该测量仅反映重复渲染的开销。消息吞吐、端到端延迟和电池续航没有据此推算。

页面在前台每次探测完成后等待 4 秒。连续 3 次就绪且未停留在诊断页时，等待时间延长到 12 秒。切后台取消排队的定时器，返回前台或操作后立即补查。多次并发刷新只补查一次，先前的过期结果会丢弃。

## 复验

在仓库根目录运行以下命令。测试依赖仅装在临时目录。将 `CHROMIUM` 指向本机 Chromium 可执行文件。

```bash
deps=$(mktemp -d)
npm install --prefix "$deps" --ignore-scripts puppeteer-core@22.15.0 acorn@8 axe-core@4.10.3
export NODE_PATH="$deps/node_modules"
CHROMIUM="$(command -v chromium-browser)" AXE=1 node tests/webui.cjs
```

- 使用本机已启动的旧测试浏览器时，可通过 `BROWSER_URL` 指定其本地 DevTools 地址。Chromium 89 使用 `puppeteer-core@8.0.0`。不要用该旧浏览器访问外部网页。
- `WEBROOT` 可指向从 ZIP 解压出的 `webroot` 目录。`SHOTS` 可指定截图目录。没有设置截图目录时不落盘。
- 测试从当前模块读取版本号，校验 ES2018 语法，模拟 APatch 接口和剪贴板。覆盖 320–1280 像素宽、100% / 150% / 200% 字号、窗口安全区变化、深浅主题、减少动画、复制、校验、并发保存、写入失败、配置冲突、诊断筛选、更新回退与取消、失去管理器连接。测试不运行设备命令，不收发消息。
- 通过 `AXE=1` 在浅色与深色下检查四个页面的 WCAG A / AA 规则。本次自动检查未报告违规，实际读屏和手势体验仍需在目标设备上检验。
