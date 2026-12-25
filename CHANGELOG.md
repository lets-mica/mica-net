# 变更记录

## 发行版本

### v2.0.19 - 2026-12-25
- fix(core): TLS 直发包在写冲突时不再丢失已加密密文，避免对端解密报 `bad_record_mac` 断连。此前 SSL 加密先于写状态 CAS 抢占，抢不到时丢弃密文、明文包重新入队，下次用跳号后的记录序号加密；现在抢占早于加密，抢不到时包尚未加密，重新入队安全，并补齐了同步写异常时通知发送方的出口，避免 `bSend` 空等到超时。批量编码时加密状态改为由首个成功编码的包决定，避免首包编码失败导致批内明文漏加密或密文被二次加密。
- fix(core): 修复重连后旧帧长度残留压住新连接首包的问题。`packetNeededLength` 现在在连接重置和消息队列清空时一并清除，不再让旧连接的拆包门槛影响新连接。
- fix(core): `TioClient.stop()` 现在真正关闭活动 TCP 通道，而不只是移除配置记录；关闭动作走正常关闭流程且幂等,重复调用不会抛异常,返回后不再残留连接与 fd。
- fix(core): 分段异步写的流量统计改为累计所有分段的字节数,不再只统计最后一段;数据送达本身不受影响,仅修正 `statOn` 时的吞吐量观测。
- fix(core): UDP 空闲淘汰后旧会话真正关闭时不再误删同地址的新会话,关闭回调改为按会话对象身份删除;顺带修掉构造期线程池在提前返回路径上的泄漏。
- fix(core): PROXY protocol v2 解析后不再重复跳过可选 TLV,不再把紧随其后的 TLS ClientHello 或二进制业务首帧当成 TLV 吞掉,前置代理 + TLS 部署下握手不再失败。
- fix(http): WebSocket 业务层拒绝握手（返回非 101 或 null）后,同报文里管线化发送的 WS 帧不再绕过鉴权触发 `onText` / `onBytes`。`handshaked` 状态改为仅在业务层放行后置位,握手已收到但未出结论时解码端保留缓冲等待,被拒绝后丢弃后续数据;解码循环同时增加连接关闭态检查。
- fix(http): multipart/form-data 解析不再必然崩溃。body 改为在字节层面查找 boundary,不再把二进制文件内容按字符集解码成字符串,同时恢复被缩窄的 buffer limit;part 头部被截断时抛明确异常退出,不再死循环追加数据直到 OOM。
- fix(http): HttpRouter 的路由匹配与过滤器匹配统一使用规范化路径,合并连续斜杠并去掉尾斜杠,`//api/admin/users` 这类等价路径不再命中路由却绕过认证过滤器。
- fix(utils): FileQueue 同路径重新构建不再静默丢写。close 时把实例从静态缓存移除,关闭态的读写改为抛异常而非静默返回;shutdown hook 改为一次性注册。写入端补上与读取端一致的长度校验,越界记录写入时即拒绝;读取端遇到非法长度记录改为作废队列并记 error,不再停在原地反复读取。

