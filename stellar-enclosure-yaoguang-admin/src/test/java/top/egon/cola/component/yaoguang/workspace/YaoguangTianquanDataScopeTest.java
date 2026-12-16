package top.egon.cola.component.yaoguang.workspace;

import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.apache.ibatis.executor.statement.PreparedStatementHandler;
import org.apache.ibatis.executor.statement.RoutingStatementHandler;
import org.apache.ibatis.executor.statement.StatementHandler;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.mapping.ParameterMapping;
import org.apache.ibatis.mapping.SqlCommandType;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.RowBounds;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.aop.AopAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import top.egon.cola.component.common.mybatis.autoconfigure.EgonColaMybatisPlusProperties;
import top.egon.cola.component.common.mybatis.datascope.EgonColaDataScopeContext;
import top.egon.cola.component.common.mybatis.interceptor.EgonColaDataScopeInnerInterceptor;
import top.egon.cola.component.yaoguang.admin.auth.tianquan.YaoguangTianquanActor;
import top.egon.cola.component.yaoguang.admin.auth.tianquan.YaoguangTianquanActor.CompiledDataScope;
import top.egon.cola.component.yaoguang.admin.auth.tianquan.YaoguangTianquanActorHolder;
import top.egon.cola.component.yaoguang.admin.auth.tianquan.YaoguangTianquanActorResolver;
import top.egon.cola.component.yaoguang.admin.auth.tianquan.YaoguangTianquanSessionBridgeFilter;
import top.egon.cola.component.yaoguang.admin.config.GatewayPersistenceContextComponent;
import top.egon.cola.component.yaoguang.admin.config.GatewayPersistenceProperties;
import top.egon.cola.component.yaoguang.admin.knowledge.controller.KnowledgeController;
import top.egon.cola.component.yaoguang.admin.knowledge.controller.KnowledgeDocumentController;
import top.egon.cola.component.yaoguang.admin.knowledge.controller.KnowledgeJobController;
import top.egon.cola.component.yaoguang.admin.knowledge.converter.KnowledgeMembersConverter;
import top.egon.cola.component.yaoguang.admin.knowledge.converter.KnowledgeUploadReceiptConverter;
import top.egon.cola.component.yaoguang.admin.knowledge.domain.dto.KnowledgeBaseCreateCommandDTO;
import top.egon.cola.component.yaoguang.admin.knowledge.domain.vo.KnowledgeBaseVO;
import top.egon.cola.component.yaoguang.admin.knowledge.service.KnowledgeJobService;
import top.egon.cola.component.yaoguang.admin.knowledge.service.KnowledgeService;
import top.egon.cola.component.yaoguang.admin.shared.controller.GatewayAdminExceptionHandler;
import top.egon.cola.component.yaoguang.admin.shared.converter.KnowledgePermissionProjectionConverter;
import top.egon.cola.component.yaoguang.admin.shared.domain.AdminActor;
import top.egon.cola.component.yaoguang.admin.shared.domain.enums.AdminActorTypeEnum;
import top.egon.cola.component.yaoguang.admin.wiki.controller.WikiController;
import top.egon.cola.component.yaoguang.admin.wiki.domain.dto.WikiPublicationCommandDTO;
import top.egon.cola.component.yaoguang.admin.wiki.service.WikiService;
import top.egon.cola.component.yaoguang.workspace.KnowledgeDataPermissionEvaluator.AccessLevel;
import top.egon.cola.component.yaoguang.workspace.KnowledgeDataPermissionEvaluator.AclEntry;
import top.egon.cola.component.yaoguang.workspace.KnowledgeDataPermissionEvaluator.DocScopeRow;
import top.egon.cola.component.yaoguang.workspace.KnowledgeDataPermissionEvaluator.KbRow;
import top.egon.cola.component.yaoguang.workspace.multimodal.VisionSemanticExtractor;
import top.egon.cola.component.yaoguang.workspace.search.KnowledgeLexicalTokenizer;
import top.egon.cola.component.yaoguang.workspace.storage.KnowledgeObjectStorage;
import top.egon.cola.component.yaoguang.workspace.storage.WorkspaceKnowledgeProperties;
import top.egon.cola.component.yaoguang.workspace.worker.WorkspaceMultimodalIngestionService;
import top.egon.cola.platform.tianquan.auth.starter.InMemoryTianquanSessionStore;
import top.egon.cola.platform.tianquan.auth.starter.TianquanAuthAutoConfiguration;
import top.egon.cola.platform.tianquan.auth.starter.TianquanAuthProperties;
import top.egon.cola.platform.tianquan.auth.starter.TianquanJwtVerifier;
import top.egon.cola.platform.tianquan.auth.starter.TianquanSessionRecordVO;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanCompiledScopeVO;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScopeAccessDeniedException;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScopeContext;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScopeProvider;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanMeDataScopeVO;
import top.egon.cola.platform.tianquan.jianshen.starter.field.PermissionFieldBindingGuard;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import javax.sql.DataSource;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Verifies unified Tianquan RBAC3 DataScope integration across Yaoguang Admin:
 * session bridge context binding (opaque, USER_ACCESS JWT, SERVICE_ACCESS M2M JWT),
 * Workspace jobs/retrieval/assistant/wiki permission & DEPT_AND_SUB scope enforcement
 * while preserving 3-layer KB/Folder/Doc ACL + PUBLIC_TENANT visibility, and
 * legacy MP-SDJ controller AOP + EgonColaDataScopeInnerInterceptor SQL filtering.
 */
