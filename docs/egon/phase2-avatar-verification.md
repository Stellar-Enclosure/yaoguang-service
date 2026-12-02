# Phase 2 瑶光 Portal 头像验证记录

以工作区的 [Phase 0 技术契约](../../../platform-deploy/docs/egon/spec/2026-12-02-tenant-ingress-phase0/contract.md) §1.1、§3 和 [路由契约](../../../platform-deploy/docs/egon/spec/2026-12-02-tenant-ingress-phase0/routes.md) 为验收依据。瑶光基线为 dev 的 `1eb3803bfc4edac314a14c409efd00180fb8a011`。记录覆盖本次提交的本地验证。

## 上传、下载和传输边界

- 专用 HTTP 连接器使用端口 18128，默认关闭。启用时要求 YAOGUANG receiver、显式枚举 NONE，以及 Engine 中没有 RemoteIpValve。Valve 置于 Engine 首位，按 Connector 实例识别通道，捕获 Coyote 原始 Host、socket 本地端口和对端地址。关闭时保留旧连接器和既有 Valve，仍采集旧入口供公共过滤器判断保留 Host 和入口头。
- 头像链保留 USER 和 portal:entry。公共过滤器从本地有效租约固定请求上下文，公共 Bearer 验证器校验签名、固定入口元组和权威状态，头像授权再确认 Portal 应用、租户、issuer 和唯一 audience。旧入口使用原资源、issuer 和身份租户配置。
- 新入口只取快照 Host，201 的 Location 和 JSON url 均为 `https://<tenantHost>/portal/api/v1/portal/files/avatar/<id>`。旧入口保持原同源根路径。头像业务使用配置中的安装数据租户，上传记录已验证身份租户，S3 key 也含该租户。下载查询同时要求安装 tenant_id、identity_tenant_id、owner_subject、file_id 和未删除状态。MDC 在完成或异常后恢复。
- 上传使用既有 S3 写入及元数据保存补偿，保留无法确认元数据提交时的对象。下载先查所有者范围，再读取和验证对象。查不到行时返回 404。沿用现有 Multipart 限制、图片检查、Jackson 回执及服务错误体。

关键入口为 [连接器配置](../../stellar-enclosure-yaoguang-admin/src/main/java/top/egon/cola/component/yaoguang/admin/config/YaoguangTenantIngressConfiguration.java)、[头像安全链](../../stellar-enclosure-yaoguang-admin/src/main/java/top/egon/cola/component/yaoguang/admin/config/PortalAvatarSecurityConfiguration.java)、[头像入口](../../stellar-enclosure-yaoguang-admin/src/main/java/top/egon/cola/component/yaoguang/admin/file/controller/PortalAvatarEndpoint.java) 和 [持有者查询](../../stellar-enclosure-yaoguang-admin/src/main/resources/mybatis/mapper/file/PortalAvatarDAO.xml)。

## 验证证据

| 场景 | 已核对的行为 | 证据 |
| --- | --- | --- |
| 原租户隔离缺陷 | 改动前同 subject 的其他身份租户仍命中元数据并尝试 S3，请求返回 503，测试期望 404。SQL 测试同时报缺少 identity_tenant_id 过滤 | PortalAvatarServiceTest，KnowledgeMapperContractTest |
| 原转发兼容缺口 | 配置声明 NONE 且 factory 已有 RemoteIpValve 时，改动前本应拒绝启动的测试报告 Expecting code to raise a throwable | YaoguangTenantIngressConfigurationTest 的 rejectsExistingRemoteIpValveOnlyWhenTenantIngressIsEnabled |
| 预期启动行为 | 已有 RemoteIpValve、NATIVE、缺少显式转发枚举、主端口与 18128 冲突分别拒绝。默认关闭时保留既有 RemoteIpValve 且额外连接器为空 | YaoguangTenantIngressConfigurationTest |
| 真实连接器边界 | 配置连接器端口为 18128。测试改用回环临时端口后，普通与专用 Connector 实例标识不同，并在后续 Valve 改写 Host 前捕获对端和原始 Host | YaoguangTenantIngressConfigurationTest 的 identifiesTheRealConnectorPeerAndAuthorityBeforeALaterValveMutatesHeaders |
| 上传和下载 | MockMvc 接入真实公共租约解析、入口过滤器和 Bearer 链。新入口 201 的 Location、JSON url 一致，随后 GET 返回 200 和二进制。旧入口返回原 URL，亦可下载 | PortalAvatarSecurityChainTest。JWT 权威查询和业务存储使用测试替身 |
| 权限、失败与数据边界 | 错租户、issuer、audience、scope 返回 403。缺 Bearer 及新 issuer 走旧身份链返回 401。新 Host 到旧连接器返回 403。入口元组错误保留既有 JSON 封装及 timestamp。同 subject 跨身份租户返回 404，且不会触达 S3 | PortalAvatarSecurityChainTest，PortalAvatarServiceTest，KnowledgeMapperContractTest |

