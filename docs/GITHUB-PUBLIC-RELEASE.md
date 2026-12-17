# OnceCar GitHub 公开首版（v1.0.0）发布与 Clean Export 清单

依据 [PROJECT-GOVERNANCE.md](PROJECT-GOVERNANCE.md) 第 2 节「发行边界与日志铁律」，**严禁直接将私有开发仓库推送到公开 GitHub，或直接发布私有自用 APK**。所有公开 GitHub 源码与 Release APK 必须从独立的 **Clean Export（洁净导出树）** 构建，并在发布前逐项通过源码门禁与 APK 产物审计。

---

## 1. 导出前基线确认

- [ ] 私有 `main` 已合入 E5 验证通过的全部功能与音频稳态修复，且私有 CI（单测 + `lintDebug` + `assembleRelease`）全绿。
- [ ] 已确认首个公开版本的语义化版本号（如 `v1.0.0`，`appVersionName = "1.0.0"`）及独立的公开正式签名 keystore（**切勿使用 debug 签名，切勿与私有内测渠道混用或泄露私钥**）。
- [ ] 公开仓库提交作者与提交者邮箱均配置为 GitHub `*@users.noreply.github.com`。

---

## 2. Clean Export 物理移除清单（源码级）

在独立导出目录中，必须**物理删除**以下私有组件与文件（不得仅靠开关隐藏或注释绕过）：

### 2.1 私有日志上传组件（`app/src`）
- 删除实时上报服务与运行时：
  - `app/src/main/java/io/github/shaonialife/cardeck/service/GatewayLogService.kt`
  - `app/src/main/java/io/github/shaonialife/cardeck/gateway/GatewayLogRuntime.kt`
  - `app/src/main/java/io/github/shaonialife/cardeck/gateway/GatewayLogBuffer.kt`
  - `app/src/main/java/io/github/shaonialife/cardeck/gateway/GatewayProbe.kt`
  - `app/src/main/java/io/github/shaonialife/cardeck/gateway/GatewayNetworkRoute.kt`
  - `app/src/main/java/io/github/shaonialife/cardeck/gateway/GatewayIdentity.kt`
  - `app/src/main/java/io/github/shaonialife/cardeck/gateway/GatewayDeviceInfo.kt`
  - `app/src/main/java/io/github/shaonialife/cardeck/gateway/GatewayVehicleIdentity.kt`
  - `app/src/main/java/io/github/shaonialife/cardeck/gateway/UnifiedLogBatch.kt`
  - `app/src/main/java/io/github/shaonialife/cardeck/gateway/PrivateLogWire.kt`
- 清理宿主调用与配置界面：
  - `app/src/main/AndroidManifest.xml`：移除 `GatewayLogService` 注册及相关私有入口 Activity 声明。
  - `app/src/main/java/io/github/shaonialife/cardeck/SenderApp.kt`：移除日志上报启动钩子。
  - `app/src/main/java/io/github/shaonialife/cardeck/EntryConfigActivity.kt`、`config/EntryConfig.kt`、`config/EntryConfigStore.kt`、`res/layout/activity_entry_config.xml`、`res/values/entry_config_strings.xml`：移除在线上传开关、上传服务地址配置与在线上报按钮；**保留本地日志查看与手动导出能力**。
  - `app/src/main/java/io/github/shaonialife/cardeck/gateway/CrashEvidenceSelector.kt`：保留本地诊断/崩溃证据筛选导出逻辑，剥离在线上传引用。
  - `app/src/main/java/io/github/shaonialife/cardeck/legal/DisclaimerContent.kt`：同步为纯公开版口径（仅保留本地日志导出说明，移除私有日志服务描述）。
- 删除对应的私有上传单元测试：
  - `app/src/test/java/io/github/shaonialife/cardeck/config/EntryAddressTest.kt`
  - `app/src/test/java/io/github/shaonialife/cardeck/gateway/GatewayLogBufferVehicleTest.kt`
  - `app/src/test/java/io/github/shaonialife/cardeck/gateway/GatewayProbeTest.kt`
  - `app/src/test/java/io/github/shaonialife/cardeck/gateway/UnifiedLogBatchTest.kt`
  - `app/src/test/java/io/github/shaonialife/cardeck/gateway/LogRedactorTest.kt`（若保留脱敏器，仅留公开占位夹具）

### 2.2 私有更新通道、CI 与运维脚本
- 移除私有更新源与私有地址引用：
  - `app/src/main/java/io/github/shaonialife/cardeck/update/PrivateUpdateFeed.kt`
  - `app/src/main/java/io/github/shaonialife/cardeck/update/GitLabReleaseFeed.kt`
  - `app/src/test/java/io/github/shaonialife/cardeck/update/PrivateUpdateFeedTest.kt`
  - `app/src/test/java/io/github/shaonialife/cardeck/update/GitLabReleaseFeedTest.kt`
  - 清理 `MainActivity.kt`、`UpdateCenterActivity.kt`、`BuickUpdater.kt`、`ExperimentalUpdates.kt` 对私有通道的引用，或切换为纯 GitHub Releases 检查/离线构建模式。
  - `app/build.gradle.kts`：移除私有默认 `CARDECK_UPDATE_BASE_URL`、更新 `appVersionName` 为公开版本号，清理不必要的 `exp` 私有后缀配置。
