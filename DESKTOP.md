# 啵啵贝控制台 · Windows 桌面版 v1.3.0 Beta

[下载 Windows 10/11 x64 桌面版 Beta](https://github.com/epiphanyovo-1/bobobei-console/releases/download/v1.3.0/BoboBei-Console-Desktop-v1.3.0-beta.exe) · 21,566,096 字节

SHA-256 `ff4df15769e104785923cd962de68be9a59cc51c251831c28bb084b4ecca5625`

## 心动模式与战绩

**高血压、心脑血管疾病以及其他基础病患者请勿使用此模式。** 仅限知情、自愿的成年人。心率数据可能延迟或失真，阈值不代表安全心率。断链后无法保证归零，请确保能随时使用设备电源键。

1. 在声控台直连设备，停止已有输出。打开「小游戏 → 心动模式」，每次进入均需确认危险提示。
2. 在手环上开启标准 BLE 心率广播，搜索并选择自己的手环，等待有效读数。当前使用标准心率服务 180D 和测量通知 2A37。网页桥接模式不支持心动模式。
3. 分别设置基础和上限。吮吸、震动为 0–100，电流为 0–15 的短脉冲，默认关闭。时长 1–3600 秒，危险心率默认 150 bpm，最高 180 bpm。
4. 达到阈值、心率中断 4 秒、控制界面失联 3 秒、到时或离开运行窗口会停止并请求归零。可随时点「紧急停止并归零」。
5. 无需硬件体验时以 `--mode simulate` 启动，用模拟心率滑杆查看强度变化。

「战绩」显示开始时间、项目、时长和结果。记录连接、声控、传统模式、寸止模式、小游戏及心动模式。最多保存最近 1,000 条，清空需要确认。数据位于 `%LOCALAPPDATA%\BoboBeiDesktop\play_records.json`，心动参数位于同目录的 `heart.json`。不保存心率采样，不与手机自动传输记录。

## 运行

`dist_desktop/BoboBei-Console-Desktop.exe`

双击运行即可。首次启动会解压内置运行库，可能需要几秒钟。

默认以 **ble** 模式启动：在窗口里的「声控台」扫描并选择你的啵啵贝（Windows 需打开蓝牙并允许访问）。

### 启动参数（可选）

```text
BoboBei-Console-Desktop.exe --mode simulate
```

- `--mode ble`：默认，Windows 蓝牙直连（Bleak）
- `--mode simulate`：模拟设备，不发送真实蓝牙指令，用于演示 / 验收
- `--mode web`：浏览器 Web Bluetooth 桥接模式（在声控台内使用桥页）
- `--port 8799`：本机服务端口（占用时自动换下一个）
- `--debug`：打开 WebView2 调试
- `--headless`：不开窗口，只启动本机服务（调试 / 自动化）

## 包含的功能

| 功能 | 说明 |
|---|---|
| 声控台 | 完整复用原 PC 端：BLE 扫描/连接、手动三路、声控（本地音乐 / 麦克风 / 系统声音）、远程邀请 |
| 寸止模式 | 移植 Android 端 Edgeing：节拍脉冲跟随 BPM、开始/慢一点/冲刺/停、我快到了/我忍住了、结算强度与允许后结算、紧急停止 |
| 传统模式 | 40 个手册预设（250ms 包络播放），含电击类预设主动开启保护 |
| 小游戏 | 打地鼠 / 贪吃蛇·体温 / 消消乐·回甘 / 扑翅·高度驱动 / 跳一跳·蓄力（Android 端游戏资源 + 桌面桥接）；**每款均有「设置」弹窗，可自由调节强度、惩罚参数、游戏模式与开关** |
| 检查更新 | 顶栏「检查更新」按钮 + 启动时静默检查 GitHub Releases；发现新的桌面 EXE 后显示版本/说明/大小/SHA-256，点击下载 → 校验 → 退出并自动替换重启 |
| 安全 | 桌面输出统一 3 秒租约，超时自动归零；离开模式、关闭窗口尝试归零；电击受本机上限限制（默认手动/桌面 30%，声控 15%） |

## 桌面版检查更新

- 入口：右上角顶栏 **「检查更新」**；启动约 1.4 秒后还会静默检查一次（只有发现更高版本才弹窗）。
- 更新源：默认请求 `https://api.github.com/repos/epiphanyovo-1/bobobei-console/releases/latest`；可用环境变量 `BOBOBEI_UPDATE_API` 指向镜像 / 本地测试服务。
- 资产约定：在最新正式 Release 的 assets 中查找文件名包含 `BoboBei-Console-Desktop` 且以 `.exe` 结尾的安装包；版本号优先取文件名中的 `x.y.z`（如 `BoboBei-Console-Desktop-v1.2.02.exe`），没有则回退 Release tag。
- 流程：检查 → 弹窗显示当前版本、最新版本、更新说明、大小、SHA-256 →「立即更新」→ 进度条下载到 `%LOCALAPPDATA%\BoboBeiDesktop\updates\BoboBei-Console-Desktop-update.exe` → 对照 Release asset `digest` 做 SHA-256 校验（缺失摘要直接拒绝自动更新；校验失败删除文件）→「立即安装并重启」→ 停止输出 → 程序退出 → 批处理更新助手（cmd.exe）等待进程退出后替换原 EXE 并带原启动参数重新启动。
- 下载期间可关闭弹窗；更新助手只在点击「立即安装并重启」后启动。源码运行模式（`python desktop_main.py`）不会替换自身，会提示需在打包后的 EXE 中使用或手动下载。
- 首次从旧桌面 EXE（没有检查更新功能的版本）升级时，需要手动下载一次新 EXE；之后的版本可直接使用 App 内更新。
- 安全：不内嵌 GitHub Token；仅使用公开只读 API。自更新只在用户点击后执行，且强制 SHA-256 校验。

## 桌面版与 Android 端的差异（第一版）

- 小游戏设置已对齐 Android 端配置模型，入口在每个小游戏卡片右上角「设置」及游戏页顶部「⚙ 游戏设置」。配置保存在 `%LOCALAPPDATA%\BoboBeiDesktop\game_configs.json`，下次启动仍生效；新配置在下一局生效（保存时若该游戏页已打开会自动重载页面）。
  - 打地鼠：吮吸最大强度、震动最大强度、电击最大强度（0–15 短脉冲）、惩罚强度比例（0–100%）、惩罚持续时间（5–120 秒）。
  - 贪吃蛇：D吸/P吸/D震/P震/C电、电击加罚开关、爆表惩罚时长。
  - 消消乐：D吸/P吸/D震/P震/C电、电击加罚开关、存货加成、焦糖模式（慢品 / 10 秒待机）。
  - 扑翅：D吸/P吸/D震/P震/C电、电击加罚开关、标准版 / 硬核版、硬核版爆表时长。
  - 跳一跳：D吸/P吸/D震/P震/C电、电击加罚开关、标准版 / 硬核版、T基、硬核版爆表时长、特殊平台逗留浪、蓄力滴答。
  - 回退默认值按钮、D≤P 自动校正与后端范围校验均已内置；电击输出还受桌面启动参数 `--max-electric`（默认 30%）限制。
- 传统模式为桌面包络播放器，按手册 `modes.json` 实现；`ramp_hold` 的「松手释放」在桌面简化为到时释放，随机类预设使用本地随机；未提供 Android 端的自定义基准校准界面。
- 寸止模式的结算强度设置不落盘（与 Android 端一致，重启恢复默认）。
- 没有 Android 端的系统级悬浮窗、系统音频 MediaProjection 采集、通知栏用量、App 内自更新；声控使用电脑端原有的浏览器音频采集（本地音乐 / 麦克风 / 系统共享）。
- 蓝牙行为取决于 Windows 蓝牙适配器与实际的啵啵贝 Pro；首次使用请将设备离体放在桌面、从低强度短时间开始，确保随时能按到机身电源键。

## 从源码运行 / 重新打包

```powershell
# 运行（开发）
.venv\Scripts\python.exe desktop_main.py --mode simulate

# 打包单文件 EXE（需先安装 pyinstaller / pywebview）
.venv\Scripts\python.exe -m PyInstaller --noconfirm --clean --onefile --windowed `
  --name BoboBei-Console-Desktop `
  --icon bobobei\desktop\bobobei.ico `
  --distpath dist_desktop --workpath build_desktop --specpath build_desktop `
  --add-data "<仓库绝对路径>\bobobei\static;bobobei\static" `
  --add-data "<仓库绝对路径>\bobobei\desktop;bobobei\desktop" `
  --collect-all webview --collect-all bleak --collect-all aiohttp --collect-submodules winrt `
  --hidden-import clr --hidden-import pythonnet --hidden-import webview.platforms.edgechromium `
  desktop_main.py
```

桌面端前端资源在 `bobobei/desktop/`；桌面桥 API 在 `bobobei/server.py` 的 `/api/desktop/*`；启动器为 `desktop_main.py`。

日志：`%LOCALAPPDATA%\BoboBeiDesktop\desktop.log`

## v1.3.0 验证

38 项自动化测试通过。打包 EXE 在模拟设备模式下验证了警告、心率升降、达到阈值、定时、急停、离页停止、战绩读取和重启保留。Windows 原生窗口启动与关闭正常，蓝牙扫描完成，未发现可用手环。未验证实际手环及真实设备双连接。

## 旧版验证记录

- 原后端测试套件：35 项全部通过（`pytest -q`）。
- 真实 EXE（PyInstaller 单文件，simulate 模式）启动成功，WebView2 窗口加载「声控台」并显示模拟设备已就绪。
- 桌面桥 API：`start → output → state` 实测回读 33/22/5，`stop` 后 0/0/0；3 秒无输出自动租约归零实测通过。
- 无头 Edge（同一桌面页面）测试：
  - 传统模式渲染 40 个预设；点击「温床」后后端读到吮吸强度约 4，点击停止后归零。
  - 寸止模式加载成功；点击游戏「开始」后后端轮询到 `(80,40,0)` ↔ `(28,14,0)` 的 100BPM 节拍脉冲；强制停止后归零。
  - 小游戏页 5 张卡片，贪吃蛇 iframe 中 `AndroidGame` 桥与 `BoboSnake` 就绪并加载默认配置。
- 小游戏设置：通过设置弹窗修改贪吃蛇为 D吸28/P吸66、D震40/P震88、C电15、电击开启、惩罚18s，后端返回与本地配置文件一致；在游戏中开始一局后，游戏内配置摘要刷新为修改后的数值。跳一跳、消消乐、扑翅、打地鼠的设置弹窗字段数量与类型均验证（含标准/硬核模式下拉）。
- 桌面版自更新端到端验证（本地模拟 GitHub Release，资产标注 v1.2.02）：启动静默检查发现新版本并弹窗 → 点击立即更新 → 下载 20.5MB EXE → SHA-256 校验通过（ready/100%）→ 点击立即安装并重启 → 原进程退出 → 批处理助手复制替换 EXE → 以原参数重启成功；新进程 `/api/state` 返回 connected=True、mode=simulate。源码运行模式调用 apply 会正确提示无法替换自身。
- 未在真实啵啵贝 Pro 硬件上测试桌面版蓝牙；未逐一完整游玩五款小游戏的全部结局。