本地命令使用 JDK 25、Maven 离线模式和本地已安装的守柄 starter。

```bash
mvn -o -pl stellar-enclosure-yaoguang-admin -am \
  -Dtest=YaoguangTenantIngressConfigurationTest,PortalAvatarServiceTest,KnowledgeMapperContractTest,PortalAvatarSecurityChainTest \
  -Dsurefire.failIfNoSpecifiedTests=false clean test
git diff --check
```

清理重编译使用 2026-12-02 00:30:57 PST 安装的 Shoubing starter 0.0.1，SHA-256 为 `46ab027177e19aebed9f4a5cbb49ff05e52b57d5f0e6ed0344830eb311e0e0c1`。Maven 重新编译 198 个生产源文件和 27 个测试源文件，于 00:34:34 PST 返回 BUILD SUCCESS，10 项全部通过。

交付复验使用 2026-12-02 00:58:42 PST 安装的 Shoubing starter 0.0.1，SHA-256 为 `043f57f2a1a608230dedc327c692d4d2653a0075ff4a9969b13413adf6c391b4`。公共包对快照状态枚举的 Jackson 映射显式使用原有 wire 字面，保留已使用 setter 的 Java 签名。使用同一 Maven 命令去掉 `clean`，于 01:00:48 PST 返回 BUILD SUCCESS。连接器、头像链、Service 和 Mapper 分别执行 3、2、2、3 项，合计 10 项全部通过，失败、错误和跳过均为 0。`git diff --check` 通过。

## Manual Checks