### v2.0.18 - 2026-11-11
- fix(core): 发送链路统一用 CAS 抢占写状态位，被丢弃的包都会通知发送方。此前框架自己的写入口是「先判断空闲、编码之后再置位」，与关闭流程的直写撞上会丢包并误清写状态；关闭中、编码失败、SSL 加密失败这几个出口还是静默丢包，`Tio.bSend` 只能空等满 10s 超时。现在所有入口都 CAS 抢占，抢不到时把包放回队列、由在途写完成后继续调度（连接正在关闭则丢弃），丢弃时统一回调一次「发送失败」。
- fix(core): 时间轮的归属改为「谁创建谁停止」，并区分「用户设置的」与「运行时实际使用的」。用户显式设置的 `TimerTaskService` 可能被多个客户端/服务端共享，而 `DefaultTimerTaskService#stop()` 不可逆，停掉一个会让其他使用者的心跳与重连全部停摆。现在 `getTaskService()` 只返回用户显式设置的那个，新增 `TioConfig#getRuntimeTaskService()` 返回运行时实际使用的那个，业务侧（如 websocket 关闭握手超时兜底）改从它取。
- fix(core): `ReadCompletionHandler` 的读回调附件改为携带 socket 的 `ReadAttachment` 并校验归属。断线重连后旧 socket 上迟到的 EOF/异常回调不再误关刚重连成功的新连接（线上表现为无故的「对方关闭了连接」）；重连时新建读缓冲区并关闭旧 socket。
- refactor(core): 删除重构后已无调用方的死代码：`SslHandler#close` / `#terminate`、`SslEngineWorker#close` / `#terminate`、`ReadCompletionHandler#getReadByteBuffer`。
- fix(ssl): TLS `close_notify` 真正发到对端，且关闭流程不再阻塞调用方线程。close_notify 绕过发送队列直写 socket（关闭时发送任务已取消、socket 即将关闭，走队列必然被丢弃）；写状态被在途写占用时挂到写完成回调上重试（最多 3 次），并有 50ms 的定时兜底，在途写迟迟不结束就直接关闭连接，不让连接悬着。socket 的关闭与关闭回调推迟到 close_notify 写完之后执行，顺序仍是「close_notify → shutdownOutput → close」；对 SSL 连接不再调用 `shutdownInput()`，避免 Windows 下 TLS 1.3 票据滞留导致 RST 把刚写出的 close_notify 丢掉。直写的 close_notify 同时补上发送统计。
- fix(ssl): `SSLEngine` 的并发访问与握手状态机得到修正，TLS 客户端「一直连不上」这类问题消失。引擎加连接级锁串行化读线程的 `unwrap` 与写线程的 `wrap`（`SSLEngine` 非线程安全，并发访问会表现为 `Tag mismatch!` 并反复重连）；握手完成回调、明文数据投递与 session 关闭回调全部移到释放锁之后执行，锁内不再回调业务代码，消除握手回调里同步发包造成的互等死锁；握手完成只认 `FINISHED`，`wrap` 未推进应用数据时按 `NEED_WRAP` / `NEED_TASK` 推进；握手未完成时发送的业务包改为暂存待握手完成后统一发出，不再直接关闭连接。
- fix(ssl): 主动关闭方不再误报「SSL SessionClosed」（此前 `closeInbound` 后 `unwrap` 返回 `CLOSED` 会被当成对端关闭），备注细分为握手已完成/未完成两种场景。
- feat(websocket): 握手按 RFC 6455 重写：校验请求方法、`Upgrade`、`Connection`、`Sec-WebSocket-Version` 与 `Sec-WebSocket-Key`，不通过时返回 405 / 400 / 426（带 `Sec-WebSocket-Version: 13`）并断开连接，不再直接抛异常断链；子协议协商改为按服务端声明的优先级挑选，响应头名统一为规范的 `Sec-WebSocket-Protocol`。
- feat(websocket): 帧解析与控制帧按 RFC 6455 处理。收到 Ping 自动回 Pong（负载原样带回），收到 Close 自动回 Close 且状态码与对端保持一致，关闭帧写出后再关闭 TCP；帧格式校验补齐 RSV 位、控制帧不可分片且负载不超过 125 字节、64 位长度最高位、客户端帧必须带掩码，违反时先回对应状态码的 Close 帧（1002 / 1007 / 1009）再断开；分片消息按 §5.4 拼装，续帧没有首帧或分片中途插入新数据帧按 1002 处理，TEXT 帧全部分片拼装完成后才做 UTF-8 校验；TEXT / BINARY 的空消息不再被丢弃；控制帧负载超长在调用入口就返回 `false` 并打 warn；编码器按 §5.2 用最少的字节数编码长度。
- feat(websocket): 新增 `Ws` 门面（`close` / `ping` / `pong`）与 `WsCloseCode` 关闭码常量，服务端可发起完整关闭握手；`IWsMsgHandler` 新增 `onPong` 回调，`WsResponse` 新增 `fromPing` / `fromPong` / `fromClose` 工厂方法。关闭握手期间，已发 Close 后只丢弃数据帧、控制帧继续处理（Ping 仍会回 Pong），收到对端 Close 即完成握手并断开 TCP，关闭超时任务也随之立即取消；客户端侧也能取到时间轮，超时兜底同样生效。
- fix(websocket): 帧解码的「丢弃」分支不再返回 `null`，改用 `IgnorePacket`。返回 `null` 时框架会把读指针回退到帧头，刚解析完的帧被还回去、反复解析，还会累加解码失败次数（累加到阈值会被当成慢包攻击断连），排在它后面的对端 Close 帧也就永远解析不到；协议错误后直接消费掉剩余数据，decode 始终算成功。
- fix(websocket): `WsCloseCode.isValid` 与 `WsUtf8Validator.isValidUtf8` 的返回值语义与名称相反（返回的是「是否不合法」），分别改名为 `isInvalid` / `isInvalidUtf8` 并保留原名作为正向委托，调用点统一使用新名。
- refactor(websocket): `Opcode.NOT_FIN` 更名为 `Opcode.CONTINUATION`（0x0 的正确语义是续帧，FIN 是独立标志位），**公开枚举常量改名属破坏性变更**，2.0.x 内升级需同步改引用；`Opcode.valueOf(byte)` 遇到协议未定义的操作码返回 null 而不是抛异常；`WsSessionContext` 的 `lastParts` 字段由分片状态机取代。
- test(websocket): 新增 54 个用例覆盖帧格式校验（解码器 13）、编码规则（编码器 10）、端到端行为（24）、关闭码（3）与 UTF-8 校验（4），包含握手各分支、ping/pong、关闭握手、分片拼装与协议错误断链，新补 64 位长度真路径、续帧没有首帧、分片中插入新数据帧、保留关闭码、子协议协商等场景；另新增可直接 `main` 启动的 `WsExample` 测试服务，便于手工验证协议行为。
- test(ssl): 补齐此前缺失的 SSL 端到端覆盖：新增 `SslHandshakeCallbackSendTest`（握手完成回调内同步发包的死锁回归）、`SslClientServerIntegrationTest`（TLS 双向收发）、`NetE2EReconnectTest`（普通 TCP / TLS 的收发与重连）、`SslCloseNotifyTest`（对端必须以 close_notify 感知主动断开，并覆盖「写状态被占用」「在途写永不结束」两个场景）、`SslSendBeforeHandshakeTest`（握手未完成时发送的业务包仍能送达）。`test.jks` 更换为 JDK 8 兼容的 JKS 格式，固定端口改为动态端口，避免同机并发构建撞端口。
- fix(utils): 编译期用的 jackson3 桩（`src/main/java17/tools/jackson/**`）不再残留在运行时 classpath，改为编译完即删除。桩原先在打包阶段才删，reactor 构建时它会被 `ClassUtil.isPresent` 误判成「用户装了 jackson3」，`JsonUtil` 选中一个只会返回 null 的空实现——MCP 的 schema 序列化结果为 null，测试在 reactor 下必红而单模块构建全绿。现在 classpath 与发布产物一致；`JsonAdapterTest` 里 jackson3 的断言也改为「真实引入 jackson3 才执行」，另补一条用例校验探测出来的适配器必须能真正完成序列化。
- chore(build): 根 pom 显式声明 `maven-surefire-plugin` 3.5.2，父 pom 的 2.12.4 不支持 JUnit 5，导致 `mvn test` 实际执行 0 个用例；GitHub Actions 的构建改为显式覆盖 `maven.test.skip=false`，测试不再被静默跳过。

