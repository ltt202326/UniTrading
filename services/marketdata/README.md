# UniTrading 行情分发 · 第 1～3 步

这个 Go 模块使用模拟成交，在本地验证逐笔与时间 K 线共用同一份输入。可单独启动 WSS 服务。没有真实行情、经纪商凭证或订单接口，桌面和移动端仍按原方式运行。

## 本地验证

在本目录用 Go 1.22 或更新版本运行以下命令。

```sh
go test -v ./...
go vet ./...
go test -race ./...
```

最后一项需要支持 race 的平台和 C 工具链。

## 模拟行情 WSS

先运行 `bash verify-mock.sh`。脚本需要 Go、JDK 21（含 keytool）、Kotlin 2.4.20 和 OpenSSL，临时启动本机 WSS 服务，在单独的 JVM 信任库中加载临时证书。默认使用 18443 端口，可用 MD_TEST_PORT 修改。Kotlin 探针并行订阅 8 路，跨 45 个完整窗口核对两个源的逐笔和秒线，以及 TL 选用相同源时的解码结果。脚本结束后清理临时文件和进程。

如需自己连接，准备匹配主机名的测试证书，在本目录运行以下命令。请使用独立的随机测试令牌，不要放入经纪商或社区凭证。

```sh
export MD_MOCK_RIM_TOKEN="$(openssl rand -hex 32)"
export MD_MOCK_TDV_TOKEN="$(openssl rand -hex 32)"
go run ./cmd/mockfeed -cert /path/to/cert.pem -key /path/to/key.pem
```

默认地址为 `wss://127.0.0.1:8443/v1/mock`，只接受 TLS。两个变量分别授予 Rithmic 和 Tradovate 模拟源权限。留空会禁用对应源，同时为空会拒绝启动。若要在同一连接测试两个源，可在启动前将两者设为同一随机值。令牌只供本地测试，尚未集成用户身份、授权到期和撤销。

连接和订阅示例见[控制消息](PROTOCOL.md#控制消息)。TL 通过 Hyperprop 交易，按现有客户端约定显式选择 Rithmic 或 Tradovate 作为图表源。TL 与所选源使用同一批成交。服务提供实时订阅和分页历史查询，账户和订单始终由客户端直连对应服务。

## 历史行情

通过 `GET /v1/mock/history` 按需拉取历史。指定 `timeframe=1m&limit=100` 时，服务只返回最多 100 根已收盘的 1 分钟 K 线。每个周期独立限制单页条数和向前翻页可见的最近 K 线数量。默认配置如下。

| 周期 | 每次最多 | 最远回看 |
|---|---:|---:|
| 1s | 1,000 根 | 10,000 根 |
| 大于 1s 且小于 1m | 1,000 根 | 15,000 根 |
| 1m | 1,000 根 | 20,000 根 |
| 大于 1m 且小于 30m | 800 根 | 12,000 根 |
| 30m 至不足 1h | 600 根 | 8,000 根 |
| 1h 至不足 1d | 500 根 | 5,000 根 |
| 1d 及以上 | 300 根 | 2,000 根 |
| ticks | 5,000 笔 | 7 × 24 小时 |

启动时可用 `-history-periods '1m:500:10000,5m:300:6000'` 分别设置周期、单页上限和回看根数。不同写法的同一周期共用限制，如 60s 和 1m。全局参数 `-history-bars` 最多允许每页 1,000 根，与周期配置取较小值。`-history-ticks` 可调低逐笔单页上限。

模拟服务在 Unix 时间轴上按周期对齐，按需生成连续样本，最早从 Unix 纪元开始。样本包含周末和休市时段。真实交易所日历、时段切分和落盘留在第 4 步。移动端和桌面端将在第 5 步接入。

每个请求只查一个源、一个品种和一个通道。上限按返回条数计算，允许分页，没有按人或按日累计的配额。服务器最多同时处理 8 个历史请求，独立于 WSS 连接数。下例使用与 WSS 一致的测试令牌和本机测试证书。

```sh
curl --compressed --cacert /path/to/cert.pem \
  -H "Authorization: Bearer $MD_MOCK_RIM_TOKEN" \
  'https://127.0.0.1:8443/v1/mock/history?broker=tl&feed=rim&symbol=NQ&channel=bars&timeframe=1m&limit=100'
```

向前翻页时，保持查询条件不变并追加 `&cursor=<nextCursor>`。与实时数据衔接时首个请求使用订阅确认的 historyCursor。详见[历史查询协议](PROTOCOL.md#历史查询)。

## 整页压缩与历史缓存

[MockBarHistory](../../broker-api/src/commonMain/kotlin/com/unitrading/marketdata/MockBarHistory.kt) 是供第 5 步接线的 Kotlin 共享组件。每个 bars 订阅使用一个读取器。传入原始 subscribed JSON、平台缓存会话（`store.newSession()`）、本地容量和 HTTPS 请求函数。请求函数负责使用同一服务的测试令牌，协商 gzip，检查 HTTP 成功状态并返回解压后的 JSON。以下示例只展示缓存层调用。

```kotlin
val history = MockBarHistory(subscribedJson, store.newSession(), capacity, getJson)
val latest = history.load() // 当前周期的一页，优先读本地
val older = history.load(skip = latest.size)
```

同一页最多一个 HTTPS 批次，缓存完整时无历史请求。大于单页限额的范围仍需逐页获取。使用客户端存储容量与服务端最大回看根数中的较小值。模拟价格从整数 Tick 按 0.25 的最小变动换成两位小数定点价。图表、账户登录和下单尚未接入本组件。

## 数据约定

- 每个数据源、实际合约和交易时段使用独立的 Stream。由一个调用方串行写入。换月、换源、交易日切换时，先提交已确认的批次，再重新建立基准。
- 输入时间使用 Unix 纳秒，价格是整数 Tick，成交量是本笔数量。未知方向保留为 Unknown。同一时间的多笔成交保留输入顺序。
- Seq 是适配器产生的合约内连续编号。适配器仍需检测上游数据缺口。收到错误时，不发布错误数据，由后续适配器负责暂停和补齐。
- Push 返回刚结束的 50ms 批次。窗口左闭右开，恰好 50ms 的交易进入下一批。没有新成交时，调用方需用 FlushThrough 推进已确认的事件时间。不能直接拿服务器墙钟当作行情水位，否则会拒绝延迟到达的成交。
- Trades 用于逐笔订阅，Bar 用于普通图表。Bar 为该秒到当前批末的累计 OHLCV，客户端按秒覆盖，避免重复累计成交量。空批不发，不补造零成交 K 线。
- 模拟服务每 50ms 调度一次，每次每个源和品种生成两笔。系统调度延迟会使模拟时间落后。实际行情密度、网络延迟和生产容量需要单独测量。

## 分阶段计划

1. 已完成模拟输入、整数价、50ms 分批、1 秒 OHLCV 和异常输入测试。
2. 已完成[二进制协议与 Kotlin 解码](PROTOCOL.md)，运行 `bash verify.sh` 可核对跨语言样本。实际断线重连留给网络阶段。
3. 已完成模拟 WSS 服务、按源鉴权、订阅、退订、慢连接处理和 HTTPS 历史分页。
4. 按交易所交易日管理缓存、补齐缺口和重连校准。
5. 在客户端按需订阅逐笔或 K 线，历史行情由行情服务器限量分页提供，避免重复计算交界处的成交。交易始终直连经纪商。
6. 用 200 个模拟连接测量 CPU、内存、带宽和 P99 延迟。仅在获得相应行情分发许可后接入真实上游。