| Check ID | 适用性 | 结果 | 证据 | 结论 | 后续或例外 |
| --- | --- | --- | --- | --- | --- |
| MC-ARCH-001 | 适用 | PASS | PortalAvatarEndpoint → PortalAvatarService → PortalAvatarRepository → PortalAvatarDAO 与 MyBatis XML。YaoguangTenantIngressConfiguration 负责传输装配 | 现有传统分层和单一 Admin 模块内完成。上传沿用既有同步写入，下载为只读查询 | 无 |
| MC-REUSE-001 | 适用 | PASS | POM 中已有 Shoubing starter、Boot WebMVC、公共 MP-SDJ 扩展与 common-core。IdpJwtVerifier、TenantIngressPrincipalGuard、TenantIngressErrorWriter 和既有 S3Client 贯穿新旧链 | 使用现有入口、身份、存储、错误和转换能力 | 无 |
| MC-DEP-001 | 适用 | PASS | 根 POM、Admin POM 和依赖管理差异均为空。JDK 25 离线 Maven 使用已安装的 Shoubing starter 编译 | 复用现有依赖版本及本地 reactor 产物 | 无 |
| MC-NAME-001 | 适用 | PASS | 逐项核对 YaoguangTenantIngressConfiguration、TenantIngressTransportValve、PortalAvatarEndpoint、PortalAvatarService、PortalAvatarRepository、PortalAvatarDAO、PortalAvatarProperties 和原有 BO/VO/PO | 类名与基础设施、业务、数据访问和载体职责一致 | 无 |
| MC-VALID-001 | 适用 | PASS | 公共入口校验真实 peer、路由和固定身份元组。Endpoint 检查 Multipart 和文件标识。Service 使用既有 @Validated 和 @NotNull，Repository 的身份租户查询参数使用 @Positive | 错误凭据、身份元组错配、无效图片和越租户读取均有失败证据 | 无 |
| MC-MODEL-001 | 适用 | PASS | PortalAvatarPO 继承 EgonModel，PortalAvatarReceiptBO 为既有不可变 record。20261129_001 的文件业务唯一约束含 tenant_id、file_id、deleted_at 和 NULLS NOT DISTINCT。selectOwned 显式限定身份租户及活跃行 | 现有元数据结构足以支撑本次已验证身份租户隔离 | 无 |
| MC-CONVERT-001 | 适用 | PASS | PortalAvatarReceiptConverter 继续使用 MapStruct 和 BaseForwardConverter<PortalAvatarReceiptBO, PortalAvatarReceiptVO>。MockMvc 校验回执 JSON 字段和 Location | 既有投影负责 BO → VO，外部字段沿用原类型和命名 | 无 |
| MC-LOG-001 | 适用 | PASS | PortalAvatarEndpoint、PortalAvatarService、PortalAvatarRepository 和 GatewayPersistenceContextComponent 现有 @Slf4j。入口错误使用固定错误码，上传存储故障保留脱敏摘要 | 日志使用参数化输出，未把令牌、S3 凭据、原始转发头加入日志 | 无 |
| MC-BEAN-001 | 适用 | PASS | 检查 yaoguangTenantIngressConfiguration、yaoguangTenantIngressTomcatCustomizer、yaoguangTenantIngressErrorWriter 和 portalAvatarSecurityFilterChain 显式 Bean 名。lombok.config 保留 Qualifier 传播。应用 Service 和 Repository 使用 Lombok 构造注入 | 新配置用具名 Bean，现有依赖注入和手工创建的 Servlet 组件职责清晰 | 无 |
| MC-UTIL-001 | 适用 | PASS | URI、Collections、ArrayList 和 Servlet/Tomcat API 直接在边界使用。错误码及写入器复用公共 starter 和已有服务方法 | 实现和测试沿用 JDK、Spring、Tomcat 和 Egon 能力 | 无 |
| MC-JSON-001 | 适用 | PASS | Endpoint 用现有 Jackson ObjectMapper 序列化头像回执，入口错误 writer 调用现有 GatewayAdminSecurityConfiguration.writeSecurityError。MockMvc 校验 url、code 和 timestamp | 回执和错误体保持既有业务字段 | 无 |
| MC-TIME-001 | 适用 | PASS | 入口错误复用既有 Instant.now().toString()，租约测试使用 Instant 和受控单调时钟，上传下载继续复用已有时间语义 | 相关时间为 java.time 类型，测试中租约时间与墙钟解耦 | 无 |
| MC-CONFIG-001 | 适用 | PASS | application.yml 的 tenant-ingress 基础区声明 YAOGUANG、默认关闭、可信 peer CIDR 和 Pod UID。application-local.yml 继承该公共结构，现有 profile 覆盖维持相同键。启用时由绑定枚举检查显式 NONE 和 RemoteIpValve | 默认旧实例无需配置新监听器，启用新入口时启动先验证传输条件 | 无 |
| MC-PATTERN-001 | 适用 | PASS | Servlet 入口过滤器、专用 SecurityFilterChain、Engine Valve 和现有 ErrorWriter 各自处理一个边界，Endpoint 按可信上下文选择入口语义 | 采用现有框架扩展点和直线业务流程 | 无 |
| MC-SCOPE-001 | 适用 | PASS | 核对本次提交的 Admin 配置、头像专用链、SQL 查询、四个测试类和验证记录。20261129_001 SQL 与 manifest 维持基线 | 变更范围为 Phase 2 瑶光头像读取、回执及入口装配 | 无 |
| MC-TEST-001 | 适用 | PASS | 四个类的定向 Maven 运行覆盖旧入口、租约和认证、新链接、权限失败、持有者 SQL 及实际本地连接器，git diff --check 通过 | 启动、入口、业务持久化边界均有本地证据 | 集群验收另见下节 |
| MC-BLOCKER-001 | 适用 | PASS | 核对本表各项和两次 RED 对应的通过证据 | 本次实现的本地交接条件已满足 | 集群验收另见下节 |

