# 个人助手使用与开发指南

[返回项目首页](../README.md) · [产品需求与验收](../docs/PRD.md) · [构建与回归](#构建与回归) · [安装与升级](#安装与升级)

## 手机上先配什么

| 目标 | 最少准备 | 如何确认已就绪 |
| --- | --- | --- |
| 体验流程 | 无需账号或密钥 | 「离线演示 → 运行示例」能看到虚拟报价和执行记录 |
| 普通对话 | 模型地址、名称和对应的 Key | 「检查对话」成功后保存 |
| 查询地铁或网页 | 支持工具调用的模型、一个已连接的通用 MCP 服务及对应工具授权 | 「检查工具调用」通过，服务显示已启用所需工具 |
| 高德打车询价 | 仅 0.6.0，独立的打车 Web 服务 Key | 在「打车询价」检查规划工具。专用询价流程不依赖聊天模型 |

### 模型与对话

1. 点首页齿轮。首次安装预设北邮网关 `https://myai.bupt.edu.cn/llm-gw/v1` 和 `deepseek-v4-flash`。也可以填写自己能访问的兼容模型服务。使用 HTTPS 基址，不附加 `/chat/completions`，客户端会自动拼接。
2. 填写与该地址匹配的模型名称和密钥。修改服务地址会清空对应密钥输入。点「检查对话」和「检查工具调用」分别验证，每次检查各请求一次模型，可能计费。点「保存并返回」才会保存。
3. 「连续聊天」默认关闭。开启后，普通闲聊最多携带最近四轮问答，每条保留前 500 个字符。「忘记聊天上下文」清空这份记忆，页面已有消息仍可见。路线任务另有上下文，点「结束查询」结束本次行程。

### 地图、搜索与自定义 MCP

MCP 是助手获取远程工具清单并调用工具的协议。点首页「添加 MCP」，或从顶部「能力」进入。选择服务后点「检查并获取工具」。这一步需要网络，只检查工具清单，不发送路线或搜索问题。

| 选项 | 如何填写 | 先核对哪些工具 |
| --- | --- | --- |
| 高德地图 | 「选用高德」后填写[高德 Web 服务 Key](https://lbs.amap.com/api/mcp-server/create-project-and-key)。预设地址为 `https://mcp.amap.com/mcp` | 地名转坐标可用 `maps_geo` 或地点搜索。地铁需公交规划 `maps_direction_transit_integrated` 或 `maps_direction_transit`，以实际清单为准。 |
| Exa 网页搜索 | 「选用 Exa」使用 `https://mcp.exa.ai/mcp`，预设不填 Exa 密钥，可能限流 | 先看 `web_search_exa`，用公开关键词试查。 |
| 自定义 MCP | 填服务名称和 HTTPS Streamable HTTP 地址。认证可选无认证、Bearer 或 `key` 参数，凭据单独填写 | 核对提供方、功能与字段。不要粘贴本地启动命令、整份 JSON、模型接口地址或带查询串的 URL。 |

**连接后仍需授权。** 找到工具卡片，点「核对权限」，核实域名与发送字段后再勾选并点「授权只读查询」。首次建议保持逐次确认。只对可信且服务端权限合适的服务开启「只读工具免确认」。开关仅覆盖当时已授权的可用项，关掉后保留工具授权。免确认仍会发送参数并可能产生费用。

**重启与切换。** 冷启动出现「待刷新」时，点首页「刷新高德工具」或能力页「刷新工具」。同一服务只恢复仍匹配的授权。可保存多个通用服务，同时启用一个。要从 Exa 切回高德，用「能力 → 切换服务 → 切换并检查」。切换成功后需重新授权，原有凭据仍保留。切换、刷新或更改权限前先完成当前任务。

## 路线与闹钟

1. 发送「查地铁路线」，依次补充起点和终点，再核对草稿并发送。也可点「查询路程」，把示例改成自己的行程。助手不会自动读取当前位置。
2. 以「从北邮西门到北京南站，坐地铁要多久？」为例，模型可能先两次查询地点再查公交规划。逐次确认时，检查每张卡的域名、城市和方向，再点「允许本次查询」。可以展开「查看发送参数与结果」。
3. 有多条方案时，先点「查看方案详情」或问「哪些含地铁」「比较方案一和三」。预览不改选。只有明确选择的方案才用于时间计算。点「查看进度」可比较本机追问前后的请求数。
4. 点「倒推时间」，填日期、目标时刻、提前量和准备时间，再点「按参考耗时计算」。只调整提前量或准备时间可用「修改时间」。路线参考值有效期为 15 分钟，不能预测明天的实际班次。
5. 点「准备这个闹钟」并再次核对日期和时区。「确认并发送到时钟」可能立即启用闹钟，请到系统时钟核实。改选路线不会删除已保存的系统闹钟。

## 高德打车询价

仅 [0.6.0 开发分支](https://github.com/sznpt637-eng/Palpitate/tree/feature/amap-ride-quotes)提供。以下是接入步骤，实际账号权限、可用车型及价格格式仍需在线验证。

1. 打开「打车询价」，填写独立的高德 Web 服务 Key。不要复用地图、天气或模型密钥。点「检查工具并保存」，重启后点「刷新询价工具」。检查时不提交地点。
2. 填写起终点城市和具体地点，或从聊天输入「从北京市北邮西门到北京市北京南站，打车多少钱？」。核对后点「仅查预估价」。若要求选点，补全校区、门或站口再查。
3. 专用入口只允许 `mcp.amap.com/rest/amap_car/dev/mcp` 的 `get_taxi_service`。请求包含城市、地点、客户端名称和适用的空偏好字段。报价按下限排列，不代表其他平台价格。
4. 「完整询价免确认」与地图开关独立，默认关闭。它只适用于地点和城市明确、符合简单句式的即时同城询价。「管理询价 → 清除打车配置」保留原地图连接和授权。此入口不会下单或付款。

## 其他入口

- **本机应用**　点「本机应用」选择目标，核对应用后确认打开。无法找到应用时先确认安装版本、手机用户空间和助手内的抖音开关。
- **天气**　默认优先尝试小米天气，无法取得有效数据时使用 Open-Meteo。选择「仅小米天气」不会使用网络预报兜底。高德天气在「设置」单独填写，不能代替地图 MCP 授权。天气与地名数据来源包括 [Open-Meteo](https://open-meteo.com/) 和 [GeoNames](https://www.geonames.org/)，见 [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/)。
- **语义实验**　用本地规则查看意图和条件，候选报价为虚构数据。「设置」中的可选视觉模型只在点「发送示例图并校验」时接收应用生成的测试图片，可能产生费用。
- **设备联调**　练习页使用自有控件。外部应用单次读价需要单独开启无障碍服务、选择目标，并在 90 秒内点「读取金额」。地图和打车 MCP 查询不要求无障碍权限。

## 故障定位

| 现象 | 先检查什么 |
| --- | --- |
| 对话成功但查询失败 | 单独检查工具调用。确认模型与接口兼容，HTTP 200 也可能没有有效工具提案。 |
| 已连接但没有可用路线工具 | 核对当前服务是否为高德、是否待刷新，以及地点查询与公交规划是否分别授权。首页的工具总数不能证明这两项齐全。 |
| 重试时担心重复计费 | 「重试模型」继续模型判断。「重新核对这一步」重新展示失败的工具提案。免确认下「重试这一步」会直接重发失败步骤，先核对「查看进度」。 |
| 方案失效或无法继续算时间 | 检查是否已过 15 分钟、时区变化、改选或撤权。需要时重新查询，不用旧卡继续。 |
| 设置页投屏黑屏 | 凭据输入页启用了防截屏保护，直接在手机填写。不要在聊天、截图、日志或 Git 中留下密钥。 |
| 打车入口不存在 | 查看「设置」页底部版本。主分支支持地图路线和离线比价演示，开发分支另有专用询价页。 |

## 构建与回归

以下 PowerShell 命令均在 `android-agent` 目录执行。使用 JDK 21 和仓库自带的 Gradle Wrapper。通过 `ANDROID_HOME` 或本目录的 `local.properties` 指定 SDK，安装 Platform 35 和 Build Tools 35.0.0。

```powershell
.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest :app:testReleaseUnitTest :app:lintRelease :app:offlineDemo
```

- Debug APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。测试报告在 `app/build/reports/tests/`，静态检查见 `app/build/reports/lint-results-release.html`。浏览器可打开 `app/build/reports/demo/index.html` 查看离线演示。
- 首次构建和 Robolectric 测试可能下载依赖。缓存齐全后可加 `--offline`。常规测试排除 `LiveCheck`。显式传入 `-PliveCheck=exa`、`-PliveCheck=weather` 或执行 `check-live.ps1` 会请求真实服务，Gradle 的 `--offline` 不会拦截这些请求。
- 复测时记录提交号、APK SHA-256、设备或模拟器、输入与预期、实际结果、请求计数和失败步骤。不要把模拟报价或旧版本结果当作当前真机验收。

### 模拟器端到端测试

以下脚本适用于 Windows 专用测试环境。仓库根目录需要本地 `.android-sdk`，含平台工具、模拟器及 Android 14 的 `default/x86_64` 镜像。脚本使用 `Sevent05QA` 和端口 5582。只用空白测试配置，不填个人凭据。

```powershell
.\release.ps1 -WithEmulatorTests
.\start-offline-avd.ps1
$version = (Select-String -Path .\app\build.gradle.kts -Pattern 'versionName\s*=\s*"([^"]+)"').Matches[0].Groups[1].Value
.\offline-pilot.ps1 -Apk ".\dist\SeventAgent-v$version.apk"
```

发布脚本会在本机生成或复用个人签名材料。测试脚本安装候选 APK 和单独的测试包，通过模拟模型与工具检查 UI，执行后移除测试包。核对 `app/build/pilot-results/` 下的 `instrumentation.txt`、`trace.json` 和截图。普通「离线演示」不需要这套环境。

## 安装与升级

Debug 包和个人签名包共用 `cn.seventzs.agent`。签名不一致时不要为覆盖安装而卸载原应用，先用独立模拟器或找到相同签名的安装包。仓库不含原签名私钥。

Windows 真机脚本使用仓库根目录的 `.android-sdk` 和 `apk`。以下命令会构建个人签名包，列出设备，最后需要本人选择要更新的设备。若 `apk` 中已有同名验收包，请先保留副本。仅在准备好安装时执行。

```powershell
.\release.ps1 -Output (Join-Path (Get-Location).Path '..\apk')
.\phone.ps1 -Action Check
.\phone.ps1 -Action Install -Candidate
```

**注意保留 `-Candidate`。** 当前 VS Code 的「安装到真机并启动」任务和不带这一参数的安装命令仍选择旧包。只想看连接状态时，单独运行 `.\phone.ps1 -Action Check`。`usb-amap.py` 仅支持指定签名与校验值的地图导入，不适用于任意自行编译的 APK 或打车凭据。

## 从哪里看代码

| 要修改的行为 | 从这里开始 |
| --- | --- |
| 首页、任务分流与本次上下文 | [MainActivity.kt](app/src/main/kotlin/cn/seventzs/agent/MainActivity.kt)、[Agent.kt](app/src/main/kotlin/cn/seventzs/agent/Agent.kt) |
| 模型配置和请求 | [Settings.kt](app/src/main/kotlin/cn/seventzs/agent/Settings.kt)、[OpenAiCompatibleClient.kt](app/src/main/kotlin/dev/xiaoman/llm/OpenAiCompatibleClient.kt) |
| 服务发现、授权和调用 | [Transport.kt](app/src/main/kotlin/cn/seventzs/agent/mcp/Transport.kt)、[Directory.kt](app/src/main/kotlin/cn/seventzs/agent/mcp/Directory.kt)、[参数校验](app/src/main/kotlin/cn/seventzs/agent/mcp/DirectoryArguments.kt) |
| 追问与路线方案 | [短句追问](app/src/main/kotlin/cn/seventzs/agent/RouteClarification.kt)、[公交解析](app/src/main/kotlin/cn/seventzs/agent/AmapTransit.kt)、[本地问答](app/src/main/kotlin/cn/seventzs/agent/TransitQuestions.kt) |
| 计算、重试和系统交接 | [DurationPlan.kt](app/src/main/kotlin/cn/seventzs/agent/DurationPlan.kt)、[JourneyPlanner.kt](app/src/main/kotlin/cn/seventzs/agent/JourneyPlanner.kt)、[时钟接口](app/src/main/kotlin/dev/xiaoman/hands/AppLinks.kt) |
| 0.6.0 询价 | 开发分支的 [mcp 目录](https://github.com/sznpt637-eng/Palpitate/tree/feature/amap-ride-quotes/android-agent/app/src/main/kotlin/cn/seventzs/agent/mcp) 中，`RideIntent` 识别问法，`RideDesk` 管理会话，`RideContract` 核对工具，`RideOutcome` 解析金额。 |

### 接入限制

- 通用 MCP 连接器支持协议版本 `2025-11-25`、`2025-06-18` 和 `2025-03-26`。只处理前台请求，支持 JSON 和通过 SSE 返回的单次结果，不启动本地进程或后台订阅。
- 工具参数限于扁平对象中的字符串、数值、布尔值和受支持的字段约束。最多授权 64 个工具，名称、说明与参数定义合计最多 65,536 个字符。
- 每次输入或手动重试最多连续判断 6 轮。路线模型单轮上限为 45 秒，普通对话和单次 MCP 请求各为 15 秒。会话失效或工具定义变化后先刷新清单，再检查权限。
