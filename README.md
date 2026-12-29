# creater

Android 个人助手，使用 Kotlin 和 Jetpack Compose 构建。应用支持对话、应用启动、天气与闹钟、MCP 只读工具，以及高德公交方案查询和本机追问。

## 开发分支中的高德打车询价

在首页进入「打车询价」，用独立的高德 Web 服务 Key 核对工具。可以直接填城市和地点，或发送「从北京市北邮西门到北京市北京南站，打车多少钱？」。该功能只查预估价，保留原地图授权，不下单。详见[配置说明](android-agent/README.md)。离线演练使用模拟报价，实际可用性仍需用本人的服务凭据验证。

## 快速开始

1. 安装 JDK 21、Android SDK Platform 35 和 Build Tools 35.0.0。
2. 在 Android Studio 打开 `android-agent`，或设置 `ANDROID_HOME` 指向 Android SDK。也可在 `android-agent/local.properties` 中设置 `sdk.dir`。
3. 在 Windows PowerShell 执行以下命令。首次构建需要下载 Gradle 和依赖。

```powershell
Set-Location android-agent
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug
```

macOS 和 Linux 可在 `android-agent` 目录执行 `./gradlew :app:testDebugUnitTest :app:assembleDebug`。调试包位于 `app/build/outputs/apk/debug/app-debug.apk`，最低支持 Android 11。

## 配置与测试

- 可先使用应用内的「离线演示」。真实聊天需要在手机「设置」中单独配置模型。
- 在「能力」中添加并检查 MCP 服务，逐项核对接收方和权限。免确认默认关闭。地图查询可能消耗服务配额。
- 常规单元测试使用模拟数据。真机、在线验证和个人签名流程需要另行配置。请勿把服务凭据、手机数据或签名材料提交到仓库。
- VS Code 的手机与模拟器任务依赖本地 SDK 和安装包目录。首次构建请使用上面的 Gradle 命令。

## 项目资料

- [应用使用与开发说明](android-agent/README.md)
- [产品需求](output/docs/安卓个人Agent-PRD-v0.2.md)
- [只读工具免确认需求与验收](output/docs/安卓个人Agent-v0.5.9-只读免确认需求补充.md)
- [测试代码](android-agent/app/src/test/kotlin/cn/seventzs/agent)
- [模拟器验收](android-agent/app/src/androidTest/kotlin/cn/seventzs/agent/qa)
- [许可与来源](android-agent/LICENSE) · [小满许可副本](android-agent/app/src/main/assets/Xiaoman-LICENSE.txt)
