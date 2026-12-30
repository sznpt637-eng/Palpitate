# Palpitate · 安卓个人助手

用中文查询路线、比较公交方案，再根据到达时刻倒推出门和起床时间。确认后，可以把闹钟请求交给 Android 系统时钟。应用也支持聊天、天气、打开本机应用和网页搜索。模型与远程工具由使用者自行配置。

[产品需求与验收](docs/PRD.md) · [手机配置与开发指南](android-agent/README.md) · [单元测试](android-agent/app/src/test/kotlin/cn/seventzs/agent) · [模拟器测试](android-agent/app/src/androidTest/kotlin/cn/seventzs/agent/qa)

## 选哪个版本

| 分支 | 版本 | 适合做什么 |
| --- | --- | --- |
| [main](https://github.com/sznpt637-eng/Palpitate/tree/main) | 0.5.9 | 使用地图、方案追问、闹钟和可选的只读工具免确认 |
| [feature/amap-ride-quotes](https://github.com/sznpt637-eng/Palpitate/tree/feature/amap-ride-quotes) | 0.6.0 | 在上述功能上试用独立的高德打车询价。已用模拟报价验证，真实服务与真机待验收 |

手机上显示的应用名为「个人助手」，签名包文件名沿用 `SeventAgent`。两个版本都不代叫车、下单或付款。仓库提供源码，不含个人签名、API Key 或预编译 APK。

## 从源码运行

本项目使用 JDK 21、Android SDK Platform 35 和 Build Tools 35.0.0 验证构建。设置 `ANDROID_HOME`，或用 Android Studio 打开 `android-agent` 并配置 SDK。最低运行版本为 Android 11。

用 `git clone https://github.com/sznpt637-eng/Palpitate.git` 下载源码，在仓库根目录打开 PowerShell。默认使用主分支。若要体验打车询价，先执行 `git switch feature/amap-ride-quotes`。首次构建需要下载依赖。

```powershell
Set-Location android-agent
.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest
```

macOS / Linux 在 `android-agent` 目录执行 `./gradlew :app:assembleDebug :app:testDebugUnitTest`。构建完成后用 Android Studio 运行，或将 `app/build/outputs/apk/debug/app-debug.apk` 安装到测试设备。已有个人签名版的手机请先看[安装注意事项](android-agent/README.md#安装与升级)。

## 第一次体验

**没有密钥**时，打开「离线演示 → 运行示例」。可以单步查看虚拟页面、报价和选择依据，整个演示不调用线上服务。它与开发分支的「打车询价」是两个入口。

**想查一次地铁**时，先在「设置」检查对话和工具调用，再在「能力」添加高德地图，授权地点查询和公交规划。按下面的顺序试一次。

| 你输入或点击 | 应当看到 |
| --- | --- |
| 从北邮西门到北京南站，坐地铁要多久？ | 默认逐次核对接收方与参数。返回多条方案时可查看实际交通方式。 |
| 问「方案一具体是什么呢？」 | 在当前方案中查看能识别的线路、站点和步行信息。打开「查看进度」，核对追问前后的请求数没有增加。 |
| 选定合适的方案 → 倒推时间 | 填写目标日期、时刻、提前量和准备时间。手机计算出发与起床时间，设置闹钟需要另行确认。 |

联网查询可能消耗模型或工具配额。请在手机设置页填写对应凭据，避免把密钥、私人行程、设备标识或未脱敏日志提交到 Git。

## 参与开发

先在 [PRD 验收表](docs/PRD.md#验收用例) 找到受影响的场景，补充回归用例，再按[开发指南](android-agent/README.md#构建与回归)运行测试。提交时说明测试分支、数据来源和未验证项，区分模拟结果与真实服务结果。

项目使用 Kotlin 和 Jetpack Compose。许可与来源见 [MIT 许可](android-agent/LICENSE) 和[小满许可副本](android-agent/app/src/main/assets/Xiaoman-LICENSE.txt)。
