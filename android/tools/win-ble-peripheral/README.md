# Windows 虚拟啵啵贝（BLE 外设 + 电脑端实时监视网页）

在带蓝牙的 Windows 电脑上模拟一台啵啵贝 Pro 外设：

- BLE 广播 128-bit 服务 `0000ee01-0000-1000-8000-00805f9b34fb`，提供写入特征 `ee03` / 通知特征 `ee02`；
- 解析 App 发来的 12 字节控制帧（吮吸 `07/08`、震动 `01/02`、电流 `03/04`）；
- 内置一个**无第三方依赖的本地 HTTP 服务**，提供电脑端实时监视网页和 JSON 状态接口。

## 运行

要求：Windows 10 2004+、支持 BLE 外设角色的蓝牙适配器、.NET 8 SDK。

```powershell
cd android\tools\win-ble-peripheral
dotnet run -c Release
```

或在已经构建过的目录里直接后台运行：

```powershell
Start-Process 'android\tools\win-ble-peripheral\bin\Release\net8.0-windows10.0.19041.0\WinBlePeripheral.exe' -RedirectStandardOutput 'android\tools\win-ble-peripheral\virtual-toy.log' -RedirectStandardError 'android\tools\win-ble-peripheral\virtual-toy.err.log' -WindowStyle Hidden
```

启动后：

- 电脑端监视网页：**http://127.0.0.1:8790/**
- 实时 JSON 状态：**http://127.0.0.1:8790/api/state**
- 仅监听回环地址 `127.0.0.1`，不对局域网/公网开放，不需要管理员权限或注册 URL ACL。
- 控制台 RX 日志仍会写入 `virtual-toy.log`（每帧一行，供排查）。
- 网页 HTML 在 [`web/index.html`](web/index.html)，构建时自动复制到输出目录的 `web/index.html`；直接用浏览器打开该文件也可以（但只有在通过 `http://127.0.0.1:8790/` 访问时才能轮询实时状态）。

## 网页显示内容

- **蓝牙连接情况**
  - 状态药丸 / 标题：`蓝牙已连接` 或 `等待手机连接`（或 `蓝牙广播未启动`）。
  - 广播状态、最近写入距今时间、累计有效帧、最近一帧（哪一路、强度）。
  - 设备名 / 服务 UUID / 连接判定说明。
- **三路实时强度**：吮吸（0–100）、震动（0–100）、电流（0–15）的大号百分比 + 动画进度条；连接断开时卡片变暗，显示「最近一次」而不是「实时」。
- **最近写入**：最近动作、最近原始帧十六进制、最近有效帧距今、设备端时间。
- 页面每约 150ms 轮询一次 `/api/state`，不加载任何互联网资源。

## 连接判定

Windows 的 `GattServiceProvider` 事件只提供 GATT 写请求，不直接暴露客户端连接句柄；本工具采用**最近写入时间**判定：

- App（啵啵贝控制台）在 READY 后每 **10 秒**保活重发三路当前值（含 0），因此只要手机还连着，`/api/state` 会一直刷新 `lastWriteAgoSec`。
- `connected = lastWriteAgoSec <= 15`：**连续 15 秒没有任何 GATT 写入**就显示「等待手机连接」；这比 10 秒保活多留 5 秒抖动余量。
- 断开后强度仍显示最后一次收到的值（页面变暗并标注「最近一次」），新手机连接并写入三路 0 后刷新。
- 该判定依赖客户端写入活动；如果使用不带保活的其他 BLE 客户端，空闲超过 15 秒也会被显示为未连接。

## `/api/state` 示例

```json
{
  "connected": true,
  "connection": "connected",
  "advertising": true,
  "levels": { "suction": 40, "vibration": 40, "electric": 0 },
  "lastWriteAgoSec": 0.5,
  "lastFrameAgoSec": 0.5,
  "frameCount": 13,
  "lastMotor": "electric",
  "lastLevel": 0,
  "lastRaw": "01 01 00 02 00 03 11 00 00 04 11 01",
  "thresholdSec": 15,
  "deviceName": "DESKTOP-CD2J3GQ 虚拟啵啵贝",
  "serviceUuid": "0000ee01-0000-1000-8000-00805f9b34fb",
  "serverTime": "22:46:26",
  "httpPort": 8790
}
```

- `connected`：15 秒内收到过 GATT 写入。
- `advertising`：Windows BLE 广播状态是否为 Started。
- `levels`：最近一次解析出的三路目标强度（吮吸/震动 0–100，电流 0–15）。
- `lastMotor / lastLevel`：最近一帧影响的是哪一路、写了多少。
- `frameCount`：累计有效标准帧数量（不含保活中的无效/未知帧）。

## 与 App 配合

1. 启动本工具（如后台运行，保持进程存活——网页服务与 BLE 广播都在这个进程里）。
2. 手机 App「啵啵贝控制台」→ 底部「连接设备」→ 扫描附近 BLE 设备 → 选择带「疑似啵啵贝」的 `<电脑名>（服务匹配）`（本机为 `DESKTOP-CD2J3GQ`）。
3. 连接并归零后，网页状态会从「等待手机连接」变为「蓝牙已连接」；在 App 的「声控」或「小游戏」中输出强度时，此页会实时显示吮吸/震动/电流。
4. 关闭虚拟外设进程会同时停止 BLE 广播与网页服务；重启后虚拟外设的随机蓝牙地址会变化，手机需要重新扫描选择。

> 本工具仅是测试用虚拟外设，不是真实玩具固件。
