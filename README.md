# NekoBox + Tsubasa

> **核心版本**：本倉庫的 sing-box 核心已升級至 **v1.14.11**（含 NekoBox 補丁），並集成 tsubasa 協議（引擎 AAR 隨倉庫提供）。
> **構建**：`app/libs/tsubasa-engine.aar` 已隨庫提供；`libcore.aar` 需先執行 `cd libcore && ./build.sh`（需要 Android NDK 與 gomobile-matsuri）生成，再 `./gradlew :app:assembleOssRelease`。
> **CI**：每次推送 `main` 自動構建，產物 `NekoBox-neko.nb4a-arm64`（僅 arm64-v8a，`libcore`/`tsubasa` 引擎均為 arm64）。**包名 `neko.nb4a`**，可與官方 `moe.nb4a` 並存安裝。



## 相关仓库

| 用途 | 仓库 | 下载 / 使用 |
| --- | --- | --- |
| Android 客户端 | [3915610/nekobox-tsubasa](https://github.com/3915610/nekobox-tsubasa) | [下载 APK（Releases）](https://github.com/3915610/nekobox-tsubasa/releases) |
| Windows / macOS 客户端 | [3915610/v2rayN](https://github.com/3915610/v2rayN) | [下载 Windows x64 / macOS ZIP（Releases，macOS 未真机验）](https://github.com/3915610/v2rayN/releases) |
| 服务端协议与一键部署 | [3915610/tsubasa](https://github.com/3915610/tsubasa) | 见下方一键部署命令 |

服务端一键部署（Linux，root 执行）：

```bash
curl -fsSL https://raw.githubusercontent.com/3915610/tsubasa/main/deploy/install.sh | sudo bash -s --
```

部署完成后把输出的 `tsubasa://import/v1/…` 导入链接粘贴到 Android、Windows 或 macOS 客户端即可。

NekoBox + Tsubasa 是支持 Tsubasa 协议的 Android 客户端，可在同一节点列表中管理和切换 Tsubasa 与 sing-box 节点。

**[下载 Android APK：3915610/nekobox-tsubasa Releases](https://github.com/3915610/nekobox-tsubasa/releases)** · **[服务端部署脚本：3915610/tsubasa](https://github.com/3915610/tsubasa)**

在 Linux **服务端**执行一键部署命令，完成后将输出的导入链接复制到客户端：

```bash
curl -fsSL https://raw.githubusercontent.com/3915610/tsubasa/main/deploy/install.sh | sudo bash -s --
```

## 特性速览

- **节点接入**：支持链接导入和手动添加。Tsubasa 使用独立引擎建立 UDP 隧道，支持 FEC 前向纠错、Obfs 混淆和 1–16 条路径。
- **流量接入**：可通过 Android VPN 接入，使用分应用代理选择哪些应用走隧道，也可为应用单独设置本地 SOCKS5 / HTTP 代理。
- **端口跳跃**：按设定间隔轮换新会话的握手端口，先建立新会话，再排空旧会话。
- **连接状态**：通知栏显示隧道速率和累计流量，节点列表显示流量统计；连接后可在界面底部测试延迟。

## 下载与安装

从 [Releases](https://github.com/3915610/nekobox-tsubasa/releases) 下载最新 APK。当前版本为 **`v1.4.2-tsubasa.15`**（`versionCode 250`），仅支持 `arm64-v8a`，包名为 `moe.nb4a`。APK 内置 `geosite` 和 `geoip` 规则集。

- **首次安装**：确认设备支持 `arm64-v8a`，下载并安装 APK。
- **从官方版迁移**：本项目使用自签名，不能覆盖官方版。请先在官方版导出备份并确认文件已保存，再卸载官方版、安装本版并导入备份。
- **从本项目旧版升级**：直接覆盖安装，无需卸载。

## 快速开始

1. **导入节点**：复制服务端输出的整条 `tsubasa://import/v1/<Base64URL 编码的 JSON>` 链接，在客户端粘贴导入。也可手动新建 Tsubasa 节点，按服务端配置填写地址、端口、密码和 Obfs 等参数。
2. **启动连接**：选中节点并启动 VPN。若只需部分应用走隧道，使用分应用代理设置。
3. **验证连接**：连接后使用界面底部的延迟测试，在通知栏查看隧道速率。需要本地代理的应用可使用 `127.0.0.1:2080`；SOCKS5 和 HTTP 共用端口，实际端口以客户端设置为准。

## 端口跳跃

`Port Range` 决定**跳到哪里**，`Port Hop Seconds` 决定**多久跳一次**。只填端口段不会启用跳跃；间隔为 `0` 时关闭，启用时至少为 `5` 秒。

例如，将端口段设为 `15300-15307`、间隔设为 `30`。客户端每 30 秒将**新会话的握手目的端口**推进到下一个端口，到段尾后回到段首。**从 versionCode 250 起，到点即跳，空闲时也跳。** 切换时先建立新会话，再排空旧会话（make-before-break），已有数据流不会因正常轮换而中断。

| 用法 | 客户端填写 | 服务端配合 |
| --- | --- | --- |
| 固定单端口 | 端口填服务端入口；端口段留空，间隔填 `0` | 监听该 UDP 端口 |
| 小段跳跃 | 可在端口字段直接填 `15300-15307`，保存时自动拆分；另填间隔，如 `30` | 逐口监听并放行 `15300-15307/UDP` |
| 大段跳跃 | 按部署结果填入口端口，`Port Range` 填 `30000-50000`，间隔如 `30` | 单口监听，用 iptables `REDIRECT` 将整段 UDP 转到入口，并在云安全组放行 |

**两端都要配置。** 客户端填写端口段不会让服务端自动监听；段内端口如果既未监听，也未重定向到入口，该端口上的握手就不会被接收。

## 节点与导入参数

导入链接中 `/v1/` 之后是经 Base64URL 编码的 JSON。链接含节点密码，请按凭据保管。

| 节点字段 | JSON 字段 | 填写说明 |
| --- | --- | --- |
| 格式版本 | `v` | v1 链接填整数 `1` |
| 节点名称 | `name` | 在列表中显示的名称 |
| 服务器、端口 | `servers` | 字符串数组，如 `["example.com:15300"]`；首项也可写成 `host:起-止` |
| 密码 | `password` | 与服务端一致 |
| FEC | `fec` | 布尔值，控制前向纠错 |
| Obfs | `obfs` | 布尔值，须与服务端的混淆设置一致 |
| Paths | `paths` | 路径数，整数 `1`–`16`；单路径也可跳跃 |
| Port Range | `portRange` | 字符串，格式为 `起-止`，如 `15300-15307` |
| Port Hop Seconds | `portHopSeconds` | 整数秒；`0` 关闭，启用时至少为 `5` |

## 已知限制

- **路由**：Tsubasa（tu）节点是全流量隧道，进入 VPN 的流量不经过 sing-box 路由，因此规则分流和链式代理不起作用。分应用代理仍然有效：它控制的是哪些应用进入 VPN。
- **本地代理**：隧道本身使用 UDP，但本地 SOCKS5 / HTTP 代理不支持 UDP 转发。
- **统计与测试**：不显示直连速率，不支持 TCP ping。请使用通知栏的隧道速率、节点列表流量统计和连接后的底部延迟测试。
- **跳跃范围**：跳跃不能解决整个 IP 或整段 UDP 被限速的问题，也不能保证首次连接在入口不可达时成功。

## 日志排查

1. 将日志级别设为 **`debug`**，然后重连；设为 `none` 时日志页为空白。
2. 在 `config` 行核对实际生效的 `portRange` 和 `portHopSeconds`，等待一个跳跃间隔，再看 `port hop` 行记录的端口变化。
3. 若端口在推进但连接不稳，结合 `loss`、`rtt`、`fec` 数值检查链路，并核对服务端监听、重定向和云安全组。服务端可加 `-v` 查看会话日志。

服务端重启后，客户端的 silent 检测可触发重连。恢复会话不沿用旧 FEC / rate 状态，并重发 keepalive / Tell，以降低握手成功但数据传输未恢复的风险。

## 反馈

请到 [客户端 Issues](https://github.com/3915610/nekobox-tsubasa/issues) 提交问题，注明版本、端口模式和相关日志片段。请勿公开真实节点地址、密码或完整导入链接。

许可证：客户端采用 GPL-3.0；Tsubasa 引擎采用 PolyForm Noncommercial，商用需另获授权。