- 删除私有基础设施与构建发布脚本：
  - `.gitlab-ci.yml`、`ci/`、`AGENTS.md`、`docs/RELEASE-COPY.md`、`tools/release/`
  - 公开仓库 `.github/workflows/` 仅保留通用构建/单测/Lint、发版与 `privacy-guard.yml`。

### 2.3 测试夹具脱敏（`public_repo_guard.py` 零告警）
对以下单元测试中的样例值做标准占位替换（仅改测试输入字符串，不改业务代码行为）：
- 特定车型后缀标识替换为通用占位符（如 `CAR_BT_EXAMPLE`）：
  - `app/src/test/java/io/github/shaonialife/cardeck/bt/CarPlayReconnectBackoffPolicyTest.kt`
  - `app/src/test/java/io/github/shaonialife/cardeck/iap2/Iap2LinkEngineTest.kt`
  - `app/src/test/java/io/github/shaonialife/cardeck/iap2/Iap2SenderSessionTest.kt`
- 非 RFC 5737 样例 IPv4 替换为文档保留网段（如 `192.0.2.x` / `198.51.100.x` / `203.0.113.x`）：
  - `app/src/test/java/io/github/shaonialife/cardeck/net/CarPlaySourceAddressTest.kt`
  - `app/src/test/java/io/github/shaonialife/cardeck/net/CarWifiReconnectPolicyTest.kt`
  - `app/src/test/java/io/github/shaonialife/cardeck/session/SessionStateMachineTest.kt`

---

## 3. 一键 Clean Export 与公开导出树门禁

在私有仓库 `main` 根目录直接执行自动化导出脚本生成独立公开导出树：

```bash
python3 tools/release/export_public_repo.py --output build/public-export/OnceCar-v1.0.0 --version 1.0.0
```

导出脚本会自动执行物理移除、离线 UI/声明重写、测试夹具脱敏、恢复 `gradlew` 可执行位、生成公开 `.github/workflows/{privacy-guard,android-ci,release-apk}.yml`，并默认运行以下全部源码门禁（任一项失败即阻断）：

```bash
# 1. 源码隐私与敏感信息扫描（必须 0 finding）
python3 tools/security/public_repo_guard.py

# 2. 源码日志上传物理移除门禁（必须输出 PUBLIC_NO_LOG_UPLOAD_SOURCE=PASS）
python3 tools/security/public_no_log_upload.py

# 3. 安全脚本自测
python3 -m unittest discover -s tools/security -p 'test_*.py'

# 4. 单元测试、Lint 与正式构建
./gradlew :app:testReleaseUnitTest :app:lintDebug :app:assembleRelease
```

---

## 4. 公开 APK 产物审计与 GitHub 正式签名发版（不可跳过）

源码通过不代表编译产物洁净。公开仓库内置 `.github/workflows/release-apk.yml`（推送 `vMAJOR.MINOR.PATCH` 标签或手动触发），需预先在 GitHub Actions Secrets 配置 4 项独立公开签名参数：
- `RELEASE_KEYSTORE_BASE64`（PKCS12/JKS 密钥库 Base64）
- `RELEASE_KEYSTORE_PASSWORD`
- `RELEASE_KEY_ALIAS`
- `RELEASE_KEY_PASSWORD`

发布流水线会自动完成并强制执行以下四项检查：

1. **签名校验**：
   ```bash
   apksigner verify --verbose --print-certs OnceCar-v1.0.0.apk
   ```
   确认签名主体 **不是** `CN=Android Debug`，记录证书 SHA-256 指纹写入 GitHub Release 说明。
2. **Manifest 与包身份检查**：
   ```bash
   aapt dump badging OnceCar-v1.0.0.apk
   ```
   确认包名（`wiki.once.car`）与版本名正确，且 **不含** `GatewayLogService` 等私有服务组件。
3. **DEX 与资源/Assets 自动化审计**：
   ```bash
   python3 tools/security/audit_public_apk.py OnceCar-v1.0.0.apk
   ```
   扫描 `AndroidManifest.xml`、`resources.arsc`、全部 `classes*.dex` 及 `assets/`，确认零私有上传类、零种子文件、零私有域名及凭据标记（输出 `PUBLIC_APK_AUDIT=PASS`）。
4. **校验和与 Release 说明**：
   - 生成 `OnceCar-v1.0.0.apk.sha256`，与 APK 一同上传。
   - 在 GitHub Release Notes 中附带功能摘要、适用环境（Android 12+ / Shizuku / 别克 E5 已实测）、APK SHA-256 与签名证书 SHA-256 指纹。