### v2.0.17 - 2026-11-01
- fix(cluster): 修复 `ClusterImpl#stop()` 空指针。集群客户端与服务端都是 `start()` 子步骤才创建的，未调用 `start()` 或启动中途失败（如端口被占用）时任一字段为 `null`，原实现无条件解引用抛出 NPE，导致调用方的清理流程被中断、端口与线程无法释放。现改为客户端与服务端各自判空后再停、互不牵连，停完把字段置为 `null`（字段加 `volatile`，保证置空对其它线程可见），使重复 `stop()` 成为真正的 no-op，同时让「集群是否已启动」的状态保持准确；停止时一并清空 `lateJoinMembers`，避免重启后因「已加入」而跳过与该节点的返回连接。
- fix(cluster): 加固 `ClusterImpl` 同类暴露面。`broadcast` / `schedule` / `scheduleOnce` / `addJoinMember` 在集群客户端尚未创建时不再抛 NPE，改为记 warn 并返回空结果：`schedule` 系列返回 `null`，`broadcast` 直接返回，`addJoinMember` 跳过连接且不将成员标记为已加入（避免后续重试被跳过）。
- test(cluster): 新增 `ClusterImplStopTest` 与 `ClusterImplUnstartedTest`，覆盖未启动直接停止、启动成功后连续停止两次、启动中途失败后停止（校验端口已释放）、停止后重启，以及未启动时广播、定时任务、新成员加入的健壮性。
- fix(cache): `TimedCache` 定时清理改为调用持锁的 `prune()`。原实现直接调用 `pruneCache()`，绕过了 `ReentrantCache` 的锁，与业务线程并发读写底层 `HashMap`，实测可触发 `ConcurrentModificationException`；该异常抛在定时线程上并被时间轮的 `submit()` 静默吞掉，业务侧完全无感知，表现为缓存条目残留、清理不干净。
- fix(cache): `TimedCache` 清理周期下限兜底为 1 秒（新增常量 `MIN_CLEANUP_MS`）。清理周期小于时间轮粒度（`DefaultTimerTaskService#DEFAULT_TICK_MS` = 10ms）时，`TimingWheel#add` 会把任务当成「已到期」而立即执行，任务执行完又重新入队，于是退化成空转并持续占用一个 CPU 核（实测 100ms 内清理 29 万次），并把同进程的线程调度拖慢。本缓存的过期判定本就在读路径上即时完成，清理只负责回收无人访问的过期条目，按秒级使用即可。
- fix(timer): `DefaultTimerTaskService#stop()` 调整停止顺序：先停时间轮线程、再关任务线程池。原先先关线程池，轮线程 flush 桶时向已关闭的线程池提交任务会抛 `RejectedExecutionException`，且该异常抛在轮线程上无人接管；`TioClient` / `TioServer` 的关闭同样走这条路径。
- perf(timer): `TimingWheelThread` 关闭时中断轮线程，使其立刻从 `delayQueue.poll` 中醒来退出，避免每次关闭都空等一个 `workTimeoutMs`（200ms）。
- test(cache): `TimedCacheTest` 改为秒级粒度（默认过期 1 秒），`CacheTest#whenContainsKeyTimeout_shouldCallOnRemove` 同步迁移到秒级；新增「定时清理必须在持锁状态下执行」回归用例。原用例以 4ms 过期配合 2ms 等待做断言，余量远小于线程调度抖动，实测 8 次有 6 次偶发失败。
- fix(core): 修复客户端传递的 keepalive 系数 heartbeatBackoff 代码中没有 `*2` 感谢 gitee @jundo 贡献。

### v2.0.16 - 2026-09-19
- fix(core): 修复 `ClientReConnTask` 重连时错误判断，将 `channelContext.isClosed()` 替换为 `connectedFilter.test()`。
- feat(cluster): `ClusterConfig` 新增 client 侧 `ClusterDataMessage` 派发回调，复用 `ClusterMessageListener`，与 server 侧完全对称（同一接口、同一方法 `onMessage`）。新增 4 参构造器 `ClusterConfig(host, port, messageListener, clientMessageListener)`，3 参构造器保留向后兼容（`clientMessageListener` 为 null）。`ClusterTcpClientHandler#handler` 在收到 `ClusterDataMessage` 时回调 `clientMessageListener.onMessage`，业务不再需要通过反射替换 `TioClientHandler` 来获取入站数据。
- feat(cluster): `ClusterApi` 新增 `Set<Node> getOnlineNodes()`，返回当前直连且未关闭的集群成员节点集合（不可变快照），过滤掉已断开/未连接的节点，业务侧可直接用于 `send/sendSync/broadcast`。
- fix(timer): `DefaultTimerTaskService` 默认时间轮粒度由 `(tickMs=1000, wheelSize=60)` 调整为 `(tickMs=10, wheelSize=100)`，并抽出常量 `DEFAULT_TICK_MS` / `DEFAULT_WHEEL_SIZE`。`TimingWheel.add` 对「过期时刻 < currentTime + tickMs」的任务直接返回 false，`SystemTimer` 收到 false 会**立即提交执行**，因此任何 `delayMs < tickMs` 的任务延时都会退化为 0；旧默认值 1000ms 的粒度会让所有亚秒级延时变成「立即执行」（实测 delay=100ms 触发于 0ms），客户端 `reInterval(100)` 的重连间隔随之退化成 0 并形成重连风暴（实测 1 秒内重连 500+ 次，修复后为 ~10 次）。`TioClient` / `TioServer` / `TimedCache` 三处默认取值一并受益。
- docs(timer): `TioClient#getTimerTaskService` 补注释指向 `DefaultTimerTaskService#DEFAULT_TICK_MS`，避免业务层再硬编码一套粒度。

