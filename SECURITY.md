# 安全与隐私政策 / Security Policy

本文件规定 OnceCar 在开源协作与公开发布过程中的安全与隐私底线。

## 1. 严禁进入公开仓库或公开 APK 的内容

在任何提交、文档、Issue、PR、Release 说明以及公开发布的 APK 中，严禁包含以下信息：

- **凭据与密钥**：Token、API Key、密码、私钥、签名证书文件（`.jks` / `.p12` / `.keystore` / `.pem` / `.key`）以及 `keystore.properties`。
- **私有基础设施信息**：私有域名、内部服务器/内网 IP 地址、物理存储路径、私有更新源地址及私有部署配置。
- **个人与特定车辆标识**：真实车辆蓝牙名/车机热点 SSID（如含个人车架号或序列号的命名）、VIN、设备真实 MAC 地址、配对二维码、精确家庭/公司位置及未经审查的原始手机调试日志、bugreport 或 HCI 抓包。
- **私有日志上传组件**：GitHub 公开版必须从独立 clean export 构建，**物理移除**所有网络日志上传服务、启动钩子、网络客户端、设置入口与私有配置；不得仅通过隐藏 UI、关闭开关或泛化脱敏替代物理移除。

> 说明：通用协议常量、车型代号（如 `B233`、`Buick-E5`）、RFC 5737 文档网段（`192.0.2.0/24`、`198.51.100.0/24`、`203.0.113.0/24`）以及无个人关联的合成单测夹具不受此限制。

## 2. 贡献者与提交卫生

- **作者邮箱**：向公开 GitHub 提交代码时，请使用 GitHub 提供的 `*@users.noreply.github.com` 隐私邮箱，避免泄露个人或工作邮箱。
- **文档与注释脱敏**：在文档或测试注释中引用车机名称、地址或路径时，统一使用占位符（如 `[CAR_BT_NAME]`、`[IP]`、`[MAC]`、`[PRIVATE_URL]`、`[PRIVATE_PATH]`）。
- **提交信息自查**：静态扫描脚本仅检查当前跟踪文件树，不覆盖提交标题/正文及 Issue/PR 附件，请人工复核后再发布。

## 3. 公开版发布前本地门禁

在执行公开导出与构建前，请在**公开导出目录**运行以下检查，任何一项未通过均禁止发布：

```bash
# 1. 源码树敏感信息与基础设施泄露扫描
python3 tools/security/public_repo_guard.py

# 2. 源码树私有日志上传组件物理移除校验
python3 tools/security/public_no_log_upload.py

# 3. 完整单元测试、Android Lint 与 Release 构建
./gradlew :app:testReleaseUnitTest :app:lintDebug :app:assembleRelease
```

源码预检通过后，还必须对最终编译出的公开 APK 执行 Manifest、DEX、资源与 `assets/` 审计，确保产物中零私有上传类、零私有服务声明、零私有域名及凭据。详见 [docs/GITHUB-PUBLIC-RELEASE.md](docs/GITHUB-PUBLIC-RELEASE.md)。

## 4. 凭据泄露与漏洞响应

- 静态门禁只检查当前文件树，不覆盖历史 Git 对象。若发现真实凭据或私钥曾被意外公开，**首要动作是立即吊销并轮换对应凭据/密钥**，不能仅靠删除当前分支文件了事。
- 发现安全隐患或隐私边界问题时，请优先联系项目维护者私下披露，避免在公开 Issue 中直接贴出可利用细节或敏感数据。
