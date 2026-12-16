package io.github.shaonialife.cardeck.legal

/** User-visible disclaimer; keep the repository DISCLAIMER.md and acceptance version in sync. */
internal object DisclaimerContent {
    data class Section(val title: String, val body: String)

    val sections: List<Section> = listOf(
        Section(
            title = "关于 OnceCar",
            body = "OnceCar 是基于开源项目 CarDeck 二次开发的非官方 Android 车联应用，提供无线 CarPlay 兼容连接、车机桌面、地图及应用显示、触摸回传和音频等功能。部分能力依赖设备、系统与车机支持。\n本应用与 Apple Inc.、别克及其他汽车厂商无隶属、授权或认证关系，不是 MFi 认证产品。CarPlay、AirPlay 等商标归其权利人所有，仅用于描述兼容目标。",
        ),
        Section(
            title = "驾驶安全与兼容性",
            body = "请在停车状态下完成配对、授权、调试和设置；驾驶中不得操作手机或进行分散注意力的操作。无线连接可能出现协商失败、断连、黑屏、触控异常、音频或导航中断。不得将本应用用于车辆安全关键功能，或作为唯一导航、仪表及紧急通信手段；请保留原厂功能作为备用。\n当前为开发与适配阶段，重点面向别克 E5 等车机。部分连接已实车测试，但实际表现受手机、车机、Android 版本及网络配置影响，不能保证所有设备和第三方应用的兼容性与稳定性。",
        ),
        Section(
            title = "VPN 共存与连接排障",
            body = "若关闭 VPN 可以连接车机、开启 VPN 后却无法建立 CarPlay 会话，请检查 VPN 是否允许应用使用底层 Wi-Fi 网络。\nsing-box Android 用户：在设置中开启「允许绕过 VPN（Allow Bypass）」，重新启动 VPN 服务后再连接车机。该方法已在别克 E5 实车验证，VPN 开启或关闭均可正常连接，无需额外排除 OnceCar。\n此设置允许支持底层网络选择的应用直接使用网络，可能影响 VPN 的统一流量管控；请按自己的网络安全需求决定是否开启。其他 VPN 或系统版本的表现可能不同，若仍失败，请导出诊断包反馈。",
        ),
        Section(
            title = "权限与本地数据",
            body = "蓝牙、Wi-Fi 及相关附近设备权限用于发现、配对及建立车机连接；Shizuku 提供 shell 权限，用于虚拟屏、触摸注入、窗口状态及必要的系统兼容设置；通知使用权用于媒体信息显示，录屏或音频捕获授权用于相应投屏及声音功能。部分诊断功能可在用户主动操作时读取系统告警和崩溃记录。请按需授权，可在系统设置中撤销；撤销后相关功能可能不可用。\n配对凭据、应用配置和本地日志保存在设备上；本地导出文件位于下载目录，普通运行日志可能包含设备、网络和应用信息，分享前请检查。",
        ),
        Section(
            title = "日志与隐私",
            body = "本公开版本完全离线运行，不含任何网络日志上传服务或远程遥测，仅保留设备本地日志查看与手动导出功能。\n导出的本地日志可能包含设备、网络和应用状态信息，分享给他人或提交公开 Issue 前请先自行检查并移除可识别个人或车辆的敏感信息。",
        ),
        Section(
            title = "使用风险与责任",
            body = "本应用按现状提供，不承诺无缺陷、持续可用、适销性或特定用途适用性。在适用法律允许的范围内，作者和贡献者不对使用或无法使用本应用导致的损失承担责任；本声明不排除依法不得排除的责任，也不限制用户依法享有的权利。如不同意，请放弃使用。",
        ),
        Section(
            title = "开源致谢",
            body = "OnceCar 基于 CarDeck（shaonialife/cardeck）修改，感谢原作者 lizhihua 及贡献者。保留原项目 MIT 许可证和版权声明；第三方组件适用其各自许可证。完整声明及许可见仓库 DISCLAIMER.md、LICENSE。",
        ),
    )
}