### v2.0.15 - 2026-09-03
- feat(mcp): 升级 MCP 协议到 2026-07-28，dual-era 双轨实现。删除 `Mcp-Session-Id` / `DELETE` 端点；新增 `server/discover` RPC；modern 协议下每个请求通过 `_meta.io.modelcontextprotocol/protocolVersion` 传递版本，每个 Result 注入 `resultType` 与 `_meta.io.modelcontextprotocol/serverInfo`；列表响应（tools / resources / prompts / templates）附加 `ttlMs` 与 `cacheScope` 缓存字段；新增 `McpRequestContext` 用于在 transport 与 handler 间传递协议上下文；新增 `McpDiscoverResult` schema 与 `UNSUPPORTED_PROTOCOL_VERSION`（-32006）错误码；新增 `McpSchema.MCP_2026_07_28`、`MCP_LATEST` 常量与 `Mcp-Method` / `Mcp-Name` Header 常量。`StreamableHttpTransport` 保留 legacy 分支（`SseTransport` / `initialize` / 旧 method 完整保留 12 个月迁移窗口）。
- feat(mcp): `McpJsonSchema` 扩展到完整 JSON Schema 2020-12 支持。新增 `$schema` / `$id` / `$anchor` / `$defs` / `$ref`、`prefixItems` / `additionalItems`、`allOf` / `anyOf` / `oneOf` / `not`、`const` / `enum` / `nullable`、`format` / `pattern` / `minimum` / `maximum` / `exclusiveMinimum` / `exclusiveMaximum`、`minLength` / `maxLength` / `minItems` / `maxItems` / `uniqueItems` / `minProperties` / `maxProperties`、`title` / `description` / `default` / `examples` 等字段，原 draft-04 字段（type / properties / required / additionalProperties）保留。
- feat(mcp): SEP-2577 Deprecated 警告。`sampling/createMessage` 与 `roots/list` 在 modern 协议下返回 `{deprecated, method, reason, removalWindowMonths: 12}` 的警告结果；legacy 协议下保持空对象兼容旧 client。
- feat(mcp): `SseTransport` 默认端点由 `/sse` 调整为 `/mcp/sse`（message 端点同步调整为 `/mcp/sse/message`），与 `StreamableHttpTransport` 默认的 `/mcp` 保持同一根路径，避免同时启用两个 transport 时路由冲突。`/mcp` 归属 modern Streamable HTTP，`/mcp/sse` 归属 legacy SSE，二者路径不重叠。注意：此变更向后不兼容，依赖默认端点的用户需在 `McpServer#useSseTransport` 显式传旧值或升级客户端配置。
- test(mcp): 补充 5 个 MRTR + JSON Schema 2020-12 单元测试，覆盖 modern input_required、legacy fallback、deprecated 警告、$defs / $ref / 组合关键字 / 序列化往返。
- test(mcp): 补充 11 个 modern 协议单元测试覆盖 `server/discover`、`resultType` 注入、列表缓存字段、确定性顺序、`MCP_2026_07_28` 注册等场景。
- test(mcp): 新增 `McpTransportTest` 覆盖 SSE/Streamable 默认端点常量及互不冲突断言。

### v2.0.14 - 2026-08-10
- fix(core): 修复 v2.0.13 中 `Tio.close` 将 `tryLock` 改为阻塞 `lock` 导致的 TOCTOU 竞态（重连任务持锁期间 `lock` 阻塞等待，等获取锁时连接已重连成功并替换了 socket，继续执行会误关闭新连接）；改回 `tryLock`，并将任务取消移到锁之后避免 `tryLock` 失败时连接僵尸化，增加锁内 `isWaitingClose` 双重检查。

### v2.0.13 - 2026-07-30
- docs(http): 澄清 `HttpRouter` 路由 `**` 与过滤器 Ant 风格 `**` 的差异；路由末尾 `**` 可承接剩余路径，同步修正使用文档。
- fix(core): `Tio.close` 在 `closeLock` 争用时改为阻塞获取写锁并双重检查 `isWaitingClose`，避免与重连任务并发时静默丢弃关闭请求；`TioConfig#getCloseRunnable` 改为构造时初始化，避免并发懒加载产生多个关闭队列导致连接泄漏。
- fix(udp): 服务端回包改为有界发送队列 + 单发送线程，同对端 handler 串行调度；新增 `maxPeers` / `sendQueueCapacity`，`UdpChannel#close` 可移除会话。
- fix(udp): 修复非阻塞 `send`/`write` 返回 0 仍视为成功、客户端发送线程启动竞态、无界发送队列与关闭竞态；服务端增加 peer 空闲淘汰与 `close` 清理，datagram 内多帧 decode 循环，并处理 worker 拒绝提交；同步修正 UDP 文档与 Demo。
- feat(ssl): `SslConfig` 新增 TLS 协议、密码套件、密码套件顺序、端点识别算法及 SNI 服务名称等自定义配置字段，`SslEngineWorker` 加载并应用新增 SSL 参数；客户端模式支持端点识别算法及 SNI 配置，保留原有 SSLParameters 增量配置逻辑。
- refactor(tcp): 优化发送批量数据包逻辑，移除队列大小自动调整批量大小的方法，改为固定初始容量常量；`batchEncode` 从首个数据包开始批量收集，避免调用队列 `size`；批量收集限制最大批量大小及总字节容量，保证同批次内 SSL 加密状态一致；`TcpSendRunnable#runTask` 改为首次取包决定单包或批量发送；新增单元测试覆盖批量发送逻辑，确保不依赖队列 size 计算且正确拆分数据包，保持 SSL 加密包与明文包分批发送。

### v2.0.12 - 2026-07-23
- refactor(ssl): 重构 SSL 加密处理流程，新增 `SslBuffers` 和 `SslEngineWorker` 单元测试，覆盖缓冲区扩展、分片合并、握手异常、客户端证书验证及 SSL 引擎自定义等场景。
- refactor(websocket): 将子协议处理能力合并到 `IWsMsgHandler`，新增支持的子协议与编码方法默认实现，简化接口层次。
- fix(server): 优化异步 Accept 注册逻辑，提前注册下一次监听以避免连接初始化阻塞后续接入，并增强监听异常后的恢复处理及停服状态判断。
- fix(router): 修复请求路径匹配但方法不匹配时错误返回 404 的问题，调整为返回 405 状态码。

### v2.0.11 - 2026-07-10
- refactor(core): 移除 `TcpChannelContext` 类，TCP 相关属性与逻辑全部回归 `ChannelContext`，提升通用性与可扩展性。
- fix(thread-pool): 修正取消任务时执行状态标记问题，将 `executed` 状态重置为 `false`，避免取消后状态不一致。
- fix(core): 修复发送字节数（`sentBytes`）统计类型截断问题，移除不必要类型转换；`AbstractSynRunnable#isCanceled` 改为 `volatile` 保证多线程可见性。
- fix(net): 优化 PROXY protocol 头解析异常日志打印参数顺序及内容完整性；非代理协议头日志级别由 `warn` 降为 `debug`，减少噪音。