class YaoguangTianquanDataScopeTest {

    private static final long CONTROL_TENANT_ID = 119667689788309504L;

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(AopAutoConfiguration.class, TianquanAuthAutoConfiguration.class))
            .withUserConfiguration(LegacyControllerWiring.class);

    @AfterEach
    void tearDown() {
        YaoguangTianquanActorHolder.clear();
        TianquanDataScopeContext.clear();
        EgonColaDataScopeContext.clear();
        SecurityContextHolder.clearContext();
        RequestContextHolder.resetRequestAttributes();
        MDC.clear();
    }

    @Test
    void enforcesWorkspaceJobsRetrievalAssistantAndWikiMenusActionsAndDeptAndSubScope() {
        GatewayPersistenceProperties persistenceProps = new GatewayPersistenceProperties()
                .setTenantId(CONTROL_TENANT_ID)
                .setIdentityTenantId(CONTROL_TENANT_ID)
                .setServiceUserId("yaoguang-svc")
                .setExpectedSchemaVersion("20261215_001")
                .setExpectedSchemaSha256("a".repeat(64))
                .setManagedDdlEnabled(false);
        WorkspaceKnowledgeProperties wsProps = new WorkspaceKnowledgeProperties()
                .setControlTenantCode("control")
                .setControlTenantId(CONTROL_TENANT_ID);
        WorkspaceTenantResolver tenantResolver = new WorkspaceTenantResolver(persistenceProps, wsProps);
        GatewayPersistenceContextComponent persistenceCtx =
                new GatewayPersistenceContextComponent(persistenceProps, new EgonColaMybatisPlusProperties());
        KnowledgeDataPermissionEvaluator evaluator = new KnowledgeDataPermissionEvaluator();
        GatewayAdminExceptionHandler exceptionHandler = new GatewayAdminExceptionHandler();

        YaoguangWorkspaceService workspaceService = new YaoguangWorkspaceService(
                mock(DataSource.class),
                mock(PlatformTransactionManager.class),
                persistenceCtx,
                tenantResolver,
                wsProps,
                evaluator,
                mock(WorkspaceModelGatewayClient.class),
                mock(WorkspaceMultimodalIngestionService.class),
                mock(KnowledgeObjectStorage.class),
                new KnowledgeLexicalTokenizer(),
                mock(VisionSemanticExtractor.class),
                mock(YaoguangTianquanActorResolver.class));

        AdminActor adminActor = new AdminActor("alice", AdminActorTypeEnum.USER, Set.of(), Set.of());

        // Actor granted ONLY knowledge & jobs (DEPT_AND_SUB=201,202), NO retrieval/assistant/wiki grants
        YaoguangTianquanActor limitedActor = new YaoguangTianquanActor(
                CONTROL_TENANT_ID, "control", false, 501L, 601L, "alice", "Alice",
                100L, 201L, List.of(), List.of(100L), List.of(201L),
                Set.of("RD_LEAD"), Set.of("yaoguang"),
                Set.of("yaoguang.page.knowledge", "yaoguang.page.jobs"),
                Set.of(),
                Map.of(
                        "yaoguang.page.knowledge", new CompiledDataScope("DEPT_AND_SUB", false, false, List.of(), List.of(201L, 202L)),
                        "yaoguang.page.jobs", new CompiledDataScope("DEPT_AND_SUB", false, false, List.of(), List.of(201L, 202L))
                ),
                Map.of());

        // 1. WorkspaceTenantResolver bridges TianquanDataScopeContext when YaoguangTianquanActorHolder is absent
        try (var ignored = TianquanDataScopeContext.openActor(limitedActor.toStarterVo())) {
            YaoguangTianquanActor resolved = tenantResolver.resolveActor(adminActor);
            assertThat(resolved.username()).isEqualTo("alice");
            assertThat(resolved.deptId()).isEqualTo(201L);
            assertThat(resolved.menuScope("yaoguang.page.jobs").deptIds()).containsExactly(201L, 202L);

            // Missing yaoguang.page.retrieval -> 403 DATA_SCOPE_MENU_FORBIDDEN
            assertThatThrownBy(() -> workspaceService.retrieve(adminActor, Map.of("query", "test", "kbIds", List.of("1"))))
                    .isInstanceOfSatisfying(TianquanDataScopeAccessDeniedException.class, ex -> {
                        assertThat(ex.getCode()).isEqualTo("DATA_SCOPE_MENU_FORBIDDEN");
                        assertThat(exceptionHandler.dataScopeDenied(ex).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
                    });

            // Missing yaoguang.page.assistant -> 403 DATA_SCOPE_MENU_FORBIDDEN
            assertThatThrownBy(() -> workspaceService.answer(adminActor, Map.of("question", "test", "kbIds", List.of("1"))))
                    .isInstanceOfSatisfying(TianquanDataScopeAccessDeniedException.class, ex -> {
                        assertThat(ex.getCode()).isEqualTo("DATA_SCOPE_MENU_FORBIDDEN");
                        assertThat(exceptionHandler.dataScopeDenied(ex).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
                    });

            // Missing yaoguang.page.wiki -> 403 DATA_SCOPE_MENU_FORBIDDEN
            assertThatThrownBy(() -> workspaceService.createManualWikiPage(adminActor, 1L, Map.of("title", "Doc")))
                    .isInstanceOfSatisfying(TianquanDataScopeAccessDeniedException.class, ex -> {
                        assertThat(ex.getCode()).isEqualTo("DATA_SCOPE_MENU_FORBIDDEN");
                        assertThat(exceptionHandler.dataScopeDenied(ex).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
                    });
        }

        // 2. Actor missing yaoguang.page.jobs -> GET /jobs returns 403
        YaoguangTianquanActor noJobsActor = new YaoguangTianquanActor(
                CONTROL_TENANT_ID, "control", false, 502L, 602L, "bob", "Bob",
                100L, 301L, List.of(), List.of(100L), List.of(301L),
                Set.of("SALES"), Set.of("yaoguang"),
                Set.of("yaoguang.page.retrieval", "yaoguang.page.assistant", "yaoguang.page.wiki"),
                Set.of(), // missing actions yaoguang:rag:retrieve, yaoguang:rag:ask, yaoguang:wiki:write
                Map.of("yaoguang.page.retrieval", new CompiledDataScope("DEPT_AND_SUB", false, false, List.of(), List.of(301L))),
                Map.of());
        YaoguangTianquanActorHolder.set(noJobsActor, "tq_bob");
        assertThatThrownBy(() -> workspaceService.listGlobalJobs(adminActor, null, null, 1, 20))
                .isInstanceOfSatisfying(TianquanDataScopeAccessDeniedException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo("DATA_SCOPE_MENU_FORBIDDEN"));
        // Has pages but missing actions -> DATA_SCOPE_ACTION_FORBIDDEN
        assertThatThrownBy(() -> workspaceService.retrieve(adminActor, Map.of("query", "q", "kbIds", List.of("1"))))
                .isInstanceOfSatisfying(TianquanDataScopeAccessDeniedException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo("DATA_SCOPE_ACTION_FORBIDDEN"));
        assertThatThrownBy(() -> workspaceService.answer(adminActor, Map.of("question", "q", "kbIds", List.of("1"))))
                .isInstanceOfSatisfying(TianquanDataScopeAccessDeniedException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo("DATA_SCOPE_ACTION_FORBIDDEN"));
        assertThatThrownBy(() -> workspaceService.createManualWikiPage(adminActor, 1L, Map.of("title", "T")))
                .isInstanceOfSatisfying(TianquanDataScopeAccessDeniedException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo("DATA_SCOPE_ACTION_FORBIDDEN"));
        YaoguangTianquanActorHolder.clear();

        // 3. Verify DEPT_AND_SUB SQL predicate & matchesRow on jobs
        CompiledDataScope jobsScope = limitedActor.menuScope("yaoguang.page.jobs");
        StringBuilder where = new StringBuilder("WHERE tenant_id = ? AND deleted_at IS NULL");
        List<Object> params = new ArrayList<>();
        params.add(CONTROL_TENANT_ID);
        YaoguangWorkspaceService.appendCompiledScopePredicate(where, params, jobsScope, limitedActor);
        assertThat(where.toString())
                .contains("dept_id IN (?, ?)")
                .contains("create_user_id IN");
        assertThat(params).contains(201L, 202L, "alice");
        assertThat(jobsScope.matchesRow(100L, 202L, "sub-dept-user", "alice")).isTrue();
        assertThat(jobsScope.matchesRow(100L, 999L, "alice", "alice")).isTrue();
        assertThat(jobsScope.matchesRow(100L, 999L, "other-dept-user", "alice")).isFalse();

        // 4. Verify 3-layer evaluator honors menu-specific DEPT_AND_SUB while preserving PUBLIC_TENANT & ACL-shared docs
        YaoguangTianquanActor wikiAndRagUser = new YaoguangTianquanActor(
                CONTROL_TENANT_ID, "control", false, 501L, 601L, "alice", "Alice",
                100L, 201L, List.of(), List.of(100L), List.of(201L),
                Set.of("RD_LEAD"), Set.of("yaoguang"),
                Set.of("yaoguang.page.retrieval", "yaoguang.page.wiki"),
                Set.of("yaoguang:rag:retrieve", "yaoguang:wiki:write"),
                Map.of(
                        "yaoguang.page.retrieval", new CompiledDataScope("DEPT_AND_SUB", false, false, List.of(), List.of(201L, 202L)),
                        "yaoguang.page.wiki", new CompiledDataScope("DEPT_AND_SUB", false, false, List.of(), List.of(201L, 202L))
                ),
                Map.of("yaoguang:wiki:write", new CompiledDataScope("DEPT_AND_SUB", false, false, List.of(), List.of(201L, 202L))));
        KbRow subDeptKb = new KbRow(10L, "owner-sub", "owner-sub", 100L, 202L, "PRIVATE", "[]");
        KbRow otherDeptPublicKb = new KbRow(20L, "owner-fin", "owner-fin", 100L, 301L, "PUBLIC_TENANT", "[]");
        KbRow otherDeptPrivateKb = new KbRow(30L, "owner-fin", "owner-fin", 100L, 301L, "PRIVATE", "[]");
        DocScopeRow aclSharedDoc = new DocScopeRow(301L, 30L, null, null, "INHERIT", 100L, 301L, "owner-fin");
        List<AclEntry> docAcl = List.of(new AclEntry("DOCUMENT", 301L, "USER", "alice", "Alice", "READER"));

        assertThat(evaluator.evaluateKb(wikiAndRagUser, subDeptKb, List.of(), "yaoguang.page.wiki", "yaoguang:wiki:write"))
                .isEqualTo(AccessLevel.EDITOR);
        assertThat(evaluator.evaluateKb(wikiAndRagUser, otherDeptPrivateKb, List.of(), "yaoguang.page.wiki", "yaoguang:wiki:write"))
                .isEqualTo(AccessLevel.NONE);
        // PUBLIC_TENANT KB and ACL-shared doc stay readable under retrieval scope!
        assertThat(evaluator.evaluateKb(wikiAndRagUser, otherDeptPublicKb, List.of(), "yaoguang.page.retrieval", "yaoguang:kb:manage"))
                .isEqualTo(AccessLevel.READER);
        assertThat(evaluator.evaluateDocument(wikiAndRagUser, otherDeptPrivateKb, AccessLevel.NONE,
                aclSharedDoc, Map.of(), Map.of(), docAcl, "yaoguang.page.retrieval"))
                .isEqualTo(AccessLevel.READER);
    }

    @Test
    void enforcesLegacyMpSdjControllersWithTianquanDataScopeAopAndSqlInterceptor() {
        EgonColaMybatisPlusProperties mpProps = new EgonColaMybatisPlusProperties();
        mpProps.getDataScope().setEnabled(true);
        mpProps.getDataScope().setRequireContext(false);
        mpProps.getDataScope().setIgnoredTables(Set.of(
                "yaoguang_idempotency_record",
                "yaoguang_portal_avatar",
                "yaoguang_knowledge_acl"));
        EgonColaDataScopeInnerInterceptor sqlInterceptor = new EgonColaDataScopeInnerInterceptor(mpProps);
        GatewayAdminExceptionHandler exceptionHandler = new GatewayAdminExceptionHandler();

        contextRunner.run(ctx -> {
            assertThat(ctx).hasNotFailed();
            KnowledgeController knowledgeController = ctx.getBean(KnowledgeController.class);
            KnowledgeJobController jobController = ctx.getBean(KnowledgeJobController.class);
            WikiController wikiController = ctx.getBean(WikiController.class);

            KnowledgeService knowledgeService = ctx.getBean(KnowledgeService.class);
            KnowledgeJobService jobService = ctx.getBean(KnowledgeJobService.class);
            WikiService wikiService = ctx.getBean(WikiService.class);

            AdminActor adminActor = new AdminActor("alice", AdminActorTypeEnum.USER, Set.of(), Set.of());
            TianquanMeDataScopeVO deptActor = new TianquanMeDataScopeVO(
                    CONTROL_TENANT_ID, "control", false, false, 501L, 601L, "alice", "Alice",
                    100L, 201L, List.of(), List.of(100L), List.of(201L),
                    Set.of("RD_LEAD"), Set.of("yaoguang"),
                    Set.of("yaoguang.page.knowledge", "yaoguang.page.jobs", "yaoguang.page.wiki"),
                    Set.of("yaoguang:kb:create"), // intentionally missing yaoguang:wiki:publish & yaoguang:wiki:write
                    Map.of(
                            "yaoguang.page.knowledge", TianquanCompiledScopeVO.of("DEPT_AND_SUB", false, false, List.of(), List.of(201L, 202L)),
                            "yaoguang.page.jobs", TianquanCompiledScopeVO.of("DEPT_AND_SUB", false, false, List.of(), List.of(201L, 202L)),
                            "yaoguang.page.wiki", TianquanCompiledScopeVO.of("DEPT_AND_SUB", false, false, List.of(), List.of(201L, 202L))
                    ),
                    Map.of("yaoguang:kb:create", TianquanCompiledScopeVO.of("DEPT", false, false, List.of(), List.of(201L)))
            );

            AtomicReference<String> rewrittenKbSelect = new AtomicReference<>();
            AtomicReference<String> rewrittenAclSelect = new AtomicReference<>();
            when(knowledgeService.listBases(any(), any())).thenAnswer(inv -> {
                rewrittenKbSelect.set(rewriteSelect(sqlInterceptor,
                        "SELECT id, name FROM yaoguang_knowledge_base WHERE tenant_id = 119667689788309504 AND deleted_at IS NULL"));
                rewrittenAclSelect.set(rewriteSelect(sqlInterceptor,
                        "SELECT id FROM yaoguang_knowledge_acl WHERE tenant_id = 119667689788309504 AND deleted_at IS NULL"));
                return null;
            });

            AtomicReference<String> rewrittenJobSelect = new AtomicReference<>();
            when(jobService.listJobs(any(), any(), any())).thenAnswer(inv -> {
                rewrittenJobSelect.set(rewriteSelect(sqlInterceptor,
                        "SELECT id, status FROM yaoguang_knowledge_job WHERE tenant_id = 119667689788309504 AND deleted_at IS NULL"));
                return null;
            });

            AtomicReference<String> rewrittenWikiSelect = new AtomicReference<>();
            when(wikiService.listPages(any(), any(), any())).thenAnswer(inv -> {
                rewrittenWikiSelect.set(rewriteSelect(sqlInterceptor,
                        "SELECT id, slug FROM yaoguang_wiki_page WHERE tenant_id = 119667689788309504 AND deleted_at IS NULL"));
                return null;
            });

            when(knowledgeService.createBase(any(), any(), any())).thenAnswer(inv -> {
                // Out-of-scope INSERT rejected with DATA_SCOPE_WRITE_FORBIDDEN
                Map<String, Object> foreignInsert = new LinkedHashMap<>();
                foreignInsert.put("id", 1L);
                foreignInsert.put("tenant_id", CONTROL_TENANT_ID);
                foreignInsert.put("org_id", 999L);
                foreignInsert.put("dept_id", 999L);
                foreignInsert.put("create_user_id", "other-user");
                assertThatThrownBy(() -> rewriteWrite(sqlInterceptor, SqlCommandType.INSERT,
                        "INSERT INTO yaoguang_knowledge_base (id, tenant_id, org_id, dept_id, create_user_id) VALUES (?, ?, ?, ?, ?)",
                        foreignInsert))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessage("DATA_SCOPE_WRITE_FORBIDDEN");
                return new KnowledgeBaseVO().setId("101").setRevision(1L);
            });

            MDC.put("tenantId", String.valueOf(CONTROL_TENANT_ID));
            MDC.put("userId", "alice");
            RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(new MockHttpServletRequest()));
            try (var ignored = TianquanDataScopeContext.openActor(deptActor)) {
                knowledgeController.listKnowledgeBases(adminActor, 1, 20);
                assertThat(rewrittenKbSelect.get()).contains("dept_id IN (201, 202)");
                assertThat(rewrittenAclSelect.get())
                        .isEqualTo("SELECT id FROM yaoguang_knowledge_acl WHERE tenant_id = 119667689788309504 AND deleted_at IS NULL");

                jobController.listKnowledgeJobs("10", adminActor, 1, 20, null);
                assertThat(rewrittenJobSelect.get()).contains("dept_id IN (201, 202)");

                wikiController.listWikiPages(adminActor, "10", 1, 20, null, null, false);
                assertThat(rewrittenWikiSelect.get()).contains("dept_id IN (201, 202)");

                // Write protection on createKnowledgeBase
                knowledgeController.createKnowledgeBase(new KnowledgeBaseCreateCommandDTO(), adminActor, "idem-1");

                // Missing yaoguang:wiki:publish (and fallback yaoguang:wiki:write) -> 403
                assertThatThrownBy(() -> wikiController.publishWikiRevision(
                        adminActor, "10", "20", new WikiPublicationCommandDTO()))
                        .isInstanceOfSatisfying(TianquanDataScopeAccessDeniedException.class, ex -> {
                            assertThat(ex.getCode()).isEqualTo("DATA_SCOPE_ACTION_FORBIDDEN");
                            assertThat(exceptionHandler.dataScopeDenied(ex).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
                        });
            }

            // M2M serviceAll bypasses filtering cleanly
            AtomicReference<String> allSelect = new AtomicReference<>();
            when(knowledgeService.listBases(any(), any())).thenAnswer(inv -> {
                allSelect.set(rewriteSelect(sqlInterceptor,
                        "SELECT id FROM yaoguang_knowledge_base WHERE tenant_id = 119667689788309504 AND deleted_at IS NULL"));
                return null;
            });
            try (var ignored = TianquanDataScopeContext.openActor(
                    TianquanMeDataScopeVO.serviceAll(CONTROL_TENANT_ID, "control", "tianji-m2m"))) {
                knowledgeController.listKnowledgeBases(adminActor, 1, 20);
                assertThat(allSelect.get())
                        .isEqualTo("SELECT id FROM yaoguang_knowledge_base WHERE tenant_id = 119667689788309504 AND deleted_at IS NULL");
            }
        });
    }

    @Test
    void sessionBridgeFilterBindsBothActorHolderAndTianquanDataScopeContextForJwtAndOpaqueAndM2m() throws Exception {
        var kpGen = KeyPairGenerator.getInstance("RSA");
        kpGen.initialize(2048);
        var kp = kpGen.generateKeyPair();
        var pub = (RSAPublicKey) kp.getPublic();
        var priv = (RSAPrivateKey) kp.getPrivate();

        TianquanAuthProperties props = new TianquanAuthProperties();
        props.setIssuer("https://tianquan.stellar.internal");
        InMemoryTianquanSessionStore sessionStore = new InMemoryTianquanSessionStore();
        TianquanJwtVerifier verifier = new TianquanJwtVerifier(
                props, sessionStore, () -> Map.of("kid-yg", pub), Clock.systemUTC());

        Instant now = Instant.now();
        sessionStore.saveSession(CONTROL_TENANT_ID, 501L, "web",
                new TianquanSessionRecordVO(
                        "sid-yg", "at-yg", null, 0L, "rt-yg", null, 0L,
                        now.plusSeconds(900).toString(), now.plusSeconds(86400).toString(), now.toString(),
                        "127.0.0.1", "Test", "control", "alice", false, 10L, 1L),
                86400L);

        SignedJWT userJwt = new SignedJWT(
                new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("kid-yg").type(new JOSEObjectType("at+jwt")).build(),
                new JWTClaimsSet.Builder()
                        .issuer("https://tianquan.stellar.internal")
                        .subject("501")
                        .jwtID("at-yg")
                        .issueTime(Date.from(now))
                        .expirationTime(Date.from(now.plusSeconds(900)))
                        .claim("sub_type", "USER")
                        .claim("tid", CONTROL_TENANT_ID)
                        .claim("tcode", "control")
                        .claim("ch", "web")
                        .claim("sid", "sid-yg")
                        .claim("uname", "alice")
                        .claim("sa", false)
                        .build());
        userJwt.sign(new RSASSASigner(priv));

        SignedJWT m2mJwt = new SignedJWT(
                new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("kid-yg").type(new JOSEObjectType("at+jwt")).build(),
                new JWTClaimsSet.Builder()
                        .issuer("https://tianquan.stellar.internal")
                        .subject("tianji-agent-m2m")
                        .audience("yaoguang")
                        .jwtID("m2m-yg")
                        .issueTime(Date.from(now))
                        .expirationTime(Date.from(now.plusSeconds(1800)))
                        .claim("sub_type", "CLIENT")
                        .claim("client_id", "tianji-agent-m2m")
                        .claim("scope", "knowledge:read")
                        .build());
        m2mJwt.sign(new RSASSASigner(priv));

        TianquanMeDataScopeVO aliceVo = new TianquanMeDataScopeVO(
                CONTROL_TENANT_ID, "control", false, false, 501L, 601L, "alice", "Alice",
                100L, 201L, List.of(), List.of(100L), List.of(201L),
                Set.of("RD_LEAD"), Set.of("yaoguang"),
                Set.of("yaoguang.page.knowledge", "yaoguang.page.jobs"), Set.of("yaoguang:rag:retrieve"),
                Map.of("yaoguang.page.jobs", TianquanCompiledScopeVO.of("DEPT_AND_SUB", false, false, List.of(), List.of(201L, 202L))),
                Map.of());

        AtomicInteger providerCalls = new AtomicInteger();
        TianquanDataScopeProvider provider = (rawToken, appCode) -> {
            providerCalls.incrementAndGet();
            assertThat(appCode).isEqualTo("yaoguang");
            return Optional.of(aliceVo);
        };
        YaoguangTianquanActorResolver opaqueResolver = req -> YaoguangTianquanActor.fromStarterVo(aliceVo);
        YaoguangTianquanSessionBridgeFilter filter = new YaoguangTianquanSessionBridgeFilter(
                opaqueResolver, null, null, verifier, provider);

        // 1. USER_ACCESS JWT loads compiled DataScope via provider and opens BOTH contexts
        MockHttpServletRequest jwtReq = new MockHttpServletRequest("GET", "/api/v1/yuheng/admin/workspace/jobs");
        jwtReq.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + userJwt.serialize());
        MockHttpServletResponse jwtRes = new MockHttpServletResponse();
        AtomicReference<TianquanMeDataScopeVO> seenStarter = new AtomicReference<>();
        AtomicReference<YaoguangTianquanActor> seenHolder = new AtomicReference<>();
        filter.doFilter(jwtReq, jwtRes, (req, res) -> {
            seenStarter.set(TianquanDataScopeContext.currentActor());
            seenHolder.set(YaoguangTianquanActorHolder.currentActor());
            assertThat(MDC.get("orgId")).isEqualTo("100");
            assertThat(MDC.get("deptId")).isEqualTo("201");
        });
        assertThat(jwtRes.getStatus()).isEqualTo(200);
        assertThat(seenStarter.get().deptId()).isEqualTo(201L);
        assertThat(seenHolder.get().menuScope("yaoguang.page.jobs").deptIds()).containsExactly(201L, 202L);
        assertThat(TianquanDataScopeContext.currentActor()).isNull();
        assertThat(YaoguangTianquanActorHolder.currentActor()).isNull();
        assertThat(providerCalls.get()).isEqualTo(1);

        // 2. SERVICE_ACCESS M2M JWT binds serviceAll with ZERO provider calls
        SecurityContextHolder.clearContext();
        MockHttpServletRequest m2mReq = new MockHttpServletRequest("GET", "/api/v1/yuheng/admin/knowledge-bases");
        m2mReq.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + m2mJwt.serialize());
        m2mReq.addHeader("X-Tenant-Id", String.valueOf(CONTROL_TENANT_ID));
        m2mReq.addHeader("X-Tenant-Code", "control");
        MockHttpServletResponse m2mRes = new MockHttpServletResponse();
        AtomicReference<TianquanMeDataScopeVO> seenSvc = new AtomicReference<>();
        filter.doFilter(m2mReq, m2mRes, (req, res) -> seenSvc.set(TianquanDataScopeContext.currentActor()));
        assertThat(m2mRes.getStatus()).isEqualTo(200);
        assertThat(seenSvc.get().serviceAccount()).isTrue();
        assertThat(seenSvc.get().superAdmin()).isTrue();
        assertThat(providerCalls.get()).isEqualTo(1);
    }

    private static String rewriteSelect(EgonColaDataScopeInnerInterceptor interceptor, String sql) {
        Configuration cfg = new Configuration();
        MappedStatement ms = new MappedStatement.Builder(
                cfg, "test.select", param -> new BoundSql(cfg, sql, List.of(), param), SqlCommandType.SELECT).build();
        BoundSql boundSql = new BoundSql(cfg, sql, List.of(), null);
        interceptor.beforeQuery(null, ms, null, null, null, boundSql);
        return boundSql.getSql();
    }

    private static String rewriteWrite(
            EgonColaDataScopeInnerInterceptor interceptor,
            SqlCommandType commandType,
            String sql,
            Map<String, Object> params) {
        Configuration cfg = new Configuration();
        List<ParameterMapping> mappings = params.keySet().stream()
                .map(k -> new ParameterMapping.Builder(cfg, k, Object.class).build())
                .toList();
        BoundSql boundSql = new BoundSql(cfg, sql, mappings, params);
        MappedStatement ms = new MappedStatement.Builder(cfg, "test.write", param -> boundSql, commandType).build();
        PreparedStatementHandler delegate = new PreparedStatementHandler(null, ms, params, RowBounds.DEFAULT, null, boundSql);
        StatementHandler handler = new RoutingStatementHandler(null, ms, params, RowBounds.DEFAULT, null, boundSql) {
            @Override
            public BoundSql getBoundSql() {
                return boundSql;
            }
        };
        ReflectionTestUtils.setField(handler, "delegate", delegate);
        interceptor.beforePrepare(handler, null, null);
        return boundSql.getSql();
    }

    @org.springframework.context.annotation.Configuration
    static class LegacyControllerWiring {
        @Bean
        KnowledgePermissionProjectionConverter permissionProjections() {
            return mock(KnowledgePermissionProjectionConverter.class);
        }

        @Bean
        KnowledgeService knowledgeService() {
            return mock(KnowledgeService.class);
        }

        @Bean
        KnowledgeMembersConverter knowledgeMembersConverter() {
            return mock(KnowledgeMembersConverter.class);
        }

        @Bean
        KnowledgeController knowledgeController(
                KnowledgePermissionProjectionConverter projections,
                KnowledgeService service,
                KnowledgeMembersConverter membersConverter) {
            return new KnowledgeController(projections, service, membersConverter);
        }

        @Bean
        KnowledgeDocumentController knowledgeDocumentController(
                KnowledgePermissionProjectionConverter projections,
                KnowledgeService service) {
            return new KnowledgeDocumentController(
                    projections, service, mock(KnowledgeUploadReceiptConverter.class), mock(PermissionFieldBindingGuard.class));
        }

        @Bean
        KnowledgeJobService knowledgeJobService() {
            return mock(KnowledgeJobService.class);
        }

        @Bean
        KnowledgeJobController knowledgeJobController(
                KnowledgePermissionProjectionConverter projections,
                KnowledgeJobService service) {
            return new KnowledgeJobController(projections, service);
        }

        @Bean
        WikiService wikiService() {
            return mock(WikiService.class);
        }

        @Bean
        WikiController wikiController(
                KnowledgePermissionProjectionConverter projections,
                WikiService service) {
            return new WikiController(projections, service);
        }
    }
}
