# OnceCar

面向未 root Android 手机的非官方无线车联（CarPlay 发送端）应用。

OnceCar 基于开源项目 [CarDeck](https://github.com/shaonialife/cardeck) 二次开发，在保留原有无线 CarPlay 协议与隐形虚拟屏架构的基础上，针对**别克 E5（B233）**等无线 CarPlay 车机完成了深度的连接握手、长途音频时钟同步、车机触控与物理按键、UCAR 启动以及深色仪表盘界面适配。

> [!WARNING]
> **安全与非官方声明**：本应用与 Apple Inc.、别克（Buick）及其他汽车厂商无任何隶属、授权或认证关系，不是 MFi 认证产品。**请仅在车辆完全停稳后进行配对、授权与设置**，切勿在行驶中操作手机，也不要将本应用作为唯一导航或车辆安全关键功能。完整条款见 [DISCLAIMER.md](DISCLAIMER.md)。

---

## 核心特性

### 1. 无线连接与车机协议兼容
- **蓝牙 iAP2 + Wi-Fi 热点 + AirPlay 完整链路**：自动完成蓝牙握手、车机热点入网与 AirPlay 音视频会话建立。
- **别克 E5（B233）深度适配**：支持 B233 特定 MFi / Wi-Fi 协商、DETECT 断连重置恢复、连接退避防死循环，以及 IPv6/物理网卡优先路由。
- **VPN 共存**：支持在开启 `sing-box` 等 Android VPN 的情况下稳定建链（见下方「VPN 共存与排障」）。

### 2. 隐形虚拟屏与车机桌面
- **免 root 虚拟屏架构**：通过 Shizuku（shell 权限）创建车机专属虚拟屏，支持熄屏运行与锁屏常亮。
- **深色仪表盘首页**：连上默认进入「左侧导航地图 + 右侧音乐/封面」分屏仪表盘，手机端采用纯黑 OLED 界面，车机端采用深色玻璃风格。
- **通用 UCAR 与独立 DPI**：支持 UCAR 车联模式优先发现与启动，支持按应用独立调节显示密度（DPI），改善音乐/导航类应用在宽屏车机上的排版比例。
- **触控与原车按键回传**：支持多指缩放触控、车机旋钮导航与方向盘物理媒体键（切歌、播放/暂停）回传；360 环视或切回原车界面再切入 CarPlay 时自动补发视频关键帧，减少黑屏等待。

### 3. 长途稳态音频与媒体信息
- **长途防杂音与防无声**：基于车机 `/feedback` 64 位 `rxTs` 消除快照锯齿并实时计算缓冲漂移，配合 `±300 ppm` 无感流式微重采样、节拍器晶振微差吸收与 `-1.4 dB` 防削波余量，缓解长途播放时钟漂移导致的电流声。
- **突发丢帧快速自愈**：采集端支持分片自动拼帧与 ≥16 帧缓冲扩容；遭遇系统调度抖动导致大漂移欠载时触发分段应急快追与静音间隙快追，在不触发音频流重置的前提下快速恢复出声。
- **断开防外放漏音**：断开车机连接前自动向手机播放器下发 `PAUSE` 并短暂延迟恢复手机媒体音量，避免断开瞬间手机扬声器突然外放。
- **实时媒体与封面同步**：支持 iAP2 实时 NowPlaying 曲目、播放进度与专辑封面传输，兼容 QQ 音乐等播放器占位封面异步刷新。

### 4. 本地诊断与隐私边界
- **公开版完全离线**：GitHub 公开版仅保留本地日志查看与按需诊断导出功能，**物理移除**全部网络日志上报组件、私有接口地址与私有凭据。

---

## 系统要求

| 项目 | 要求 |
| --- | --- |
| 手机系统 | Android 12 及以上（`minSdk 31`，目标 `compileSdk 34`） |
| 权限组件 | [Shizuku](https://shizuku.rikka.app/)（无线调试激活即可，无需 root） |
| 常用权限 | 蓝牙 / 附近设备、Wi-Fi、通知使用权（读取媒体信息）、录屏与播放音频捕获授权 |
| 已重点实车验证车型 | 别克 E5（B233 无线 CarPlay 车机）；其他支持无线 CarPlay 的车机可自行测试 |

---

## 快速上手

1. **安装并启动 Shizuku**
   - 在手机上安装 Shizuku，按其指引通过「开发者选项 → 无线调试」启动服务。
   - 打开 OnceCar，在首页连接准备清单中授予 Shizuku 权限及蓝牙、Wi-Fi、通知使用权。
2. **手机与车机蓝牙配对**
   - 确保车辆处于驻车状态，先在系统蓝牙中完成手机与车机的基础配对，并在车机侧确认开启无线 CarPlay 功能。
3. **启动连接**
   - 在 OnceCar 首页点击启动连接，按系统提示允许加入车机热点及音频/录屏捕获授权。
   - 建链完成后，车机将自动切入 OnceCar 仪表盘首页。
4. **按需自定义**
   - 可在设置页配置默认导航地图、应用列表、UCAR 优先启动、单应用 DPI 以及桌面壁纸。

---

## VPN 共存与常见问题排障

### 开启 VPN 后无法连接车机
若关闭 VPN 可正常连上车机、开启 VPN 后无法建立 AirPlay/CarPlay 会话，通常是 VPN 拦截了底层车机热点路由：

- **sing-box Android 用户**：在 sing-box 设置中开启 **「允许绕过 VPN（Allow Bypass）」**，重启 VPN 服务后再连接车机即可（已在别克 E5 实车验证，VPN 开关均可正常连接，无需单独排除 OnceCar）。
- **注意事项**：开启 Allow Bypass 会允许显式绑定底层网络的应用绕过 VPN，请结合自身网络安全策略决定是否启用。其他代理客户端请查找类似「允许绕过 VPN / 放行局域网与指定网络绑定」选项。

### 安装更新或卸载后提示弹窗卡住 / 残留虚拟屏
- 会话进行中直接覆盖安装 APK 时，系统安装确认弹窗可能会落到车机虚拟屏导致看不到。请先断开连接并完全退出 OnceCar，保持手机亮屏后再安装。
- 若卸载后仍有虚拟屏残留，可在 Shizuku 中重启服务或通过 `adb shell` 结束残留的 `:car_input` 进程后再重新安装。

### 音频无声或媒体信息不显示
- 确认已授予「通知使用权」（用于同步曲目、进度和封面）并在连接时允许音频捕获授权。
- 若仍异常，可在应用内导出本地日志（保存至系统下载目录），**自行检查并移除个人/设备敏感信息后**再提交 Issue 反馈。

---

## 从源码构建

环境要求：**JDK 17**、**Android SDK 34**（Build-Tools `34.0.0`）。

```bash
# 1. 运行单元测试
./gradlew :app:testReleaseUnitTest

# 2. 运行 Android Lint 检查
./gradlew :app:lintDebug

# 3. 构建 Release APK
./gradlew :app:assembleRelease
```

### 正式签名配置
- 仓库默认不包含任何签名私钥。若根目录下没有 `keystore.properties`，`assembleRelease` 会自动回退为 debug 签名以便本地测试。
- 准备正式发布时，请复制 [keystore.properties.example](keystore.properties.example) 为 `keystore.properties`（已在 `.gitignore` 中忽略）并填入你自己的密钥库路径、别名与口令。
- **签名不可逆**：首次公开分发即应使用长期妥善保管的正式 keystore，否则后续版本无法覆盖升级。

---

## 发行渠道与文档导航

| 文档 | 说明 |
| --- | --- |
| [DISCLAIMER.md](DISCLAIMER.md) | 完整使用声明、驾驶安全提示、权限与隐私说明 |
| [SECURITY.md](SECURITY.md) | 公开仓库安全政策、隐私红线与敏感信息防护 |
| [docs/README.md](docs/README.md) | 项目文档总目录（规范、协议笔记与历史归档分层） |
| [docs/GITHUB-PUBLIC-RELEASE.md](docs/GITHUB-PUBLIC-RELEASE.md) | GitHub 首版（clean export）剥离清单、构建与 APK 审计门禁 |
| [docs/PROJECT-GOVERNANCE.md](docs/PROJECT-GOVERNANCE.md) | 项目协作、分支角色与双渠道发行边界规范 |
| [docs/PROTOCOL-NOTES.md](docs/PROTOCOL-NOTES.md) | 无线 CarPlay / iAP2 / AirPlay 协议实现参考笔记 |

**双渠道隔离原则**：GitHub 公开版必须经由独立 clean export 构建，物理移除全部私有日志上报、私有更新源与私有配置并通过源码及 APK 审计门禁后方可发布；私有自用渠道的构建产物、签名与更新索引与公开版严格隔离。

---

## 开源许可与致谢

- OnceCar 基于 [CarDeck](https://github.com/shaonialife/cardeck) 二次开发，衷心感谢原作者 `lizhihua` 及所有社区贡献者。
- 本项目沿用原项目 **MIT License**，详见 [LICENSE](LICENSE)；第三方依赖库分别遵循其各自开源协议。
- 文中提及的 Apple、CarPlay、AirPlay、Buick、UCAR 等名称与商标均归其各自权利人所有，仅用于客观描述兼容目标，不代表任何官方背书或合作关系。

---

<a id="sponsor"></a>

## 赞赏与支持

OnceCar 完全免费开源（MIT License），所有功能均无付费限制。如果这个项目对你有帮助，欢迎请作者喝杯咖啡，感谢你的支持：

<table>
  <tr>
    <td align="center" valign="middle">
      <img src="docs/assets/donate-wechat.jpg" alt="微信赞赏码" width="220" /><br />
      <b>微信支付</b>
    </td>
    <td align="center" valign="middle">
      <img src="docs/assets/donate-alipay.jpg" alt="支付宝收款码" width="220" /><br />
      <b>支付宝</b>
    </td>
  </tr>
</table>