### v2.0.10 - 2026-07-08
- feat(client): 客户端支持自定义连接成功断言以优化重连逻辑，新增 `ReconnConf#connectedFilter` 配置，默认判断 `ChannelContext` 未关闭，保持旧接口兼容。
- feat(http): HTTP 路由支持 `QUERY` 方法注册及请求解析，新增 `HttpRouter#query()` 方法。
- fix(core): 修复阻塞发送超时时 `InterruptedException` 中断状态未重置问题，捕获异常时调用 `Thread.currentThread().interrupt()` 保留中断信号。
- fix(core): 修正 `ByteBuffer` 容量计算（`AbstractSendRunnable` 使用 `remaining()` 替代 `limit()`），优化 `TioConfig` 集合线程安全（`ConcurrentHashMap.newKeySet()`），修复 `WsTioServerHandler` 中 `ByteBuffer` 转字节数组读取问题，强制 WebSocket 客户端数据必须 mask，并改进 `HttpRequestDecoder` 参数解码逻辑（支持 value 包含等号）。
- refactor(channel): `ChannelContext#states` 由 `byte` 改为 `final AtomicInteger`，使用 CAS 循环保证多线程状态位更新线程安全。

### v2.0.9 - 2026-07-06
- fix(utils): 修复 `SysConst` `BACKSLASH` 和 `SLASH` 常量名和值颠倒。
- fix(core): 将 `AbstractCloseRunnable` 中对已关闭和已删除通道的处理由 `return` 改为 `continue`，避免提前退出循环。

### v2.0.8 - 2026-07-01
- fix(utils): Version.java 版本号处理。

### v2.0.7 - 2026-06-30
- feat(mcp): 添加多项 MCP 协议扩展及相关功能实现，支持完成能力、采样、根、取消通知等新增协议特性
- fix(udp): 修复 UDP 丢包问题，支持循环读取和 socket 缓冲区配置
- fix(udp): 优化 UDP 客户端和服务端的 worker pool 关闭逻辑及服务端信道管理，捕获 send 异常并记录丢包计数
- refactor(core): 新增 TcpHandler 接口增强类型安全性