## Java 规则

| 规则 | 适用性 | 结果 | 差异证据 | 测试或静态证据 | 结论 | 后续或例外 |
| --- | --- | --- | --- | --- | --- | --- |
| Rule 1 | 适用 | PASS | 新增配置及 Valve，修改现有 Endpoint、Service、Repository 和 DAO | 本地重新编译生产及测试源码，逐一核对 Java 路径和类型 | 命名符合组件职责 | 无 |
| Rule 2 | 适用 | PASS | Servlet 捕获的入口上下文传到专用链。Endpoint 校验 Multipart 和 UUID，Repository 校验正数身份租户 | 头像链和 Service 的成功、失败用例，以及 Mapper 参数绑定测试 | 输入在相应边界校验 | 无 |
| Rule 3 | 适用 | PASS | PortalAvatarPO 继续采用 EgonModel 和既有 Lombok 构造方式。PortalAvatarReceiptBO 继续为不可变 record | 编译生成 MapStruct 实现，MockMvc 通过现有 BaseForwardConverter 投影并验证 VO | 模型和映射遵循既有规范 | 无 |
| Rule 4 | 适用 | PASS | Service、Repository 和 Endpoint 保留 Lombok、日志与 Qualifier，启动配置使用具名 Bean | 编译验证构造参数，核对 lombok.config，并检查日志中的既有脱敏摘要 | 依赖注入和日志职责明确 | 无 |
| Rule 5 | 适用 | PASS | 连接器和路由组合使用 JDK URI、集合及现有 Tomcat/Servlet API | 审核 import 及 POM 差异，本地离线编译通过 | 复用允许的工具和依赖 | 无 |
| Rule 6 | 适用 | PASS | 回执与入口错误使用现有 Jackson 路径 | 两条头像链检查 url、code 和 timestamp，公共快照状态 wire 字面一致 | 外部回执和错误封装符合现有格式 | 无 |
| Rule 7 | 适用 | PASS | 入口默认配置放在公共 application.yml，各 profile 继承 | 核对本地及云环境 profile，测试覆盖缺省转发枚举、NATIVE 和已安装 RemoteIpValve | 新入口显式校验转发配置 | 无 |
| Rule 9 | 适用 | PASS | 使用 Servlet、SecurityFilterChain 和 Valve 扩展点，业务仍直接调用原分层 | 新旧入口 MockMvc 和真实回环 Tomcat 通过 | 扩展点用于隔离两种请求边界 | 无 |
| Rule 10 | 适用 | PASS | 新入口错误复用 Instant 序列化，租约夹具使用 Instant 与单调时钟 | 静态核对时间类型，MockMvc 校验 timestamp 字段 | 受影响字段沿用 java.time | 无 |
| Rule 11 | 适用 | PASS | 保持 Endpoint → Service → Repository → DAO，复用既有 MP-SDJ、EgonModel 及数据库唯一约束 | 审核 POM、Mapper XML 和 DDL 差异，定向 Maven 验证通过 | 传统分层和持久化边界保持一致 | 无 |

## 运行边界

真实 Gateway/Cilium 来源、远端守柄权威撤销和审计、PostgreSQL 与 S3 联调属于后续环境验收。当前证据来自本地编译、受控租约和鉴权替身、实际回环 Tomcat、Mapper 绑定及存储交互测试。