### v2.0.6 - 2026-06-24
- feat(net-core): CloseCode 添加 `KICK_EACH_OTHER` 处理互踢错误码
- fix(core): 修复重连后 TcpSendRunnable.writing 未复位导致 MQTT CONNECT 无法发送的问题 (gitee mica-mqtt #IJVOZ7)

### v2.0.5 - 2026-06-11
- fix(proxy): 重构代理协议流程，修复 SSL + 代理协议同时开启时编解码异常。

### v2.0.4 - 2026-05-28
- refactor(core): ClassUtil 添加 newInstance 方法。

### v2.0.3 - 2026-04-29
- refactor(core): 优化 ChannelContext 简化 setClosed 方法逻辑。
- refactor(http): mica-net-http 新增 HttpRouter 路由，方便使用。
- fix(core): 修复 TioConfig 构造函数中 id 设置顺序，导致 `remove()` 不掉。

### v2.0.2 - 2026-04-18
- fix(core): 删除 WriteCompletionHandler 中 gather write 日志

### v2.0.1 - 2026-04-10
- feat(proxy): 支持 PROXY protocol V2 解析功能
- refactor(core): 将 ChannelContext 中的 Runnable 和 sslFacadeContext 改为抽象方法获取

### v2.0.0 - 2026-04-07
- feat(core): 包名调整，从 `org.tio` 迁移到 `net.dreamlu.mica.net` 避免跟原版 `t-io` 包冲突。
- perf(tcp): 优化异步写入为零拷贝 scatter-write 批量发送。
- perf(ssl): 优化ReadCompletionHandler中SslFacade解密流程，改用slice()避免复制字节缓冲区。

### v1.3.5 - 2026-06-23
- feat(net-core): CloseCode 添加 `KICK_EACH_OTHER` 处理互踢错误码
- fix(core): 修复重连后 TcpSendRunnable.writing 未复位导致 MQTT CONNECT 无法发送的问题 (gitee mica-mqtt #IJVOZ7)
- fix(core): 修复 TioConfig 构造函数中 id 设置顺序，导致 `remove()` 不掉。

### v1.3.4 - 2026-03-28
- feat(http): 支持 http stream 重构 sse。

### v1.3.3 - 2026-03-24
- fix(cluster): 集群 ClusterDataMessage 消息支持报文为空。

### v1.3.2 - 2026-03-23
- feat(cluster): 优化 ClusterDataMessage 消息，添加 headers 通用字段，方便扩展。
- feat(cluster): 优化集群消息的发送接口，方便使用。

### v1.3.1 - 2026-03-17
- fix(server、client): 修复 taskService 某些情况下停止时空指针异常。

### v1.3.0 - 2026-02-13
- UDP优化：统一TCP、UDP编解码和处理，UDP 重构为 NIO UDP 形式。
- 性能优化：实现滑动窗口算法检测慢包攻击，降低检测开销
- 异步处理：使用CompletableFuture优化同步消息，提升高并发性能
- 内存对齐：优化TioConfig字段排序，减少内存padding提升缓存命中
- 队列监控：在心跳任务中增加解码/处理/发送队列大小统计
- 集群同步：将lateJoinMembers改为线程安全Set，同步消息增加10秒超时

### v1.2.8 - 2026-02-05
- fix(core): 修复 DecodeRunnable 中 lastByteBuffer 未清空 client 可能导致的重连解析问题

### v1.2.7 - 2025-12-26
- feat(utils): ClassUtil 添加 getFieldValue 方法，支持读取 java bean 和 Map 对象属性。
- feat(utils): 为 IntPair 和 Pair 添加 equals 和 hashCode 实现。

### v1.2.6 - 2025-12-12
- feat(json): JSONUtil 添加 JSON 转 Map 相关功能
- feat(json): JSONUtil 增加 isValidJson JSON 字符串合法性校验方法
- feat(utils): 新增通用的 IntPair 类

### v1.2.5 - 2025-12-08
- refactor(http): 删除 HttpRequestFunction 接口
- refactor(http): 优化HttpRequestDecoder和HttpResponseEncoder代码
- fix(page): 修正分页大小处理默认值，从最大整数改为20
- fix(client): 将 reConnCount 统一命名为 ReConnCount 以保持一致性

### v1.2.4 - 2025-11-28

- refactor(http): 降低请求体日志级别以减少冗余信息
- refactor(utils): 将 HttpParseUtils 和 IpUtils 类声明为 final
- feat(core): ChannelContext 类中添加 isSsl() 方法

### v1.2.3 - 2025-11-25

- :sparkles: HttpRequest、HttpResponse 优化类字段排列以提高内存布局效率
- :sparkles: 优化 SSE 事件发送逻辑并移除冗余代码，移除 Transfer-Encoding: chunked 头部设置
- :sparkles: sse 使用 UTF-8 标准字符集编码
- :bug: 修复 PageUtils 当存在过滤条件时分页数据错误的问题
- :bug: 修复 jackson3 支持

### v1.2.2 - 2025-11-07

**内存优化**

- Node 类：调整字段顺序，每个对象节省 4 字节
- ChannelStat 类：按 JVM 对齐原则重排字段，引用类型集中放置
- ChannelContext 类：优化内存布局，提升缓存友好性
- Packet 类：使用位域压缩技术，将 boolean 标志合并到 byte 中

**网络性能优化**

- 动态调整批量发送大小，适应高负载场景
- 移除 ReentrantLock，改用无锁异步写入逻辑

**SSE 优化**

- 优化 SSE 事件字段格式，为字段值前添加空格
- 添加 SSE 响应的缓存控制头 Cache-Control: no-cache

### v1.1.21 - 2025-10-08

- :sparkles: 优化慢包攻击检测逻辑
- :arrow_up: 更新依赖：com.google.code.gson:gson 到 v2.13.2
- :arrow_up: 更新依赖：org.jetbrains:annotations 到 v26.0.2-1
- :arrow_up: 更新依赖：org.noear:snack3 到 v3.2.139
- :arrow_up: 更新依赖：com.fasterxml.jackson.core:jackson-databind 到 v2.20.0
- :arrow_up: 更新依赖：cn.hutool:hutool-json 到 v5.8.40
- :arrow_up: 更新 Maven 插件版本

### v1.1.20 - 2025-08-25

- :sparkles: 版本更新

### v1.1.19 - 2025-08-21

- :sparkles: 添加字符串模板解析工具
- :sparkles: 优化模板解析逻辑
- :sparkles: 添加字符串模板解析的单元测试
- :sparkles: 修正拼写错误，将方法名 isMactch 更正为 isMatch
- :sparkles: 为 Pair 类添加 toString 方法
- :bug: 修复 SSL配置中的密钥密码处理逻辑
- :sparkles: 重构 SslConfig 类的证书处理逻辑
- :sparkles: 重构 SslConfig 类中的资源加载方法
- :arrow_up: 更新依赖：actions/setup-java 到 v5
- :arrow_up: 更新依赖：actions/checkout 到 v5

### v1.1.18 - 2025-08-03

- :sparkles: 服务端添加 backlog 配置项
- :sparkles: 重构 SseEmitter 类
- :sparkles: 优化 SseEmitter 的 chunk 编码性能
- :sparkles: 优化计时器任务服务启动逻辑
- :sparkles: 优化 TimerTaskService 的获取逻辑
- :arrow_up: 更新依赖：org.noear:snack3 到 v3.2.137
- :arrow_up: 更新依赖：org.codehaus.mojo:flatten-maven-plugin 到 v1.7.2

### v1.1.17 - 2025-07-27

- :sparkles: 版本更新

### v1.1.16 - 2025-07-24

- :sparkles: 代码优化
- :sparkles: 添加 NetUtil，用于读取网卡的 ip

### v1.1.15 - 2025-07-23

- :sparkles: client bindPort 支持 0（随机可用端口）

### v1.1.14 - 2025-07-22

- :sparkles: mica-net-http 兼容 protobuf 消息。
- :sparkles: 调整默认线程池大小

### v1.1.13 - 2025-07-10

- :sparkles: mica-net-http 优化 mcp server 配置，兼容 sse 端点参数为空

### v1.1.12 - 2025-07-06

- :sparkles: mica-net-core TioServer、WsServerStarter、HttpServerStarter 调整启动代码
- :sparkles: mica-net-core 还是删除 IServer，mqtt 的多协议处理自行去处理
- :sparkles: mica-net-utils 同步 hutool cache 最新代码

### v1.1.11 - 2025-06-20

- :sparkles: 客户端支持 crt 证书，使用 `SslConfig.forClient("classpath:x.crt")` 即可。
- :sparkles: 优化心跳日志中的当前时间格式，更加友好，方便查看。
- :sparkles: JacksonJsonAdapter 注册模块。
- :sparkles: StrUtil 添加 getUUId 方法，优化 getNanoId。

### v1.1.10 - 2025-06-15

- :sparkles: 抽象 IServer
- :sparkles: 优化SSE包发送时机，调整SSE包目录结构
- :sparkles: 重构Cache获取方法（Cache.get），优化使用体验
- :sparkles: 内置JSON-RPC Java Bean支持，完成MCP Server基础开发
- :sparkles: JsonUtil新增类型转换方法convertValue，支持灵活类型转换
- :sparkles: 调整Jackson默认配置，优化序列化/反序列化行为
- :sparkles: 代码优化参考Netty PR：https://github.com/netty/netty/pull/15227

### v1.1.8 - 2025-05-27

- :sparkles: 新增SSE（Server-Sent Events）支持
- :sparkles: 优化HTTP响应头处理，保持原始Header Key大小写
- :sparkles: 优化HexUtils的hex编解码字符集处理逻辑
- :bug: 修复DefaultThreadFactory实例重复使用问题
- :hammer: 使用 github action 发布快照版

### v1.1.7 - 2025-05-17

- :sparkles: mica-net-utils json 反序列化支持 java Type，更好的支持泛型。

### v1.1.6 - 2025-04-21

- :sparkles: 调整 http 兼容，http 协议响应头名使用单个 SP（空格）以保持清晰和一致

### v1.1.5 - 2025-04-12

- :sparkles: TioServer 更好的支持 Android

### v1.1.4 - 2025-03-14

- :sparkles: 客户端支持 HeartbeatTimeoutStrategy

### v1.1.2 - 2025-03-12

- :sparkles: 客户端支持 HeartbeatTimeoutStrategy，心跳超时时，支持发送ping或者断开等待重连。
- :bug: 修复 ReadCompletionHandler 读取时有可能出现异常

### v1.1.1 - 2025-03-10

- :sparkles: 修复还原 mica-net-http 中部分代码，避免 mica-mqtt 不兼容。

### v1.1.0 - 2025-03-07

- :sparkles: 调整 cache 同步最新 hutool
- :sparkles: 客户端连接时指定端口，重连时仍然指定端口。
- :sparkles: 简化，删除一些没有用到的代码
- :sparkles: mica-mqtt 中的 PayloadEncode 下沉到 mica-net
- :sparkles: mica-mqtt 中的 压缩接口下沉到 mica-net

### v1.0.13 - 2025-01-24

- :sparkles: TioServer 优化打印，更好的支持 Android

### v1.0.12 - 2025-01-23

- :sparkles: tcp server 如果非 debug 不开启版本信息等打印，方便支持 Android（Android 下没有 ManagementFactory）

### v1.0.11 - 2025-01-20
- :sparkles: tcp 代理协议支持下沉到 mica-net（最终版）

### v1.0.8 - 2024-11-15
- :sparkles: ssl 支持 `PKCS12` 证书。

### v1.0.7 - 2024-09-12
- :sparkles: `ThreadUtils` 不再将线程池作为静态变量，更好的支持 `stop`。
- :sparkles: 调整 client 默认线程数配置
- :sparkles: 优化 `TioCallerRunsPolicy` 异常日志打印

### v1.0.6 - 2024-08-31
- :sparkles: 支持模块化，添加 `module-info.java`
- :sparkles: 新增 `SSLEngineCustomizer`，用于配置 tls 协议版本和加密套件。

### v1.0.5 - 2024-08-01
- :sparkles: 支持 noear snack3 json

### v1.0.4 - 2024-07-22
- :sparkles: TioServer 添加 schedule 系列方法
- :sparkles: 时间轮和其他代码优化。
- :memo: 优化完成全部的 javadoc 告警。
- :bug: tcp ssl 客户端如果是服务端重启，需要重新生成 SSLContext 对象

### v1.0.2 - 2024-06-24
- :sparkles: 优化心跳日志
- :sparkles: 优化心跳保活策略 `HeartbeatMode`，添加 `ANY`，区分 `ANY` 和 `ALL`，并默认为 `ANY`。

### v1.0.1 - 2024-06-24
- :sparkles: 服务端心跳改为时间轮
- :sparkles: 服务端添加 `heartbeatBackoff`，默认为：1.0F（保持跟老版本兼容）
- :sparkles: 添加心跳检测模式 `HeartbeatMode`，支持 LAST_REQ、LAST_RESP 和 ALL，默认：ALL（保持跟老版本兼容）
- :sparkles: 简化 `TioConfig` 不继承 `MapPropSupport`
- :sparkles: 完善 `FileQueue` 准备使用
- :sparkles: 添加 `NodeSelector`，为客户端集群做准备
- :sparkles: 调试集群，优化集群 data 消息支持的消息长度。
- :sparkles: 升级 `github action`，优化 maven 配置
- :sparkles: 添加 `renovate bot` 方便升级依赖和插件

### v1.0.0 - 2024-05-25
- :sparkles: 只在发送成功时更新发送时间
- :sparkles: 完善 IPropSupport，方便使用，添加  getAndRemove
- :sparkles: 代码优化和依赖升级

### v0.1.12 - 2024-05-11
- :sparkles: mica-net-http 优化 cookie，调用时再解析
- :sparkles: mica-net-core 添加 stat vo 方便获取客户端和服务端状态

### v0.1.11 - 2024-04-13
- :sparkles: 服务端添加队列数据统计。
- :sparkles: 客户端重连统计日志受 debug 控制。

### v0.1.10 - 2024-04-09
- :sparkles: 优化和完善 FastByteBuffer 和 ByteBufferUtil
- :sparkles: ChannelContext 添加 send、bSend 和 getDecodeQueueSize（注意：默认对线程解码会返回-1）、getHandlerQueueSize、getSendQueueSize
- :sparkles: 完善 HexUtils 工具类
- :sparkles: 文件队列添加 graalvm 支持
- :sparkles: 升级 maven-jar-plugin

### v0.1.9 - 2024-01-15
- :sparkles: 服务端和客户端 `stop` 代码优化
- :sparkles: 完善 ByteBufferUtil，添加 `readMedium`、`readMediumLE`、`readMediumBE`
- :sparkles: 优化 DateUtil
- :sparkles: 生成的 jar 包含 JarIndex
- :arrow_up: 依赖升级

### v0.1.8 - 2023-12-25
- :sparkles: 同步更新 t-io ssl，缓解 wss 频繁刷新时的问题，优化 ssl 代码。
- :sparkles: `ChannelContext` 采用二进制位标识状态位，预留 isAccepted、setAccepted 和 isBizStatus、setBizStatus 给业务。
- :sparkles: 代码优化，缩短生成的字符串，优化为36进制字符串。
- :sparkles: 添加 -parameters 编译参数。

### v0.1.7 - 2023-11-26
- :sparkles: PROXY protocol 支持优化，开启式支持不带 PROXY protocol 报文的连接。
- :sparkles: 完善 `ByteBufferUtil` 工具，添加 `readUnsignedShort`、`readUnsignedMedium`、`readUnsignedInt` 等方法。

### v0.1.6 - 2023-10-05
- :sparkles: Threads 移动并改名为 ThreadUtils。
- :sparkles: ThreadUtils biz 线程池支持虚拟线程。

### v0.1.5 - 2023-09-02
- :sparkles: 优化版本号写入到 `Version.java`，达成 fatjar 时读取不到版本。
- :sparkles: http gzip 完善判断，对于不支持 gzip 的，不压缩。
- :arrow_up: 依赖升级

### v0.1.4 - 2023-07-16
- :sparkles: 文件队列 java8 使用 `DirectByteBuffer` 上的 `cleaner`
- :sparkles: `leon` 勇哥的文件队列合并到 util
- :sparkles: 停止时清理配置对象
- :sparkles: 集群功能合并进 core，待集成。
- :bug: 修复服务端心跳，第一次 `sleep` 太久。

### v0.1.3 - 2023-06-09
- :sparkles: 优化心跳日志，受 debug 控制
- :sparkles: 优化 `HttpConfig` 默认参数，最大请求头默认改为 **8K**。
- :sparkles: 完善 `ByteBufferUtil` 对**大小端**、**无符号**的处理，方便使用。
- :memo: docs 目录添加文档，方便上手 mica-net **tcp** 开发。

### v0.1.2 - 2023-05-27
- :sparkles: 添加 `ProxyProtocolDecoder` 支持 nginx 开启 tcp proxy_protocol on; 时转发源 ip 信息。
- :sparkles: 精简 `Packet`，减少内存占用
- :sparkles: 回滚 `ChannelStat` 使用 `AtomicLong` 更加合适，内存占用更少。
- :sparkles: 合并 `WriteBuffer` 到 `FastByteBuffer`。
- :sparkles: 添加 `mica-net-cluster` 集群模块。
- :sparkles: 优化 `EncodedPacket`，不再需要手动 `encode` 转换。
- :sparkles: `TioServerListener#onHeartbeatTimeout` 方法参数 `interval` 类型由 `Long` 改为 `long`。
- :sparkles: 添加 `FIFOCache`、`LFUCache`、`LRUCache`。
- :sparkles: 合并工具类 `ByteBufferUtils` 方法到 `ByteBufferUtil` 并完善 `ByteBufferUtil`。
- :sparkles: Node 删除没用用到的 `ssl` 属性。

### v0.1.1 - 2023-05-09
- :sparkles: 下沉 mica-mqttx 中的 `schedule` 方法
- :sparkles: 添加 mica-mqttx 中的 `WriteBuffer`
- :sparkles: 合并 mica-mqttx `ThreadUtils` 到 `Threads`
- :sparkles: 完善 `ByteBufferUtil`
- :sparkles: 客户端心跳、重连改为时间轮，减少线程数
- :sparkles: 完善 `FastByteBuffer`
- :sparkles: 客户端心跳、重连改为时间轮，减少线程数。
- :sparkles: 添加 `IgnorePacket` 包，支持忽略 `handler` 处理。

### v0.1.0 - 2023-04-23
- :sparkles: 完善 ByteBufferUtil
- :sparkles: 去掉网址打印
- :bug: 修复 hexDump 会消耗 ByteBuffer 内容

### v0.0.9 - 2023-03-23
- :fire: 优化 `ByteBufferUtil` 工具类，只 `dump` 有效的 `ByteBuffer` 数据和优化 `toString` 方法。
- :sparkles: `HttpRequestHandler#clearStaticResCache` 方法改为 default 方法。
- :sparkles: 支持空 `websocket` 包
- :sparkles: 完善 `HexUtils` 工具类。
- :sparkles: 添加 JsonUtil，支持 `Jackson`, `Fastjson1`, `Fastjson2`, `Gson`, `hutool-json`。
- :sparkles: copy 并采用时间轮优化 `TimedCache`，用于处理 mqtt 保留 session。
- :sparkles: ChannelContext 规范化，`userId` 改为 `private`，请使用 `context.getUserId()`。 
- :arrow_up: 依赖升级

### v0.0.8 - 2023-03-05
- :sparkles: IPropSupport 添加 `computeIfAbsent` 方法。
- :sparkles: 服务端 ssl 添加认证模式
- :sparkles: 优化首次重连的日志
- :sparkles: 优化 javadoc，任未优化完~

### v0.0.7 - 2023-02-21

- :sparkles: 版本号改为读取 jar 信息，减少硬编码。
- :sparkles: 使用 java8 default 接口方法简化代码，删除 DefaultTioListener 接口。
- :sparkles: 合并 mica-mqtt CollUtil 工具类。

### v0.0.6 - 2023-02-02

- :sparkles: 优化处理 header 长度异常。
- :sparkles: 代码优化。

### v0.0.5 - 2022-09-15

- :sparkles: 分页获取客户端支持过滤。
- :sparkles: 调整默认的线程数
- :sparkles: 代码简化和优化，减少 cpu 占用。

### v0.0.4 - 2022-09-15

- :sparkles: 优化日志，调整日志级别。
- :sparkles: 完善和优化 ssl，提升性能。
- :sparkles: 添加和使用 SystemClock，t-io 默认的 SystemTimerClock 误差很大。
- :sparkles: 添加 t-io 示例
- :bug: 修复 t-io client 重连 bug。
- :bug: 修复 t-io server 部分情况下进入异常递归，导致服务退出。

### v0.0.3 - 2022-07-18

- :sparkles: udp 代码规范化。
- :sparkles: 将 mica-mqtt 通用工具移到 mica-net-utils。

### v0.0.2 - 2022-06-18

- 使用并发集合替代锁。
- 指标替换 `AtomicLong` 为 `LongAdder`。
- 减少一些没必要的内存占用，大幅度降低启动内存。

### v0.0.1 - 2022-06-12

- 基于 t-io 3.8.1.v20220401-RELEASE 修改。
- 使用 java8 作为最低编译版本。
- 去除了一些使用不到的模块和代码。
- 添加 mica 中的 HexUtils、DigestUtils、ExceptionUtils。
- 切换到 cache2k、不依赖 fastjson。
- 代码优化和规范，减少内存占用和提高性能。
- 解码失败次数可配置化，方便大包解析。
