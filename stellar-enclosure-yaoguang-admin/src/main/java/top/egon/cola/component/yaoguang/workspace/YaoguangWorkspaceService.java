package top.egon.cola.component.yaoguang.workspace;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;
import top.egon.cola.component.common.core.exception.CommonException;
import top.egon.cola.component.common.id.snowflake.SnowflakeIdGenerator;
import top.egon.cola.component.yaoguang.admin.auth.tianquan.YaoguangTianquanActor;
import top.egon.cola.component.yaoguang.admin.auth.tianquan.YaoguangTianquanActorHolder;
import top.egon.cola.component.yaoguang.admin.auth.tianquan.YaoguangTianquanActorResolver;
import top.egon.cola.component.yaoguang.admin.config.GatewayPersistenceContextComponent;
import top.egon.cola.component.yaoguang.admin.knowledge.domain.dto.KnowledgeModelPolicyDTO;
import top.egon.cola.component.yaoguang.admin.knowledge.domain.enums.KnowledgeModelDeploymentEnum;
import top.egon.cola.component.yaoguang.admin.knowledge.domain.enums.KnowledgeModelKindEnum;
import top.egon.cola.component.yaoguang.admin.shared.domain.AdminActor;
import top.egon.cola.component.yaoguang.workspace.KnowledgeDataPermissionEvaluator.AccessLevel;
import top.egon.cola.component.yaoguang.workspace.KnowledgeDataPermissionEvaluator.AclEntry;
import top.egon.cola.component.yaoguang.workspace.KnowledgeDataPermissionEvaluator.DocScopeRow;
import top.egon.cola.component.yaoguang.workspace.KnowledgeDataPermissionEvaluator.FolderRow;
import top.egon.cola.component.yaoguang.workspace.KnowledgeDataPermissionEvaluator.KbRow;
import top.egon.cola.component.yaoguang.workspace.WorkspaceModelGatewayClient.RerankItem;
import top.egon.cola.component.yaoguang.workspace.WorkspaceModelGatewayClient.VisionImagePart;
import top.egon.cola.component.yaoguang.workspace.chunk.SmartFormatChunker;
import top.egon.cola.component.yaoguang.workspace.multimodal.MultimodalDocumentParser;
import top.egon.cola.component.yaoguang.workspace.multimodal.VisionSemanticExtractor;
import top.egon.cola.component.yaoguang.workspace.search.KnowledgeLexicalTokenizer;
import top.egon.cola.component.yaoguang.workspace.search.KnowledgeLexicalTokenizer.HybridWeights;
import top.egon.cola.component.yaoguang.workspace.storage.KnowledgeObjectStorage;
import top.egon.cola.component.yaoguang.workspace.storage.KnowledgeObjectStorage.StoredObject;
import top.egon.cola.component.yaoguang.workspace.storage.WorkspaceKnowledgeProperties;
import top.egon.cola.component.yaoguang.workspace.worker.WorkspaceMultimodalIngestionService;
import top.egon.cola.component.yaoguang.workspace.worker.WorkspaceMultimodalIngestionService.EnqueueReceipt;
import top.egon.cola.component.yaoguang.workspace.worker.WorkspaceMultimodalIngestionService.EnqueueRequest;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScopeAccessDeniedException;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScopeContext;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScopeSqlHelper;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanMeDataScopeVO;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.stream.Collectors;

/**
 * Enterprise Multi-Tenant, Hybrid-Search, and Multimodal Knowledge Workspace Service:
 * <ul>
 *   <li>Hard shard-routed multi-tenant isolation ({@code TENANT_PRIVATE}) + official {@code control}-maintained
 *       shared public vector bases ({@code PLATFORM_PUBLIC}, read-only and jointly searchable across all tenants).</li>
 *   <li>True Hybrid Search: 1024/1536d HNSW vector index scan + weighted A/B/C/D Chinese/code {@code tsvector} GIN FTS
 *       + dynamic Weighted RRF ($k=60$) + pluggable Cross-Encoder Reranker.</li>
 *   <li>Ceph RGW S3 object storage decoupling + Multimodal PDF/Office/Image decomposition, image-to-knowledge search,
 *       adjacent chunk window expansion, and Vision-Grounded Multimodal RAG QA.</li>
 * </ul>
 */
@Slf4j
@Service("yaoguangWorkspaceService")
@RequiredArgsConstructor
public class YaoguangWorkspaceService {

    private static final int RRF_K = 60;

    public record AssetStreamContent(
            String fileName,
            String mimeType,
            byte[] bytes
    ) {}

    private final DataSource dataSource;
    @Qualifier("gatewayTransactionManager")
    private final PlatformTransactionManager transactionManager;
    @Qualifier("gatewayPersistenceContextComponent")
    private final GatewayPersistenceContextComponent persistenceContext;
    private final WorkspaceTenantResolver tenantResolver;
    @Qualifier(WorkspaceKnowledgeProperties.BEAN_NAME)
    private final WorkspaceKnowledgeProperties workspaceProperties;
    private final KnowledgeDataPermissionEvaluator evaluator;
    private final WorkspaceModelGatewayClient modelGatewayClient;
    private final WorkspaceMultimodalIngestionService ingestionService;
    @Qualifier("knowledgeObjectStorage")
    private final KnowledgeObjectStorage objectStorage;
    private final KnowledgeLexicalTokenizer lexicalTokenizer;
    private final VisionSemanticExtractor visionExtractor;
    private final YaoguangTianquanActorResolver actorResolver;
    private final ObjectMapper objectMapper = new ObjectMapper();

    private JdbcTemplate jdbc() {
        return new JdbcTemplate(dataSource);
    }

    public YaoguangTianquanActor currentActor(AdminActor fallbackAdmin) {
        YaoguangTianquanActor actor = tenantResolver.resolveActor(fallbackAdmin);
        ingestionService.registerActiveTenant(tenantResolver.actorTenantId(actor));
        return actor;
    }

    private <T> T callInTenant(long targetTenantId, String actorUsername, Callable<T> action) {
        try {
            return persistenceContext.callAsTenant(targetTenantId, actorUsername, action);
        } catch (RuntimeException re) {
            throw re;
        } catch (Exception ex) {
            throw new CommonException(500, "YAOGUANG_TENANT_CONTEXT_ERROR", ex.getMessage());
        }
    }

    private <T> T runTxInTenant(long targetTenantId, String actorUsername, Callable<T> action) {
        return callInTenant(targetTenantId, actorUsername, () ->
                new TransactionTemplate(transactionManager).execute(status -> {
                    try {
                        return action.call();
                    } catch (RuntimeException re) {
                        throw re;
                    } catch (Exception ex) {
                        throw new CommonException(500, "YAOGUANG_TX_ERROR", ex.getMessage());
                    }
                }));
    }

    // ==================== 1. Data Scope, Principals & Models ====================

    public Map<String, Object> getMyDataScope(AdminActor adminActor) {
        YaoguangTianquanActor actor = currentActor(adminActor);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tenantId", tenantResolver.actorTenantId(actor));
        out.put("tenantCode", actor.tenantCode());
        out.put("isControlTenant", tenantResolver.isControlTenant(actor));
        out.put("canMaintainPlatformPublic", tenantResolver.canMaintainPlatformPublic(actor));
        out.put("controlTenantCode", tenantResolver.controlTenantCode());
        out.put("superAdmin", actor.superAdmin());
        out.put("tenantAdmin", actor.tenantAdmin());
        out.put("userId", actor.userId());
        out.put("username", actor.username());
        out.put("realName", actor.realName());
        out.put("orgId", actor.orgId());
        out.put("deptId", actor.deptId());
        out.put("extraDeptIds", actor.extraDeptIds());
        out.put("roleCodes", actor.roleCodes());
        out.put("pageCodes", actor.pageCodes());
        out.put("actionCodes", actor.actionCodes());
        Map<String, YaoguangTianquanActor.CompiledDataScope> effectiveMenuScopes = actor.menuScopes();
        if ((effectiveMenuScopes == null || effectiveMenuScopes.isEmpty()) && actor.tenantAdmin()) {
            effectiveMenuScopes = Map.of("yaoguang.page.knowledge", YaoguangTianquanActor.CompiledDataScope.allScope());
        }
        out.put("menuScopes", effectiveMenuScopes);
        out.put("actionScopes", actor.actionScopes());
        return out;
    }

    public Map<String, Object> getAclPrincipals() {
        return actorResolver.fetchAclPrincipals(YaoguangTianquanActorHolder.currentToken());
    }

    public List<Map<String, Object>> listAvailableModels() {
        return modelGatewayClient.listPublishedModels();
    }

    // ==================== 2. Multi-Tenant + Official Public Knowledge Bases ====================

    public List<Map<String, Object>> listKnowledgeBases(AdminActor adminActor, String search) {
        return listKnowledgeBases(adminActor, search, null);
    }

    public Map<String, Object> getKnowledgeBase(AdminActor adminActor, long kbId) {
        YaoguangTianquanActor actor = currentActor(adminActor);
        KbScopeContext ctx = loadKbScopeContext(actor, kbId, false);
        if (!ctx.kbLevel.atLeast(AccessLevel.READER) && ctx.visibleFolders.isEmpty()) {
            throw forbidden("当前账号无权访问该知识库");
        }
        return callInTenant(ctx.ownerTenantId, actor.username(), () -> {
            List<Map<String, Object>> items = queryTenantKnowledgeBases(
                    actor, ctx.ownerTenantId, ctx.crossTenantPublicRead, "", "");
            return items.stream()
                    .filter(m -> String.valueOf(kbId).equals(String.valueOf(m.get("id"))))
                    .findFirst()
                    .orElseThrow(() -> notFound("知识库不存在"));
        });
    }

    public List<Map<String, Object>> listKnowledgeBases(AdminActor adminActor, String search, String scopeFilter) {
        YaoguangTianquanActor actor = currentActor(adminActor);
        long actorTid = tenantResolver.actorTenantId(actor);
        long controlTid = tenantResolver.controlTenantId();
        String needle = search == null ? "" : search.trim().toLowerCase(Locale.ROOT);
        String wantScope = scopeFilter == null ? "" : scopeFilter.trim().toUpperCase(Locale.ROOT);

        List<Map<String, Object>> out = new ArrayList<>();

        // 1. Load KBs owned by actor's own tenant shard (private KBs, plus control's public KBs if actor IS control)
        out.addAll(callInTenant(actorTid, actor.username(),
                () -> queryTenantKnowledgeBases(actor, actorTid, false, needle, wantScope)));

        // 2. If actor is a non-control tenant, also merge control's official PLATFORM_PUBLIC vector bases (read-only)
        if (actorTid != controlTid && !WorkspaceTenantResolver.SCOPE_TENANT_PRIVATE.equals(wantScope)) {
            Set<String> seenIds = out.stream().map(m -> String.valueOf(m.get("id"))).collect(Collectors.toSet());
            List<Map<String, Object>> publicKbs = callInTenant(controlTid, actor.username(),
                    () -> queryTenantKnowledgeBases(actor, controlTid, true, needle, wantScope));
            for (Map<String, Object> pub : publicKbs) {
                if (seenIds.add(String.valueOf(pub.get("id")))) {
                    out.add(pub);
                }
            }
        }

        // Put official PLATFORM_PUBLIC KBs or newest KBs cleanly ordered
        out.sort((a, b) -> {
            boolean aPub = WorkspaceTenantResolver.SCOPE_PLATFORM_PUBLIC.equals(a.get("kbScope"));
            boolean bPub = WorkspaceTenantResolver.SCOPE_PLATFORM_PUBLIC.equals(b.get("kbScope"));
            if (aPub != bPub) {
                return aPub ? -1 : 1;
            }
            return String.valueOf(b.getOrDefault("createdAt", ""))
                    .compareTo(String.valueOf(a.getOrDefault("createdAt", "")));
        });
        return out;
    }

    private List<Map<String, Object>> queryTenantKnowledgeBases(
            YaoguangTianquanActor actor,
            long shardTenantId,
            boolean onlyPlatformPublicCrossTenant,
            String needle,
            String wantScope) {
        JdbcTemplate jdbc = jdbc();
        String scopePredicate = onlyPlatformPublicCrossTenant
                ? " AND kb_scope = 'PLATFORM_PUBLIC' "
                : "";
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, tenant_id, name, description, owner_actor_id, create_user_id, members::text AS members_json, "
                        + "egress_policy, chat_model, vision_model, embedding_model, embedding_space_id, dimensions, "
                        + "kb_scope, chunk_strategy, chunk_size, chunk_overlap, revision, "
                        + "org_id, dept_id, visibility, create_time, update_time "
                        + "FROM yaoguang_knowledge_base WHERE tenant_id = ? AND deleted_at IS NULL"
                        + scopePredicate
                        + " ORDER BY create_time DESC, id DESC",
                shardTenantId);
        if (rows.isEmpty()) {
            return List.of();
        }
        Map<Long, List<AclEntry>> kbAcls = onlyPlatformPublicCrossTenant
                ? Map.of()
                : loadAclsByResource(shardTenantId, "KB");
        Map<Long, Integer> docCounts = loadCountMap(
                "SELECT kb_id AS k, COUNT(*) AS c FROM yaoguang_knowledge_document WHERE tenant_id = ? AND deleted_at IS NULL GROUP BY kb_id",
                shardTenantId);
        Map<Long, Integer> chunkCounts = loadCountMap(
                "SELECT kb_id AS k, COUNT(*) AS c FROM yaoguang_knowledge_chunk WHERE tenant_id = ? AND deleted_at IS NULL GROUP BY kb_id",
                shardTenantId);
        Map<Long, Integer> folderCounts = loadCountMap(
                "SELECT kb_id AS k, COUNT(*) AS c FROM yaoguang_knowledge_folder WHERE tenant_id = ? AND deleted_at IS NULL GROUP BY kb_id",
                shardTenantId);
        Map<Long, Integer> assetCounts = loadCountMap(
                "SELECT kb_id AS k, COUNT(*) AS c FROM yaoguang_knowledge_asset WHERE tenant_id = ? AND deleted_at IS NULL GROUP BY kb_id",
                shardTenantId);

        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            long kbId = toLong(r.get("id"));
            String name = str(r.get("name"));
            String kbScope = tenantResolver.normalizeKbScope(str(r.get("kb_scope")));
            if (!wantScope.isEmpty() && !"ALL".equals(wantScope) && !wantScope.equals(kbScope)) {
                continue;
            }
            if (!needle.isEmpty() && !name.toLowerCase(Locale.ROOT).contains(needle)
                    && !str(r.get("description")).toLowerCase(Locale.ROOT).contains(needle)) {
                continue;
            }

            AccessLevel level;
            boolean readOnly;
            if (onlyPlatformPublicCrossTenant) {
                level = AccessLevel.READER;
                readOnly = true;
            } else if (WorkspaceTenantResolver.SCOPE_PLATFORM_PUBLIC.equals(kbScope)) {
                boolean canMaintain = tenantResolver.canMaintainPlatformPublic(actor);
                level = canMaintain ? AccessLevel.MANAGER : AccessLevel.READER;
                readOnly = !canMaintain;
            } else {
                KbRow kbRow = toKbRow(r);
                level = evaluator.evaluateKb(actor, kbRow, kbAcls.getOrDefault(kbId, List.of()),
                        "yaoguang.page.knowledge", "yaoguang:kb:manage");
                if (!level.atLeast(AccessLevel.READER)) {
                    continue;
                }
                readOnly = !level.atLeast(AccessLevel.EDITOR);
            }

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", String.valueOf(kbId));
            item.put("tenantId", String.valueOf(shardTenantId));
            item.put("kbScope", kbScope);
            item.put("officialPublic", WorkspaceTenantResolver.SCOPE_PLATFORM_PUBLIC.equals(kbScope));
            item.put("ownerTenantCode", WorkspaceTenantResolver.SCOPE_PLATFORM_PUBLIC.equals(kbScope)
                    ? tenantResolver.controlTenantCode()
                    : actor.tenantCode());
            item.put("readOnly", readOnly);
            item.put("name", name);
            item.put("description", str(r.get("description")));
            item.put("ownerActorId", str(r.get("owner_actor_id")));
            item.put("egressPolicy", str(r.get("egress_policy")));
            item.put("chatModel", str(r.get("chat_model")));
            item.put("visionModel", str(r.get("vision_model")));
            item.put("embeddingModel", str(r.get("embedding_model")));
            item.put("embeddingSpaceId", str(r.get("embedding_space_id")));
            item.put("dimensions", r.get("dimensions"));
            item.put("chunkStrategy", strOrDefault(r.get("chunk_strategy"), "AUTO"));
            item.put("chunkSize", toInt(r.get("chunk_size"), 800));
            item.put("chunkOverlap", toInt(r.get("chunk_overlap"), 120));
            item.put("revision", r.get("revision"));
            item.put("orgId", toLongNullable(r.get("org_id")));
            item.put("deptId", toLongNullable(r.get("dept_id")));
            item.put("visibility", strOrDefault(r.get("visibility"), "PRIVATE"));
            item.put("myRole", level == AccessLevel.MANAGER ? "OWNER" : level.name());
            item.put("effectiveRole", level.name());
            item.put("documentCount", docCounts.getOrDefault(kbId, 0));
            item.put("chunkCount", chunkCounts.getOrDefault(kbId, 0));
            item.put("folderCount", folderCounts.getOrDefault(kbId, 0));
            item.put("assetCount", assetCounts.getOrDefault(kbId, 0));
            item.put("createdAt", iso(r.get("create_time")));
            item.put("updatedAt", iso(r.get("update_time")));
            items.add(item);
        }
        return items;
    }

    public Map<String, Object> createKnowledgeBase(
            AdminActor adminActor,
            Map<String, Object> body,
            String idempotencyKey) {
        YaoguangTianquanActor actor = currentActor(adminActor);
        if (!actor.superAdmin()
                && !actor.tenantAdmin()
                && !actor.hasAction("yaoguang:kb:create")
                && !actor.hasAction("yaoguang:kb:write")
                && !actor.hasAction("yuheng:knowledge:write")
                && !actor.hasAction("yuheng:knowledge:admin")) {
            throw forbidden("当前账号无权新建知识库");
        }
        String kbScope = tenantResolver.normalizeKbScope(str(body.get("kbScope")));
        tenantResolver.assertCanCreateScope(actor, kbScope);

        String name = requireText(body, "name", "知识库名称不能为空");
        String description = str(body.get("description"));
        String rawEgress = strOrDefault(body.get("egressPolicy"), "LOCAL_ONLY").toUpperCase(Locale.ROOT);
        String egressPolicy = "CLOUD_ALLOWED".equals(rawEgress) ? "CLOUD_ALLOWED" : "LOCAL_ONLY";
        String chatModelKey = strOrDefault(body.get("chatModel"), "openai-chat").trim();
        if (!chatModelKey.matches("[a-zA-Z0-9][a-zA-Z0-9._:/-]{0,127}")) {
            throw badRequest("对话模型别名格式不合法");
        }
        String embeddingModelKey = requireText(body, "embeddingModel", "请选择嵌入模型");
        String visionModelKey = str(body.get("visionModel")).trim();

        // Resolve embedding space & dimensions from Yuheng model policy gateway
        ResolvedEmbeddingModel embPolicy = resolveEmbeddingModelPolicy(embeddingModelKey);
        if (!visionModelKey.isEmpty() && !visionModelKey.matches("[a-zA-Z0-9][a-zA-Z0-9._:/-]{0,127}")) {
            throw badRequest("视觉模型别名格式不合法");
        }

        long targetTenantId = WorkspaceTenantResolver.SCOPE_PLATFORM_PUBLIC.equals(kbScope)
                ? tenantResolver.controlTenantId()
                : tenantResolver.actorTenantId(actor);
        String ownerActorId = actor.username() != null && !actor.username().isBlank()
                ? actor.username()
                : (adminActor != null && adminActor.actorId() != null ? adminActor.actorId() : "admin");
        Long orgId = toLongNullable(body.get("orgId"));
        if (orgId == null) orgId = actor.orgId();
        Long deptId = toLongNullable(body.get("deptId"));
        if (deptId == null) deptId = actor.deptId();
        String visibility = WorkspaceTenantResolver.SCOPE_PLATFORM_PUBLIC.equals(kbScope)
                ? "PUBLIC_TENANT"
                : normalizeVisibility(strOrDefault(body.get("visibility"), "PRIVATE"));
        String chunkStrategy = SmartFormatChunker.normalizeStrategy(strOrDefault(body.get("chunkStrategy"), "AUTO"));
        int chunkSize = Math.max(128, Math.min(4000, toInt(body.get("chunkSize"), 800)));
        int chunkOverlap = Math.max(0, Math.min(chunkSize / 2, toInt(body.get("chunkOverlap"), 120)));

        long kbId = nextLongId();
        List<Map<String, String>> initialMembers = List.of(Map.of("actorId", ownerActorId, "role", "OWNER"));
        String finalVisionModel = visionModelKey.isEmpty() ? null : visionModelKey;
        Long finalOrgId = orgId;
        Long finalDeptId = deptId;

        runTxInTenant(targetTenantId, ownerActorId, () -> {
            Timestamp now = Timestamp.from(Instant.now());
            jdbc().update(
                    "INSERT INTO yaoguang_knowledge_base ("
                            + "id, tenant_id, org_id, dept_id, create_user_id, create_time, update_user_id, update_time, version, "
                            + "name, description, owner_actor_id, members, egress_policy, chat_model, vision_model, "
                            + "embedding_model, embedding_space_id, dimensions, kb_scope, chunk_strategy, chunk_size, chunk_overlap, "
                            + "visibility, revision) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1)",
                    kbId, targetTenantId, safeOrg(finalOrgId), safeOrg(finalDeptId),
                    ownerActorId, now, ownerActorId, now,
                    name, description, ownerActorId, toJson(initialMembers),
                    egressPolicy, chatModelKey, finalVisionModel,
                    embeddingModelKey, embPolicy.embeddingSpaceId(), embPolicy.dimensions(),
                    kbScope, chunkStrategy, chunkSize, chunkOverlap, visibility);
            return null;
        });

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", String.valueOf(kbId));
        out.put("tenantId", String.valueOf(targetTenantId));
        out.put("kbScope", kbScope);
        out.put("officialPublic", WorkspaceTenantResolver.SCOPE_PLATFORM_PUBLIC.equals(kbScope));
        out.put("ownerTenantCode", WorkspaceTenantResolver.SCOPE_PLATFORM_PUBLIC.equals(kbScope)
                ? tenantResolver.controlTenantCode()
                : actor.tenantCode());
        out.put("readOnly", false);
        out.put("name", name);
        out.put("description", description);
        out.put("ownerActorId", ownerActorId);
        out.put("egressPolicy", egressPolicy);
        out.put("chatModel", chatModelKey);
        out.put("visionModel", visionModelKey);
        out.put("embeddingModel", embeddingModelKey);
        out.put("embeddingSpaceId", embPolicy.embeddingSpaceId());
        out.put("dimensions", embPolicy.dimensions());
        out.put("chunkStrategy", chunkStrategy);
        out.put("chunkSize", chunkSize);
        out.put("chunkOverlap", chunkOverlap);
        out.put("revision", 1L);
        out.put("orgId", finalOrgId);
        out.put("deptId", finalDeptId);
        out.put("visibility", visibility);
        out.put("myRole", "OWNER");
        out.put("effectiveRole", "MANAGER");
        out.put("documentCount", 0);
        out.put("chunkCount", 0);
        out.put("folderCount", 0);
        out.put("assetCount", 0);
        out.put("createdAt", Instant.now().toString());
        out.put("updatedAt", Instant.now().toString());
        return out;
    }

    public Map<String, Object> updateKnowledgeBase(AdminActor adminActor, long kbId, Map<String, Object> body) {
        YaoguangTianquanActor actor = currentActor(adminActor);
        KbScopeContext ctx = loadKbScopeContext(actor, kbId, true);
        if (!ctx.kbLevel.atLeast(AccessLevel.MANAGER)) {
            throw forbidden("只有知识库管理员可以修改知识库配置");
        }
        return runTxInTenant(ctx.ownerTenantId, actor.username(), () -> {
            Map<String, Object> existing = requireOne(
                    "SELECT id, name, description, egress_policy, chat_model, vision_model, visibility, "
                            + "kb_scope, chunk_strategy, chunk_size, chunk_overlap "
                            + "FROM yaoguang_knowledge_base WHERE tenant_id = ? AND id = ? AND deleted_at IS NULL",
                    ctx.ownerTenantId, kbId, "知识库不存在");
            String name = body.containsKey("name") ? requireText(body, "name", "知识库名称不能为空") : str(existing.get("name"));
            String desc = body.containsKey("description") ? str(body.get("description")) : str(existing.get("description"));
            String egress = body.containsKey("egressPolicy")
                    ? ("CLOUD_ALLOWED".equalsIgnoreCase(str(body.get("egressPolicy"))) ? "CLOUD_ALLOWED" : "LOCAL_ONLY")
                    : str(existing.get("egress_policy"));
            String chatModel = body.containsKey("chatModel") ? requireText(body, "chatModel", "对话模型不能为空") : str(existing.get("chat_model"));
            String visionModel = body.containsKey("visionModel") ? str(body.get("visionModel")) : str(existing.get("vision_model"));
            String visibility = body.containsKey("visibility") ? normalizeVisibility(str(body.get("visibility"))) : str(existing.get("visibility"));
            String kbScope = strOrDefault(existing.get("kb_scope"), WorkspaceTenantResolver.SCOPE_TENANT_PRIVATE);
            if (body.containsKey("kbScope")) {
                String nextScope = tenantResolver.normalizeKbScope(str(body.get("kbScope")));
                if (!nextScope.equals(kbScope)) {
                    tenantResolver.assertCanCreateScope(actor, WorkspaceTenantResolver.SCOPE_PLATFORM_PUBLIC);
                    if (ctx.ownerTenantId != tenantResolver.controlTenantId()) {
                        throw forbidden("仅官方 control 租户下的知识库可切换为官方公共能力向量库");
                    }
                    kbScope = nextScope;
                }
            }
            String chunkStrategy = body.containsKey("chunkStrategy")
                    ? SmartFormatChunker.normalizeStrategy(str(body.get("chunkStrategy")))
                    : strOrDefault(existing.get("chunk_strategy"), "AUTO");
            int chunkSize = body.containsKey("chunkSize")
                    ? Math.max(128, Math.min(4000, toInt(body.get("chunkSize"), 800)))
                    : toInt(existing.get("chunk_size"), 800);
            int chunkOverlap = body.containsKey("chunkOverlap")
                    ? Math.max(0, Math.min(chunkSize / 2, toInt(body.get("chunkOverlap"), 120)))
                    : toInt(existing.get("chunk_overlap"), 120);

            Timestamp now = Timestamp.from(Instant.now());
            jdbc().update(
                    "UPDATE yaoguang_knowledge_base SET name = ?, description = ?, egress_policy = ?, chat_model = ?, "
                            + "vision_model = ?, visibility = ?, kb_scope = ?, chunk_strategy = ?, chunk_size = ?, chunk_overlap = ?, "
                            + "update_user_id = ?, update_time = ?, revision = revision + 1, version = version + 1 "
                            + "WHERE tenant_id = ? AND id = ? AND deleted_at IS NULL",
                    name, desc, egress, chatModel, visionModel.isEmpty() ? null : visionModel,
                    visibility, kbScope, chunkStrategy, chunkSize, chunkOverlap,
                    actor.username(), now, ctx.ownerTenantId, kbId);
            return Map.of(
                    "id", String.valueOf(kbId),
                    "name", name,
                    "kbScope", kbScope,
                    "visionModel", visionModel,
                    "chunkStrategy", chunkStrategy,
                    "chunkSize", chunkSize,
                    "chunkOverlap", chunkOverlap);
        });
    }

    public void deleteKnowledgeBase(AdminActor adminActor, long kbId) {
        YaoguangTianquanActor actor = currentActor(adminActor);
        KbScopeContext ctx = loadKbScopeContext(actor, kbId, true);
        if (!ctx.kbLevel.atLeast(AccessLevel.MANAGER)) {
            throw forbidden("只有知识库管理员可以删除知识库");
        }
        runTxInTenant(ctx.ownerTenantId, actor.username(), () -> {
            Timestamp now = Timestamp.from(Instant.now());
            jdbc().update(
                    "UPDATE yaoguang_knowledge_base SET deleted_at = ?, update_user_id = ?, update_time = ?, version = version + 1 "
                            + "WHERE tenant_id = ? AND id = ? AND deleted_at IS NULL",
                    now, actor.username(), now, ctx.ownerTenantId, kbId);
            return null;
        });
    }

    // ==================== 3. Tenant-Isolated Hierarchical Knowledge Categories ====================

    public List<Map<String, Object>> listCategories(AdminActor adminActor) {
        YaoguangTianquanActor actor = currentActor(adminActor);
        long tid = tenantResolver.actorTenantId(actor);
        return callInTenant(tid, actor.username(), () -> {
            List<Map<String, Object>> rows = jdbc().queryForList(
                    "SELECT id, parent_id, tree_path, code, name, description, sort_order, status, org_id, dept_id, create_user_id, create_time, update_time "
                            + "FROM yaoguang_knowledge_category WHERE tenant_id = ? AND deleted_at IS NULL "
                            + "ORDER BY sort_order ASC, id ASC", tid);
            Map<Long, Integer> docCounts = loadCountMap(
                    "SELECT category_id AS k, COUNT(*) AS c FROM yaoguang_knowledge_document "
                            + "WHERE tenant_id = ? AND deleted_at IS NULL AND category_id IS NOT NULL GROUP BY category_id", tid);

            List<Map<String, Object>> out = new ArrayList<>();
            for (Map<String, Object> r : rows) {
                Long orgId = toLongNullable(r.get("org_id"));
                Long deptId = toLongNullable(r.get("dept_id"));
                String creator = str(r.get("create_user_id"));
                if (!evaluator.canReadCategory(actor, orgId, deptId, creator)) continue;
                long id = toLong(r.get("id"));
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("id", String.valueOf(id));
                item.put("parentId", r.get("parent_id") == null ? null : String.valueOf(toLong(r.get("parent_id"))));
                item.put("treePath", str(r.get("tree_path")));
                item.put("code", str(r.get("code")));
                item.put("name", str(r.get("name")));
                item.put("description", str(r.get("description")));
                item.put("sortOrder", toInt(r.get("sort_order"), 0));
                item.put("status", strOrDefault(r.get("status"), "ACTIVE"));
                item.put("orgId", orgId);
                item.put("deptId", deptId);
                item.put("documentCount", docCounts.getOrDefault(id, 0));
                item.put("canEdit", evaluator.canWriteCategory(actor, orgId, deptId, creator));
                item.put("createdAt", iso(r.get("create_time")));
                out.add(item);
            }
            return out;
        });
    }

    public Map<String, Object> createCategory(AdminActor adminActor, Map<String, Object> body) {
        YaoguangTianquanActor actor = currentActor(adminActor);
        long tid = tenantResolver.actorTenantId(actor);
        return runTxInTenant(tid, actor.username(), () -> {
            Long orgId = toLongNullable(body.get("orgId"));
            Long deptId = toLongNullable(body.get("deptId"));
            if (!actor.superAdmin()) {
                if (orgId == null) orgId = actor.orgId();
                if (deptId == null) deptId = actor.deptId();
            }
            if (!evaluator.canWriteCategory(actor, orgId, deptId, actor.username())) {
                throw forbidden("当前账号无权在此组织/部门范围创建知识分类");
            }
            String name = requireText(body, "name", "分类名称不能为空");
            String code = str(body.get("code"));
            if (code.isEmpty()) {
                code = "CAT_" + Long.toString(Math.abs(nextLongId()), 36).toUpperCase(Locale.ROOT);
            }
            Long parentId = toLongNullable(body.get("parentId"));
            String parentPath = "/";
            if (parentId != null) {
                List<String> ps = jdbc().queryForList(
                        "SELECT tree_path FROM yaoguang_knowledge_category WHERE tenant_id = ? AND id = ? AND deleted_at IS NULL",
                        String.class, tid, parentId);
                if (ps.isEmpty()) throw badRequest("上级分类不存在");
                parentPath = ps.getFirst();
            }
            long id = nextLongId();
            String treePath = parentPath + id + "/";
            Timestamp now = Timestamp.from(Instant.now());
            int sortOrder = toInt(body.get("sortOrder"), 10);
            jdbc().update(
                    "INSERT INTO yaoguang_knowledge_category (id, tenant_id, create_user_id, create_time, update_user_id, update_time, version, "
                            + "parent_id, tree_path, code, name, description, sort_order, status, org_id, dept_id) "
                            + "VALUES (?, ?, ?, ?, ?, ?, 0, ?, ?, ?, ?, ?, ?, 'ACTIVE', ?, ?)",
                    id, tid, actor.username(), now, actor.username(), now,
                    parentId, treePath, code, name, str(body.get("description")), sortOrder, safeOrg(orgId), safeOrg(deptId));
            return Map.of("id", String.valueOf(id), "code", code, "name", name, "treePath", treePath);
        });
    }

    public Map<String, Object> updateCategory(AdminActor adminActor, long categoryId, Map<String, Object> body) {
        YaoguangTianquanActor actor = currentActor(adminActor);
        long tid = tenantResolver.actorTenantId(actor);
        return runTxInTenant(tid, actor.username(), () -> {
            Map<String, Object> row = requireOne(
                    "SELECT id, parent_id, tree_path, code, name, description, sort_order, status, org_id, dept_id, create_user_id "
                            + "FROM yaoguang_knowledge_category WHERE tenant_id = ? AND id = ? AND deleted_at IS NULL",
                    tid, categoryId, "知识分类不存在");
            if (!evaluator.canWriteCategory(actor, toLongNullable(row.get("org_id")), toLongNullable(row.get("dept_id")), str(row.get("create_user_id")))) {
                throw forbidden("当前账号无权修改该知识分类");
            }
            String name = body.containsKey("name") ? requireText(body, "name", "分类名称不能为空") : str(row.get("name"));
            String desc = body.containsKey("description") ? str(body.get("description")) : str(row.get("description"));
            int sortOrder = body.containsKey("sortOrder") ? toInt(body.get("sortOrder"), 0) : toInt(row.get("sort_order"), 0);
            String status = body.containsKey("status")
                    ? ("DISABLED".equalsIgnoreCase(str(body.get("status"))) ? "DISABLED" : "ACTIVE")
                    : str(row.get("status"));
            jdbc().update(
                    "UPDATE yaoguang_knowledge_category SET name = ?, description = ?, sort_order = ?, status = ?, update_user_id = ?, update_time = ?, version = version + 1 "
                            + "WHERE tenant_id = ? AND id = ? AND deleted_at IS NULL",
                    name, desc, sortOrder, status, actor.username(), Timestamp.from(Instant.now()), tid, categoryId);
            return Map.of("id", String.valueOf(categoryId), "name", name, "status", status);
        });
    }

    public void deleteCategory(AdminActor adminActor, long categoryId) {
        YaoguangTianquanActor actor = currentActor(adminActor);
        long tid = tenantResolver.actorTenantId(actor);
        runTxInTenant(tid, actor.username(), () -> {
            Map<String, Object> row = requireOne(
                    "SELECT id, org_id, dept_id, create_user_id FROM yaoguang_knowledge_category WHERE tenant_id = ? AND id = ? AND deleted_at IS NULL",
                    tid, categoryId, "知识分类不存在");
            if (!evaluator.canWriteCategory(actor, toLongNullable(row.get("org_id")), toLongNullable(row.get("dept_id")), str(row.get("create_user_id")))) {
                throw forbidden("当前账号无权删除该知识分类");
            }
            Integer children = jdbc().queryForObject(
                    "SELECT COUNT(*) FROM yaoguang_knowledge_category WHERE tenant_id = ? AND parent_id = ? AND deleted_at IS NULL",
                    Integer.class, tid, categoryId);
            if (children != null && children > 0) {
                throw badRequest("请先删除或移走下级子分类");
            }
            Timestamp now = Timestamp.from(Instant.now());
            jdbc().update(
                    "UPDATE yaoguang_knowledge_category SET deleted_at = ?, update_user_id = ?, update_time = ?, version = version + 1 "
                            + "WHERE tenant_id = ? AND id = ? AND deleted_at IS NULL",
                    now, actor.username(), now, tid, categoryId);
            return null;
        });
    }

    // ==================== 4. Hierarchical Folder Trees Inside Knowledge Base ====================

    public List<Map<String, Object>> listFolders(AdminActor adminActor, long kbId) {
        YaoguangTianquanActor actor = currentActor(adminActor);
        KbScopeContext ctx = loadKbScopeContext(actor, kbId, false);
        if (!ctx.kbLevel.atLeast(AccessLevel.READER) && ctx.visibleFolders.isEmpty()) {
            throw forbidden("无权访问该知识库目录");
        }
        return callInTenant(ctx.ownerTenantId, actor.username(), () -> {
            Map<Long, Integer> readableDocCounts = new HashMap<>();
            for (DocScopeRow doc : loadKbDocScopeRows(ctx.ownerTenantId, kbId)) {
                if (doc.folderId() == null) continue;
                AccessLevel dl = evaluateDocAccess(actor, ctx, doc);
                if (dl.atLeast(AccessLevel.READER)) {
                    readableDocCounts.merge(doc.folderId(), 1, Integer::sum);
                }
            }

            List<Map<String, Object>> out = new ArrayList<>();
            for (FolderRow f : ctx.allFolders) {
                AccessLevel level = ctx.folderLevelById.getOrDefault(f.id(), AccessLevel.NONE);
                if (!level.atLeast(AccessLevel.READER)) continue;
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("id", String.valueOf(f.id()));
                item.put("kbId", String.valueOf(f.kbId()));
                item.put("parentId", f.parentId() == null ? null : String.valueOf(f.parentId()));
                item.put("treePath", f.treePath());
                item.put("name", f.name());
                item.put("sortOrder", f.sortOrder());
                item.put("accessMode", f.accessMode());
                item.put("orgId", f.orgId());
                item.put("deptId", f.deptId());
                item.put("effectiveRole", level.name());
                item.put("documentCount", readableDocCounts.getOrDefault(f.id(), 0));
                out.add(item);
            }
            return out;
        });
    }

    public Map<String, Object> createFolder(AdminActor adminActor, long kbId, Map<String, Object> body) {
        YaoguangTianquanActor actor = currentActor(adminActor);
        KbScopeContext ctx = loadKbScopeContext(actor, kbId, true);
        Long parentId = toLongNullable(body.get("parentId"));
        AccessLevel parentLevel = parentId != null
                ? ctx.folderLevelById.getOrDefault(parentId, AccessLevel.NONE)
                : ctx.kbLevel;
        if (!parentLevel.atLeast(AccessLevel.EDITOR)) {
            throw forbidden("当前账号无权在此目录下创建分组");
        }
        String parentPath = "/";
        if (parentId != null) {
            FolderRow parent = ctx.folderById.get(parentId);
            if (parent == null) throw badRequest("上级分组不存在");
            parentPath = parent.treePath();
        }
        String name = requireText(body, "name", "分组名称不能为空");
        String accessMode = normalizeAccessMode(strOrDefault(body.get("accessMode"), "INHERIT"));
        int sortOrder = toInt(body.get("sortOrder"), 10);
        Long orgId = toLongNullable(body.get("orgId"));
        if (orgId == null) orgId = actor.orgId();
        Long deptId = toLongNullable(body.get("deptId"));
        if (deptId == null) deptId = actor.deptId();

        long id = nextLongId();
        String treePath = parentPath + id + "/";
        Long finalOrgId = orgId;
        Long finalDeptId = deptId;
        runTxInTenant(ctx.ownerTenantId, actor.username(), () -> {
            Timestamp now = Timestamp.from(Instant.now());
            jdbc().update(
                    "INSERT INTO yaoguang_knowledge_folder (id, tenant_id, create_user_id, create_time, update_user_id, update_time, version, "
                            + "kb_id, parent_id, tree_path, name, sort_order, access_mode, org_id, dept_id) "
                            + "VALUES (?, ?, ?, ?, ?, ?, 0, ?, ?, ?, ?, ?, ?, ?, ?)",
                    id, ctx.ownerTenantId, actor.username(), now, actor.username(), now,
                    kbId, parentId, treePath, name, sortOrder, accessMode, safeOrg(finalOrgId), safeOrg(finalDeptId));
            return null;
        });
        return Map.of("id", String.valueOf(id), "kbId", String.valueOf(kbId), "name", name, "treePath", treePath, "accessMode", accessMode);
    }

    public Map<String, Object> updateFolder(AdminActor adminActor, long kbId, long folderId, Map<String, Object> body) {
        YaoguangTianquanActor actor = currentActor(adminActor);
        KbScopeContext ctx = loadKbScopeContext(actor, kbId, true);
        FolderRow existing = ctx.folderById.get(folderId);
        if (existing == null) throw notFound("目录分组不存在");
        AccessLevel level = ctx.folderLevelById.getOrDefault(folderId, AccessLevel.NONE);
        if (!level.atLeast(AccessLevel.EDITOR)) {
            throw forbidden("当前账号无权编辑该目录分组");
        }

        String name = body.containsKey("name") ? requireText(body, "name", "分组名称不能为空") : existing.name();
        int sortOrder = body.containsKey("sortOrder") ? toInt(body.get("sortOrder"), existing.sortOrder()) : existing.sortOrder();
        String accessMode = body.containsKey("accessMode") ? normalizeAccessMode(str(body.get("accessMode"))) : existing.accessMode();
        if (!accessMode.equals(existing.accessMode()) && !level.atLeast(AccessLevel.MANAGER)) {
            throw forbidden("只有目录或知识库管理员可以修改权限模式");
        }

        Long newParentId = body.containsKey("parentId") ? toLongNullable(body.get("parentId")) : existing.parentId();
        String oldPath = existing.treePath();
        String newPath = oldPath;
        if (!Objects.equals(newParentId, existing.parentId())) {
            if (Objects.equals(newParentId, folderId)) throw badRequest("不能将目录移动到自身之下");
            String parentPath = "/";
            if (newParentId != null) {
                FolderRow targetParent = ctx.folderById.get(newParentId);
                if (targetParent == null) throw badRequest("目标上级分组不存在");
                if (targetParent.treePath().startsWith(oldPath)) throw badRequest("不能将目录移动到其子孙目录之下");
                parentPath = targetParent.treePath();
            }
            newPath = parentPath + folderId + "/";
        }

        String finalNewPath = newPath;
        runTxInTenant(ctx.ownerTenantId, actor.username(), () -> {
            Timestamp now = Timestamp.from(Instant.now());
            jdbc().update(
                    "UPDATE yaoguang_knowledge_folder SET name = ?, parent_id = ?, tree_path = ?, sort_order = ?, access_mode = ?, "
                            + "update_user_id = ?, update_time = ?, version = version + 1 "
                            + "WHERE tenant_id = ? AND kb_id = ? AND id = ? AND deleted_at IS NULL",
                    name, newParentId, finalNewPath, sortOrder, accessMode, actor.username(), now, ctx.ownerTenantId, kbId, folderId);

            if (!finalNewPath.equals(oldPath)) {
                for (FolderRow child : ctx.allFolders) {
                    if (child.id() != folderId && child.treePath().startsWith(oldPath)) {
                        String updatedChildPath = finalNewPath + child.treePath().substring(oldPath.length());
                        jdbc().update(
                                "UPDATE yaoguang_knowledge_folder SET tree_path = ?, update_user_id = ?, update_time = ?, version = version + 1 "
                                        + "WHERE tenant_id = ? AND kb_id = ? AND id = ? AND deleted_at IS NULL",
                                updatedChildPath, actor.username(), now, ctx.ownerTenantId, kbId, child.id());
                    }
                }
            }
            return null;
        });
        return Map.of("id", String.valueOf(folderId), "name", name, "treePath", finalNewPath, "accessMode", accessMode);
    }

    public void deleteFolder(AdminActor adminActor, long kbId, long folderId) {
        YaoguangTianquanActor actor = currentActor(adminActor);
        KbScopeContext ctx = loadKbScopeContext(actor, kbId, true);
        FolderRow existing = ctx.folderById.get(folderId);
        if (existing == null) throw notFound("目录分组不存在");
        AccessLevel level = ctx.folderLevelById.getOrDefault(folderId, AccessLevel.NONE);
        if (!level.atLeast(AccessLevel.MANAGER)) {
            throw forbidden("只有目录或知识库管理员可以删除分组");
        }
        boolean hasChildFolders = ctx.allFolders.stream().anyMatch(f -> Objects.equals(f.parentId(), folderId));
        if (hasChildFolders) {
            throw badRequest("请先删除或移走下级子分组");
        }
        runTxInTenant(ctx.ownerTenantId, actor.username(), () -> {
            Timestamp now = Timestamp.from(Instant.now());
            jdbc().update(
                    "UPDATE yaoguang_knowledge_document SET folder_id = ?, update_user_id = ?, update_time = ? "
                            + "WHERE tenant_id = ? AND kb_id = ? AND folder_id = ? AND deleted_at IS NULL",
                    existing.parentId(), actor.username(), now, ctx.ownerTenantId, kbId, folderId);
            jdbc().update(
                    "UPDATE yaoguang_knowledge_folder SET deleted_at = ?, update_user_id = ?, update_time = ?, version = version + 1 "
                            + "WHERE tenant_id = ? AND kb_id = ? AND id = ? AND deleted_at IS NULL",
                    now, actor.username(), now, ctx.ownerTenantId, kbId, folderId);
            return null;
        });
    }

    // ==================== 5. Multimodal Documents, Assets & Chunks ====================

    public Map<String, Object> listDocuments(
            AdminActor adminActor,
            long kbId,
            Long folderId,
            boolean includeSubfolders,
            Long categoryId,
            String sourceType,
            String search,
            int page,
            int size) {
        YaoguangTianquanActor actor = currentActor(adminActor);
        KbScopeContext ctx = loadKbScopeContext(actor, kbId, false);

        final Set<Long> allowedFolderIds;
        if (folderId != null) {
            FolderRow targetFolder = ctx.folderById.get(folderId);
            if (targetFolder == null || !ctx.folderLevelById.getOrDefault(folderId, AccessLevel.NONE).atLeast(AccessLevel.READER)) {
                return Map.of("items", List.of(), "page", page, "size", size, "total", 0);
            }
            Set<Long> folderSet = new LinkedHashSet<>();
            folderSet.add(folderId);
            if (includeSubfolders) {
                for (FolderRow f : ctx.allFolders) {
                    if (f.treePath().startsWith(targetFolder.treePath())
                            && ctx.folderLevelById.getOrDefault(f.id(), AccessLevel.NONE).atLeast(AccessLevel.READER)) {
                        folderSet.add(f.id());
                    }
                }
            }
            allowedFolderIds = folderSet;
        } else {
            allowedFolderIds = null;
        }

        return callInTenant(ctx.ownerTenantId, actor.username(), () -> {
            long tid = ctx.ownerTenantId;
            Map<Long, String> categoryNames = loadCategoryNameMap(tid);
            Map<Long, Integer> chunkCountByRev = loadCountMap(
                    "SELECT revision_id AS k, COUNT(*) AS c FROM yaoguang_knowledge_chunk WHERE tenant_id = ? AND kb_id = ? AND deleted_at IS NULL GROUP BY revision_id",
                    tid, kbId);
            List<Map<String, Object>> rows = jdbc().queryForList(
                    "SELECT d.id, d.kb_id, d.file_name, d.title, d.source_type, d.folder_id, d.category_id, "
                            + "d.tags::text AS tags_json, d.rag_enabled, d.access_mode, d.org_id, d.dept_id, "
                            + "d.asset_count, d.chunk_strategy, d.active_revision_id, d.latest_job_id, d.revision, "
                            + "d.create_user_id, d.create_time, d.update_time, "
                            + "r.status AS rev_status, j.status AS job_status, j.stage AS job_stage "
                            + "FROM yaoguang_knowledge_document d "
                            + "LEFT JOIN yaoguang_knowledge_revision r ON r.id = d.active_revision_id AND r.tenant_id = d.tenant_id AND r.deleted_at IS NULL "
                            + "LEFT JOIN yaoguang_knowledge_job j ON j.id = d.latest_job_id AND j.tenant_id = d.tenant_id AND j.deleted_at IS NULL "
                            + "WHERE d.tenant_id = ? AND d.kb_id = ? AND d.deleted_at IS NULL "
                            + "ORDER BY d.update_time DESC, d.id DESC", tid, kbId);

            String needle = search == null ? "" : search.trim().toLowerCase(Locale.ROOT);
            String filterSrc = sourceType == null ? "" : sourceType.trim().toUpperCase(Locale.ROOT);
            List<Map<String, Object>> matched = new ArrayList<>();
            for (Map<String, Object> r : rows) {
                long docId = toLong(r.get("id"));
                Long docFolderId = toLongNullable(r.get("folder_id"));
                Long docCatId = toLongNullable(r.get("category_id"));
                if (allowedFolderIds != null && (docFolderId == null || !allowedFolderIds.contains(docFolderId))) continue;
                if (categoryId != null && !Objects.equals(docCatId, categoryId)) continue;
                String src = strOrDefault(r.get("source_type"), "FILE");
                if (!filterSrc.isEmpty() && !filterSrc.equalsIgnoreCase(src)) continue;

                String fileName = str(r.get("file_name"));
                String title = str(r.get("title"));
                if (title.isEmpty()) title = fileName;
                if (!needle.isEmpty()
                        && !title.toLowerCase(Locale.ROOT).contains(needle)
                        && !fileName.toLowerCase(Locale.ROOT).contains(needle)) {
                    continue;
                }

                DocScopeRow docScope = new DocScopeRow(docId, kbId, docFolderId, docCatId,
                        strOrDefault(r.get("access_mode"), "INHERIT"),
                        toLongNullable(r.get("org_id")), toLongNullable(r.get("dept_id")), str(r.get("create_user_id")));
                AccessLevel level = evaluateDocAccess(actor, ctx, docScope);
                if (!level.atLeast(AccessLevel.READER)) continue;

                Long activeRevId = toLongNullable(r.get("active_revision_id"));
                String derivedStatus = deriveDocStatus(activeRevId, str(r.get("job_status")));
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("id", String.valueOf(docId));
                item.put("kbId", String.valueOf(kbId));
                item.put("kbScope", ctx.kbScope);
                item.put("fileName", fileName);
                item.put("title", title);
                item.put("sourceType", src);
                item.put("folderId", docFolderId == null ? null : String.valueOf(docFolderId));
                item.put("folderName", docFolderId != null && ctx.folderById.containsKey(docFolderId) ? ctx.folderById.get(docFolderId).name() : "根目录");
                item.put("categoryId", docCatId == null ? null : String.valueOf(docCatId));
                item.put("categoryName", docCatId != null ? categoryNames.getOrDefault(docCatId, "") : "");
                item.put("tags", parseStringList(r.get("tags_json")));
                item.put("ragEnabled", !Boolean.FALSE.equals(r.get("rag_enabled")));
                item.put("accessMode", docScope.accessMode());
                item.put("orgId", docScope.orgId());
                item.put("deptId", docScope.deptId());
                item.put("assetCount", toInt(r.get("asset_count"), 0));
                item.put("chunkStrategy", strOrDefault(r.get("chunk_strategy"), "AUTO"));
                item.put("activeRevisionId", activeRevId == null ? null : String.valueOf(activeRevId));
                item.put("latestJobId", r.get("latest_job_id") == null ? null : String.valueOf(toLong(r.get("latest_job_id"))));
                item.put("jobStage", str(r.get("job_stage")));
                item.put("revision", toLong(r.get("revision")));
                item.put("status", derivedStatus);
                item.put("chunkCount", activeRevId == null ? 0 : chunkCountByRev.getOrDefault(activeRevId, 0));
                item.put("effectiveRole", level.name());
                item.put("createUserId", docScope.createUserId());
                item.put("createdAt", iso(r.get("create_time")));
                item.put("updatedAt", iso(r.get("update_time")));
                matched.add(item);
            }

            int safePage = Math.max(1, page);
            int safeSize = Math.max(1, Math.min(10_000, size));
            int from = Math.min((safePage - 1) * safeSize, matched.size());
            int to = Math.min(from + safeSize, matched.size());
            return Map.of("items", matched.subList(from, to), "page", safePage, "size", safeSize, "total", matched.size());
        });
    }

    public Map<String, Object> createTextDocument(
            AdminActor adminActor,
            long kbId,
            Map<String, Object> body,
            String idempotencyKey) {
        YaoguangTianquanActor actor = currentActor(adminActor);
        KbScopeContext ctx = loadKbScopeContext(actor, kbId, true);
        Long folderId = toLongNullable(body.get("folderId"));
        AccessLevel writeLevel = folderId != null
                ? ctx.folderLevelById.getOrDefault(folderId, AccessLevel.NONE)
                : ctx.kbLevel;
        if (!writeLevel.atLeast(AccessLevel.EDITOR)) {
            throw forbidden("当前账号无权在此目录填写知识文本");
        }

        String sourceType = normalizeSourceType(strOrDefault(body.get("sourceType"), "TEXT"));
        String title = requireText(body, "title", "知识标题不能为空");
        String markdown = buildTextContent(sourceType, title, body);
        if (markdown.isBlank()) {
            throw badRequest("知识正文内容不能为空");
        }
        Long categoryId = toLongNullable(body.get("categoryId"));
        List<String> tags = toStringList(body.get("tags"));
        boolean ragEnabled = !Boolean.FALSE.equals(body.get("ragEnabled"));
        String accessMode = normalizeAccessMode(strOrDefault(body.get("accessMode"), "INHERIT"));
        Long orgId = toLongNullable(body.get("orgId")) != null ? toLongNullable(body.get("orgId")) : actor.orgId();
        Long deptId = toLongNullable(body.get("deptId")) != null ? toLongNullable(body.get("deptId")) : actor.deptId();
        String chunkStrategy = str(body.get("chunkStrategy"));

        EnqueueReceipt receipt = callInTenant(ctx.ownerTenantId, actor.username(), () ->
                ingestionService.enqueueIngestion(new EnqueueRequest(
                        ctx.ownerTenantId,
                        kbId,
                        actor.username(),
                        null,
                        null,
                        sanitizeFileName(title) + ".md",
                        "text/markdown",
                        markdown.getBytes(StandardCharsets.UTF_8),
                        title,
                        sourceType,
                        folderId,
                        categoryId,
                        tags,
                        ragEnabled,
                        accessMode,
                        orgId,
                        deptId,
                        chunkStrategy,
                        toIntNullable(body.get("chunkSize")),
                        toIntNullable(body.get("chunkOverlap")),
                        idempotencyKey
                )));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("documentId", receipt.documentId());
        out.put("revisionId", receipt.revisionId());
        out.put("jobId", receipt.jobId());
        out.put("status", receipt.status());
        out.put("title", receipt.title());
        out.put("sourceType", receipt.sourceType());
        return out;
    }

    public Map<String, Object> updateTextDocument(
            AdminActor adminActor,
            long kbId,
            long docId,
            Map<String, Object> body,
            String idempotencyKey) {
        YaoguangTianquanActor actor = currentActor(adminActor);
        KbScopeContext ctx = loadKbScopeContext(actor, kbId, true);
        return callInTenant(ctx.ownerTenantId, actor.username(), () -> {
            long tid = ctx.ownerTenantId;
            DocScopeRow docScope = loadSingleDocScope(tid, kbId, docId);
            AccessLevel docLevel = evaluateDocAccess(actor, ctx, docScope);
            if (!docLevel.atLeast(AccessLevel.EDITOR)) {
                throw forbidden("当前账号无权编辑该知识条目");
            }

            Map<String, Object> docRow = requireOne(
                    "SELECT id, title, source_type, folder_id, category_id, tags::text AS tags_json, rag_enabled, "
                            + "access_mode, org_id, dept_id, chunk_strategy, revision "
                            + "FROM yaoguang_knowledge_document WHERE tenant_id = ? AND kb_id = ? AND id = ? AND deleted_at IS NULL",
                    tid, kbId, docId, "知识条目不存在");
            String sourceType = body.containsKey("sourceType")
                    ? normalizeSourceType(str(body.get("sourceType")))
                    : strOrDefault(docRow.get("source_type"), "TEXT");
            String title = body.containsKey("title") ? requireText(body, "title", "知识标题不能为空") : str(docRow.get("title"));
            Long folderId = body.containsKey("folderId") ? toLongNullable(body.get("folderId")) : toLongNullable(docRow.get("folder_id"));
            Long categoryId = body.containsKey("categoryId") ? toLongNullable(body.get("categoryId")) : toLongNullable(docRow.get("category_id"));
            List<String> tags = body.containsKey("tags") ? toStringList(body.get("tags")) : parseStringList(docRow.get("tags_json"));
            boolean ragEnabled = body.containsKey("ragEnabled") ? !Boolean.FALSE.equals(body.get("ragEnabled")) : !Boolean.FALSE.equals(docRow.get("rag_enabled"));
            String accessMode = body.containsKey("accessMode") ? normalizeAccessMode(str(body.get("accessMode"))) : strOrDefault(docRow.get("access_mode"), "INHERIT");
            String chunkStrategy = body.containsKey("chunkStrategy") ? str(body.get("chunkStrategy")) : str(docRow.get("chunk_strategy"));

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("documentId", String.valueOf(docId));

            if (body.containsKey("content") || body.containsKey("question") || body.containsKey("answer")) {
                String markdown = buildTextContent(sourceType, title, body);
                if (!markdown.isBlank()) {
                    long currentRevision = toLong(docRow.get("revision"));
                    EnqueueReceipt receipt = ingestionService.enqueueIngestion(new EnqueueRequest(
                            tid,
                            kbId,
                            actor.username(),
                            docId,
                            currentRevision,
                            sanitizeFileName(title) + ".md",
                            "text/markdown",
                            markdown.getBytes(StandardCharsets.UTF_8),
                            title,
                            sourceType,
                            folderId,
                            categoryId,
                            tags,
                            ragEnabled,
                            accessMode,
                            toLongNullable(docRow.get("org_id")),
                            toLongNullable(docRow.get("dept_id")),
                            chunkStrategy,
                            toIntNullable(body.get("chunkSize")),
                            toIntNullable(body.get("chunkOverlap")),
                            idempotencyKey
                    ));
                    out.put("revisionId", receipt.revisionId());
                    out.put("jobId", receipt.jobId());
                    out.put("status", receipt.status());
                    out.put("title", title);
                    out.put("ragEnabled", ragEnabled);
                    return out;
                }
            }

            new TransactionTemplate(transactionManager).executeWithoutResult(tx ->
                    jdbc().update(
                            "UPDATE yaoguang_knowledge_document SET title = ?, source_type = ?, folder_id = ?, category_id = ?, "
                                    + "tags = ?, rag_enabled = ?, access_mode = ?, update_user_id = ?, update_time = ?, version = version + 1 "
                                    + "WHERE tenant_id = ? AND kb_id = ? AND id = ? AND deleted_at IS NULL",
                            title, sourceType, folderId, categoryId, toJson(tags), ragEnabled, accessMode,
                            actor.username(), Timestamp.from(Instant.now()), tid, kbId, docId));
            out.put("title", title);
            out.put("ragEnabled", ragEnabled);
            return out;
        });
    }

    public Map<String, Object> uploadFileDocument(
            AdminActor adminActor,
            long kbId,
            MultipartFile file,
            Long folderId,
            Long categoryId,
            String title,
            List<String> tags,
            boolean ragEnabled,
            String accessMode,
            String documentId,
            Long expectedRevision,
            String idempotencyKey) throws Exception {
        return uploadFileDocument(adminActor, kbId, file, folderId, categoryId, title, tags,
                ragEnabled, accessMode, documentId, expectedRevision, null, null, null, idempotencyKey);
    }

    public Map<String, Object> uploadFileDocument(
            AdminActor adminActor,
            long kbId,
            MultipartFile file,
            Long folderId,
            Long categoryId,
            String title,
            List<String> tags,
            boolean ragEnabled,
            String accessMode,
            String documentId,
            Long expectedRevision,
            String chunkStrategy,
            Integer chunkSize,
            Integer chunkOverlap,
            String idempotencyKey) throws Exception {
        YaoguangTianquanActor actor = currentActor(adminActor);
        KbScopeContext ctx = loadKbScopeContext(actor, kbId, true);
        AccessLevel writeLevel = folderId != null
                ? ctx.folderLevelById.getOrDefault(folderId, AccessLevel.NONE)
                : ctx.kbLevel;
        if (!writeLevel.atLeast(AccessLevel.EDITOR)) {
            throw forbidden("当前账号无权在此目录上传知识文件或图片");
        }
        String rawFileName = str(file.getOriginalFilename());
        if (rawFileName.isEmpty()) {
            rawFileName = "uploaded-document";
        }
        String resolvedTitle = (title != null && !title.isBlank()) ? title.trim() : rawFileName;
        boolean isImage = MultimodalDocumentParser.isImageMediaOrExtension(rawFileName, file.getContentType());
        String sourceType = isImage ? "IMAGE" : "FILE";
        byte[] contentBytes = file.getBytes();
        Long existingDocId = (documentId != null && !documentId.isBlank()) ? Long.parseLong(documentId.trim()) : null;
        String finalFileName = rawFileName;

        EnqueueReceipt receipt = callInTenant(ctx.ownerTenantId, actor.username(), () ->
                ingestionService.enqueueIngestion(new EnqueueRequest(
                        ctx.ownerTenantId,
                        kbId,
                        actor.username(),
                        existingDocId,
                        expectedRevision,
                        finalFileName,
                        file.getContentType(),
                        contentBytes,
                        resolvedTitle,
                        sourceType,
                        folderId,
                        categoryId,
                        tags == null ? List.of() : tags,
                        ragEnabled,
                        normalizeAccessMode(accessMode),
                        actor.orgId(),
                        actor.deptId(),
                        chunkStrategy,
                        chunkSize,
                        chunkOverlap,
                        idempotencyKey
                )));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("documentId", receipt.documentId());
        out.put("revisionId", receipt.revisionId());
        out.put("jobId", receipt.jobId());
        out.put("status", receipt.status());
        out.put("title", receipt.title());
        out.put("sourceType", receipt.sourceType());
        return out;
    }

    public void deleteDocument(AdminActor adminActor, long kbId, long docId) {
        YaoguangTianquanActor actor = currentActor(adminActor);
        KbScopeContext ctx = loadKbScopeContext(actor, kbId, true);
        runTxInTenant(ctx.ownerTenantId, actor.username(), () -> {
            long tid = ctx.ownerTenantId;
            DocScopeRow ds = loadSingleDocScope(tid, kbId, docId);
            AccessLevel level = evaluateDocAccess(actor, ctx, ds);
            if (!level.atLeast(AccessLevel.EDITOR)) {
                throw forbidden("当前账号无权删除该知识文档");
            }
            Timestamp now = Timestamp.from(Instant.now());
            jdbc().update(
                    "UPDATE yaoguang_knowledge_chunk SET deleted_at = ?, update_user_id = ?, update_time = ? "
                            + "WHERE tenant_id = ? AND kb_id = ? AND revision_id IN ("
                            + "SELECT id FROM yaoguang_knowledge_revision WHERE tenant_id = ? AND kb_id = ? AND document_id = ?) AND deleted_at IS NULL",
                    now, actor.username(), now, tid, kbId, tid, kbId, docId);
            jdbc().update(
                    "UPDATE yaoguang_knowledge_asset SET deleted_at = ?, update_user_id = ?, update_time = ? "
                            + "WHERE tenant_id = ? AND kb_id = ? AND document_id = ? AND deleted_at IS NULL",
                    now, actor.username(), now, tid, kbId, docId);
            jdbc().update(
                    "UPDATE yaoguang_knowledge_document SET deleted_at = ?, update_user_id = ?, update_time = ?, version = version + 1 "
                            + "WHERE tenant_id = ? AND kb_id = ? AND id = ? AND deleted_at IS NULL",
                    now, actor.username(), now, tid, kbId, docId);
            return null;
        });
    }

    public Map<String, Object> getDocumentDetail(AdminActor adminActor, long kbId, long docId) {
        YaoguangTianquanActor actor = currentActor(adminActor);
        KbScopeContext ctx = loadKbScopeContext(actor, kbId, false);
        return callInTenant(ctx.ownerTenantId, actor.username(), () -> {
            long tid = ctx.ownerTenantId;
            DocScopeRow docScope = loadSingleDocScope(tid, kbId, docId);
            AccessLevel level = evaluateDocAccess(actor, ctx, docScope);
            if (!level.atLeast(AccessLevel.READER)) {
                throw forbidden("当前账号无权查看该知识条目");
            }
            Map<String, Object> r = requireOne(
                    "SELECT d.id, d.kb_id, d.file_name, d.title, d.source_type, d.folder_id, d.category_id, "
                            + "d.tags::text AS tags_json, d.rag_enabled, d.access_mode, d.org_id, d.dept_id, "
                            + "d.asset_count, d.chunk_strategy, d.active_revision_id, d.latest_job_id, d.revision, "
                            + "d.create_user_id, d.create_time, d.update_time "
                            + "FROM yaoguang_knowledge_document d WHERE d.tenant_id = ? AND d.kb_id = ? AND d.id = ? AND d.deleted_at IS NULL",
                    tid, kbId, docId, "知识条目不存在");

            List<Map<String, Object>> revRows = jdbc().queryForList(
                    "SELECT id, status, media_type, storage_type, storage_key, byte_count, content_hash, extracted_text, raw_bytes, chunk_count, create_time "
                            + "FROM yaoguang_knowledge_revision WHERE tenant_id = ? AND kb_id = ? AND document_id = ? AND deleted_at IS NULL "
                            + "ORDER BY id DESC LIMIT 1", tid, kbId, docId);
            String contentText = "";
            String revStatus = "PROCESSING";
            Long revId = null;
            int chunkCount = 0;
            String storageType = "INLINE";
            if (!revRows.isEmpty()) {
                Map<String, Object> rev = revRows.getFirst();
                revId = toLong(rev.get("id"));
                revStatus = str(rev.get("status"));
                chunkCount = toInt(rev.get("chunk_count"), 0);
                storageType = strOrDefault(rev.get("storage_type"), "INLINE");
                String extracted = str(rev.get("extracted_text"));
                if (!extracted.isEmpty()) {
                    contentText = extracted;
                } else if (str(rev.get("media_type")).startsWith("text/")) {
                    try {
                        byte[] raw = objectStorage.readBytes(
                                storageType,
                                str(rev.get("storage_key")),
                                rev.get("raw_bytes") instanceof byte[] b ? b : null);
                        contentText = new String(raw, StandardCharsets.UTF_8);
                    } catch (Exception ignored) {
                    }
                }
            }

            List<Map<String, Object>> assets = listDocumentAssetsInternal(tid, kbId, docId, revId);

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("id", String.valueOf(docId));
            out.put("kbId", String.valueOf(kbId));
            out.put("kbScope", ctx.kbScope);
            out.put("readOnly", ctx.crossTenantPublicRead || !level.atLeast(AccessLevel.EDITOR));
            out.put("fileName", str(r.get("file_name")));
            out.put("title", str(r.get("title")).isEmpty() ? str(r.get("file_name")) : str(r.get("title")));
            out.put("sourceType", strOrDefault(r.get("source_type"), "FILE"));
            out.put("folderId", r.get("folder_id") == null ? null : String.valueOf(toLong(r.get("folder_id"))));
            out.put("categoryId", r.get("category_id") == null ? null : String.valueOf(toLong(r.get("category_id"))));
            out.put("tags", parseStringList(r.get("tags_json")));
            out.put("ragEnabled", !Boolean.FALSE.equals(r.get("rag_enabled")));
            out.put("accessMode", strOrDefault(r.get("access_mode"), "INHERIT"));
            out.put("orgId", toLongNullable(r.get("org_id")));
            out.put("deptId", toLongNullable(r.get("dept_id")));
            out.put("storageType", storageType);
            out.put("chunkStrategy", strOrDefault(r.get("chunk_strategy"), "AUTO"));
            out.put("assetCount", assets.size());
            out.put("assets", assets);
            out.put("revision", toLong(r.get("revision")));
            out.put("latestRevisionId", revId == null ? null : String.valueOf(revId));
            out.put("revisionStatus", revStatus);
            out.put("chunkCount", chunkCount);
            out.put("content", contentText);
            out.put("effectiveRole", level.name());
            out.put("createdAt", iso(r.get("create_time")));
            out.put("updatedAt", iso(r.get("update_time")));
            return out;
        });
    }

    public Map<String, Object> listDocumentChunks(AdminActor adminActor, long kbId, long docId, int page, int size) {
        YaoguangTianquanActor actor = currentActor(adminActor);
        KbScopeContext ctx = loadKbScopeContext(actor, kbId, false);
        return callInTenant(ctx.ownerTenantId, actor.username(), () -> {
            long tid = ctx.ownerTenantId;
            DocScopeRow docScope = loadSingleDocScope(tid, kbId, docId);
            AccessLevel level = evaluateDocAccess(actor, ctx, docScope);
            if (!level.atLeast(AccessLevel.READER)) {
                throw forbidden("当前账号无权查看该文档分块");
            }
            List<Long> revIds = jdbc().queryForList(
                    "SELECT active_revision_id FROM yaoguang_knowledge_document WHERE tenant_id = ? AND kb_id = ? AND id = ? AND deleted_at IS NULL",
                    Long.class, tid, kbId, docId);
            if (revIds.isEmpty() || revIds.getFirst() == null) {
                return Map.of("items", List.of(), "page", page, "size", size, "total", 0);
            }
            long activeRevId = revIds.getFirst();
            int safePage = Math.max(1, page);
            int safeSize = Math.max(1, Math.min(200, size));
            Integer total = jdbc().queryForObject(
                    "SELECT COUNT(*) FROM yaoguang_knowledge_chunk WHERE tenant_id = ? AND kb_id = ? AND revision_id = ? AND deleted_at IS NULL",
                    Integer.class, tid, kbId, activeRevId);
            List<Map<String, Object>> rows = jdbc().queryForList(
                    "SELECT c.id, c.chunk_index, c.content, c.content_hash, c.embedding_space_id, c.dimensions, "
                            + "c.modality, c.asset_id, c.page_no, c.heading_path, c.create_time, "
                            + "a.ocr_text, a.visual_summary, a.file_name AS asset_file_name "
                            + "FROM yaoguang_knowledge_chunk c "
                            + "LEFT JOIN yaoguang_knowledge_asset a ON a.id = c.asset_id AND a.kb_id = c.kb_id AND a.tenant_id = c.tenant_id AND a.deleted_at IS NULL "
                            + "WHERE c.tenant_id = ? AND c.kb_id = ? AND c.revision_id = ? AND c.deleted_at IS NULL "
                            + "ORDER BY c.chunk_index ASC, c.id ASC LIMIT ? OFFSET ?",
                    tid, kbId, activeRevId, safeSize, (safePage - 1) * safeSize);
            List<Map<String, Object>> items = new ArrayList<>();
            for (Map<String, Object> r : rows) {
                String content = str(r.get("content"));
                Long assetId = toLongNullable(r.get("asset_id"));
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("id", String.valueOf(toLong(r.get("id"))));
                item.put("chunkIndex", toInt(r.get("chunk_index"), 0));
                item.put("modality", strOrDefault(r.get("modality"), "TEXT"));
                item.put("pageNo", r.get("page_no") == null ? null : toInt(r.get("page_no"), 1));
                item.put("headingPath", str(r.get("heading_path")));
                item.put("assetId", assetId == null ? null : String.valueOf(assetId));
                item.put("assetUrl", assetId == null ? null : buildAssetContentUrl(kbId, assetId));
                item.put("ocrText", str(r.get("ocr_text")));
                item.put("visualSummary", str(r.get("visual_summary")));
                item.put("content", content);
                item.put("charCount", content.length());
                item.put("contentHash", str(r.get("content_hash")));
                item.put("embeddingSpaceId", str(r.get("embedding_space_id")));
                item.put("dimensions", toInt(r.get("dimensions"), 0));
                item.put("createdAt", iso(r.get("create_time")));
                items.add(item);
            }
            return Map.of("items", items, "page", safePage, "size", safeSize, "total", total == null ? 0 : total);
        });
    }

    /**
     * Uploads an inline pasted image asset from the online Markdown/Wiki editor into Ceph S3 / INLINE storage.
     */
    public Map<String, Object> uploadInlineAsset(AdminActor adminActor, long kbId, MultipartFile file) throws Exception {
        YaoguangTianquanActor actor = currentActor(adminActor);
        KbScopeContext ctx = loadKbScopeContext(actor, kbId, true);
        if (!ctx.kbLevel.atLeast(AccessLevel.EDITOR)) {
            throw forbidden("当前账号无权在此知识库上传图片资产");
        }
        String fileName = str(file.getOriginalFilename());
        if (fileName.isEmpty()) {
            fileName = "pasted-image.png";
        }
        if (!MultimodalDocumentParser.isImageMediaOrExtension(fileName, file.getContentType())) {
            throw badRequest("仅支持上传 PNG / JPG / JPEG / WEBP 图片");
        }
        byte[] bytes = file.getBytes();
        if (bytes.length == 0) {
            throw badRequest("图片内容为空");
        }
        String mime = MultimodalDocumentParser.resolveCanonicalMediaType(fileName, file.getContentType());
        String ext = MultimodalDocumentParser.extensionOf(fileName);
        if (ext.isEmpty()) ext = "png";
        MultimodalDocumentParser.ImageDimensions dims = MultimodalDocumentParser.inspectDimensions(bytes, mime);
        String sha256 = MultimodalDocumentParser.sha256Hex(bytes);

        long assetId = nextLongId();
        String finalFileName = fileName;
        String finalExt = ext;
        return runTxInTenant(ctx.ownerTenantId, actor.username(), () -> {
            Map<String, Object> kbRow = requireOne(
                    "SELECT chat_model, vision_model, egress_policy FROM yaoguang_knowledge_base WHERE tenant_id = ? AND id = ? AND deleted_at IS NULL",
                    ctx.ownerTenantId, kbId, "知识库不存在");
            StoredObject stored = objectStorage.putAsset(
                    ctx.ownerTenantId, kbId, 0L, assetId, finalExt, mime, bytes);
            MultimodalDocumentParser.ExtractedAsset extracted = new MultimodalDocumentParser.ExtractedAsset(
                    0, "INLINE_PASTED", finalFileName, mime, finalExt, bytes,
                    dims == null ? null : dims.width(), dims == null ? null : dims.height(),
                    null, sha256, finalFileName);
            VisionSemanticExtractor.VisionSemantics sem = visionExtractor.extractAssetSemantics(
                    str(kbRow.get("vision_model")), str(kbRow.get("chat_model")),
                    strOrDefault(kbRow.get("egress_policy"), "LOCAL_ONLY"), finalFileName, extracted);

            Timestamp now = Timestamp.from(Instant.now());
            jdbc().update(
                    "INSERT INTO yaoguang_knowledge_asset ("
                            + "id, tenant_id, org_id, dept_id, create_user_id, create_time, update_user_id, update_time, version, "
                            + "kb_id, document_id, document_revision_id, asset_kind, file_name, mime_type, "
                            + "storage_type, storage_key, raw_bytes, byte_size, width, height, page_no, asset_index, "
                            + "sha256, surrounding_caption, ocr_text, visual_summary) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, 0, ?, 0, 0, 'INLINE_PASTED', ?, ?, ?, ?, ?, ?, ?, ?, NULL, 0, ?, ?, ?, ?)",
                    assetId, ctx.ownerTenantId, safeOrg(actor.orgId()), safeOrg(actor.deptId()),
                    actor.username(), now, actor.username(), now,
                    kbId, finalFileName, mime, stored.storageType(), stored.storageKey(), stored.inlineBytes(), stored.byteSize(),
                    dims == null ? null : dims.width(), dims == null ? null : dims.height(),
                    sha256, finalFileName, sem.ocrText(), sem.visualSummary());

            String url = buildAssetContentUrl(kbId, assetId);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("assetId", String.valueOf(assetId));
            out.put("kbId", String.valueOf(kbId));
            out.put("fileName", finalFileName);
            out.put("mimeType", mime);
            out.put("url", url);
            out.put("markdown", "![" + finalFileName + "](" + url + ")");
            out.put("visualSummary", sem.visualSummary());
            out.put("ocrText", sem.ocrText());
            return out;
        });
    }

    /**
     * Streams a multimodal image asset after enforcing 3-layer data permissions (or PLATFORM_PUBLIC read-only access).
     */
    public AssetStreamContent getAssetContent(AdminActor adminActor, long kbId, long assetId) {
        YaoguangTianquanActor actor = currentActor(adminActor);
        KbScopeContext ctx = loadKbScopeContext(actor, kbId, false);
        return callInTenant(ctx.ownerTenantId, actor.username(), () -> {
            long tid = ctx.ownerTenantId;
            Map<String, Object> row = requireOne(
                    "SELECT id, document_id, file_name, mime_type, storage_type, storage_key, raw_bytes "
                            + "FROM yaoguang_knowledge_asset WHERE tenant_id = ? AND kb_id = ? AND id = ? AND deleted_at IS NULL",
                    tid, kbId, assetId, "图片资产不存在");
            long docId = toLong(row.get("document_id"));
            if (docId > 0L) {
                DocScopeRow ds = loadSingleDocScope(tid, kbId, docId);
                AccessLevel level = evaluateDocAccess(actor, ctx, ds);
                if (!level.atLeast(AccessLevel.READER)) {
                    throw forbidden("无权访问该文档所属的图片资产");
                }
            } else if (!ctx.kbLevel.atLeast(AccessLevel.READER) && ctx.visibleFolders.isEmpty()) {
                throw forbidden("无权访问该知识库图片资产");
            }
            byte[] bytes = objectStorage.readBytes(
                    strOrDefault(row.get("storage_type"), "INLINE"),
                    str(row.get("storage_key")),
                    row.get("raw_bytes") instanceof byte[] b ? b : null);
            return new AssetStreamContent(
                    strOrDefault(row.get("file_name"), "asset-" + assetId + ".png"),
                    strOrDefault(row.get("mime_type"), "image/png"),
                    bytes);
        });
    }

    // ==================== 6. Three-Level Data Permission ACL Management ====================

    public Map<String, Object> getAcl(AdminActor adminActor, long kbId, String resourceType, long resourceId) {
        YaoguangTianquanActor actor = currentActor(adminActor);
        String rt = normalizeResourceType(resourceType);
        KbScopeContext ctx = loadKbScopeContext(actor, kbId, false);
        return callInTenant(ctx.ownerTenantId, actor.username(), () -> {
            long tid = ctx.ownerTenantId;
            AccessLevel level = resolveResourceLevel(actor, ctx, rt, resourceId);
            if (!level.atLeast(AccessLevel.READER)) {
                throw forbidden("无权查看该资源的数据权限配置");
            }
            String accessMode = resolveCurrentAccessMode(tid, kbId, rt, resourceId);
            List<Map<String, Object>> entries = new ArrayList<>();
            if (!ctx.crossTenantPublicRead) {
                for (Map<String, Object> r : jdbc().queryForList(
                        "SELECT id, principal_type, principal_id, principal_name, permission_level "
                                + "FROM yaoguang_knowledge_acl WHERE tenant_id = ? AND kb_id = ? AND resource_type = ? AND resource_id = ? AND deleted_at IS NULL ORDER BY id ASC",
                        tid, kbId, rt, resourceId)) {
                    Map<String, Object> e = new LinkedHashMap<>();
                    e.put("id", String.valueOf(toLong(r.get("id"))));
                    e.put("principalType", str(r.get("principal_type")));
                    e.put("principalId", str(r.get("principal_id")));
                    e.put("principalName", str(r.get("principal_name")));
                    e.put("permissionLevel", str(r.get("permission_level")));
                    entries.add(e);
                }
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("kbId", String.valueOf(kbId));
            out.put("kbScope", ctx.kbScope);
            out.put("resourceType", rt);
            out.put("resourceId", String.valueOf(resourceId));
            out.put("accessMode", accessMode);
            out.put("canManage", !ctx.crossTenantPublicRead && level.atLeast(AccessLevel.MANAGER));
            out.put("entries", entries);
            return out;
        });
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> replaceAcl(AdminActor adminActor, long kbId, Map<String, Object> body) {
        YaoguangTianquanActor actor = currentActor(adminActor);
        String rt = normalizeResourceType(requireText(body, "resourceType", "缺少 resourceType"));
        long resourceId = toLong(body.get("resourceId"));
        if (resourceId <= 0) throw badRequest("缺少有效的 resourceId");

        KbScopeContext ctx = loadKbScopeContext(actor, kbId, true);
        runTxInTenant(ctx.ownerTenantId, actor.username(), () -> {
            long tid = ctx.ownerTenantId;
            AccessLevel level = resolveResourceLevel(actor, ctx, rt, resourceId);
            if (!level.atLeast(AccessLevel.MANAGER)) {
                throw forbidden("只有知识库/目录管理员或平台超管可以修改数据权限");
            }
            Timestamp now = Timestamp.from(Instant.now());
            if (body.containsKey("accessMode")) {
                if ("KB".equals(rt)) {
                    String vis = normalizeVisibility(str(body.get("accessMode")));
                    jdbc().update(
                            "UPDATE yaoguang_knowledge_base SET visibility = ?, update_user_id = ?, update_time = ? "
                                    + "WHERE tenant_id = ? AND id = ? AND deleted_at IS NULL",
                            vis, actor.username(), now, tid, kbId);
                } else if ("FOLDER".equals(rt)) {
                    String am = normalizeAccessMode(str(body.get("accessMode")));
                    jdbc().update(
                            "UPDATE yaoguang_knowledge_folder SET access_mode = ?, update_user_id = ?, update_time = ? "
                                    + "WHERE tenant_id = ? AND kb_id = ? AND id = ? AND deleted_at IS NULL",
                            am, actor.username(), now, tid, kbId, resourceId);
                } else {
                    String am = normalizeAccessMode(str(body.get("accessMode")));
                    jdbc().update(
                            "UPDATE yaoguang_knowledge_document SET access_mode = ?, update_user_id = ?, update_time = ? "
                                    + "WHERE tenant_id = ? AND kb_id = ? AND id = ? AND deleted_at IS NULL",
                            am, actor.username(), now, tid, kbId, resourceId);
                }
            }
            jdbc().update(
                    "UPDATE yaoguang_knowledge_acl SET deleted_at = ?, update_user_id = ?, update_time = ? "
                            + "WHERE tenant_id = ? AND kb_id = ? AND resource_type = ? AND resource_id = ? AND deleted_at IS NULL",
                    now, actor.username(), now, tid, kbId, rt, resourceId);

            if (body.get("entries") instanceof List<?> rawList) {
                Set<String> dedup = new LinkedHashSet<>();
                for (Object item : rawList) {
                    if (!(item instanceof Map<?, ?> m)) continue;
                    String pType = normalizePrincipalType(str(m.get("principalType")));
                    String pId = "TENANT_ALL".equals(pType) ? "*" : str(m.get("principalId"));
                    if (pId.isEmpty()) continue;
                    String pName = str(m.get("principalName"));
                    String pLevel = normalizePermissionLevel(str(m.get("permissionLevel")));
                    if (!dedup.add(pType + ":" + pId)) continue;
                    jdbc().update(
                            "INSERT INTO yaoguang_knowledge_acl (id, tenant_id, create_user_id, create_time, update_user_id, update_time, version, "
                                    + "kb_id, resource_type, resource_id, principal_type, principal_id, principal_name, permission_level) "
                                    + "VALUES (?, ?, ?, ?, ?, ?, 0, ?, ?, ?, ?, ?, ?, ?)",
                            nextLongId(), tid, actor.username(), now, actor.username(), now,
                            kbId, rt, resourceId, pType, pId, pName, pLevel);
                }
            }
            return null;
        });
        return getAcl(adminActor, kbId, rt, resourceId);
    }

    // ==================== 7. Multi-Tenant Cross-KB True Hybrid Search + Image Search + Multimodal VQA ====================

    public Map<String, Object> retrieve(AdminActor adminActor, Map<String, Object> body) {
        YaoguangTianquanActor actor = currentActor(adminActor);
        assertRetrievalAuthorized(actor);
        return retrieveInternal(actor, body, resolveEffectiveMenuCode(actor, "yaoguang.page.retrieval"));
    }

    private Map<String, Object> retrieveInternal(
            YaoguangTianquanActor actor,
            Map<String, Object> body,
            String evalMenuCode) {
        String query = requireText(body, "query", "请输入检索内容");
        String searchMode = strOrDefault(body.get("searchMode"), "HYBRID").toUpperCase(Locale.ROOT);
        String modalityFilter = normalizeModalityFilter(str(body.get("modalityFilter")));
        int topK = Math.max(1, Math.min(30, toInt(body.get("topK"), 8)));
        double minScore = toDouble(body.get("minScore"), 0.0);
        Long folderId = toLongNullable(body.get("folderId"));
        boolean includeSubfolders = !Boolean.FALSE.equals(body.get("includeSubfolders"));
        Long categoryId = toLongNullable(body.get("categoryId"));

        List<Long> requestedKbIds = parseKbIds(body);
        if (requestedKbIds.isEmpty()) {
            throw badRequest("请至少选择一个知识库");
        }

        // Step 1: Resolve authorized documents across actor's private KBs AND control's official PLATFORM_PUBLIC KBs
        List<KbRetrievalPlan> plans = new ArrayList<>();
        int totalAuthorizedDocs = 0;
        for (Long kbId : requestedKbIds) {
            KbScopeContext ctx;
            try {
                ctx = loadKbScopeContext(actor, kbId, false, evalMenuCode, "yaoguang:kb:manage");
            } catch (CommonException ex) {
                if (requestedKbIds.size() == 1) throw ex;
                continue;
            }
            KbRetrievalPlan plan = callInTenant(ctx.ownerTenantId, actor.username(),
                    () -> compileKbRetrievalPlan(actor, ctx, kbId, folderId, includeSubfolders, categoryId,
                            requestedKbIds.size() == 1, evalMenuCode));
            if (plan != null && !plan.readableDocIds().isEmpty()) {
                plans.add(plan);
                totalAuthorizedDocs += plan.readableDocIds().size();
            }
        }

        if (plans.isEmpty()) {
            Map<String, Object> empty = new LinkedHashMap<>();
            empty.put("hits", List.of());
            empty.put("searchMode", searchMode);
            empty.put("modalityFilter", modalityFilter);
            empty.put("authorizedDocCount", 0);
            empty.put("embeddingMs", 0L);
            empty.put("searchMs", 0L);
            empty.put("reranked", false);
            return empty;
        }

        // Step 2: Compute query embeddings once per distinct (embeddingModel, dimensions) pair
        long embedStart = System.currentTimeMillis();
        Map<String, float[]> vectorByModelDim = new HashMap<>();
        if ("VECTOR".equals(searchMode) || "HYBRID".equals(searchMode)) {
            for (KbRetrievalPlan plan : plans) {
                if (plan.dimensions() > 0 && !plan.embeddingModel().isEmpty()) {
                    String cacheKey = plan.embeddingModel() + ":" + plan.dimensions();
                    if (!vectorByModelDim.containsKey(cacheKey)) {
                        List<float[]> vecs = modelGatewayClient.embedTexts(
                                plan.embeddingModel(), plan.dimensions(), List.of(query));
                        if (!vecs.isEmpty()) {
                            vectorByModelDim.put(cacheKey, vecs.getFirst());
                        }
                    }
                }
            }
        }
        long embeddingMs = System.currentTimeMillis() - embedStart;

        // Step 3: Execute HNSW Vector Leg + GIN tsvector FTS Leg per KB shard
        long searchStart = System.currentTimeMillis();
        int candidateLimit = Math.max(40, topK * 4);
        String tsQuery = lexicalTokenizer.buildTsQuery(query);
        String likePattern = "%" + escapeLike(query) + "%";

        List<ScoredHit> allVectorCandidates = new ArrayList<>();
        List<ScoredHit> allFtsCandidates = new ArrayList<>();
        Map<Long, ScoredHit> hitByChunkId = new LinkedHashMap<>();

        for (KbRetrievalPlan plan : plans) {
            callInTenant(plan.ownerTenantId(), actor.username(), () -> {
                String inClause = plan.readableDocIds().stream().map(String::valueOf).collect(Collectors.joining(","));

                // Leg A: Dense Vector Cosine Similarity Search (ShardingSphere 5.5.3 safe cosine_distance function)
                String vecCacheKey = plan.embeddingModel() + ":" + plan.dimensions();
                if (("VECTOR".equals(searchMode) || "HYBRID".equals(searchMode)) && vectorByModelDim.containsKey(vecCacheKey)) {
                    String vecLit = toPgVectorLiteral(vectorByModelDim.get(vecCacheKey));
                    List<Map<String, Object>> vRows = jdbc().queryForList(
                            "SELECT c.id AS chunk_id, c.chunk_index, c.modality, c.asset_id, c.page_no, c.heading_path, "
                                    + "r.document_id, r.id AS rev_id, r.content_hash, left(c.content, 1200) AS excerpt, "
                                    + "a.ocr_text, a.visual_summary, "
                                    + "1 - cosine_distance(c.embedding, ?) AS vec_score "
                                    + "FROM yaoguang_knowledge_chunk c "
                                    + "JOIN yaoguang_knowledge_revision r ON r.id = c.revision_id AND r.kb_id = c.kb_id AND r.tenant_id = c.tenant_id AND r.deleted_at IS NULL "
                                    + "JOIN yaoguang_knowledge_document d ON d.id = r.document_id AND d.kb_id = r.kb_id AND d.tenant_id = r.tenant_id AND d.deleted_at IS NULL AND d.active_revision_id = r.id "
                                    + "LEFT JOIN yaoguang_knowledge_asset a ON a.id = c.asset_id AND a.kb_id = c.kb_id AND a.tenant_id = c.tenant_id AND a.deleted_at IS NULL "
                                    + "WHERE c.tenant_id = ? AND c.kb_id = ? AND c.deleted_at IS NULL "
                                    + "AND c.embedding_space_id = ? AND c.dimensions = ? "
                                    + "AND (? = 'ALL' OR c.modality = ?) "
                                    + "AND d.id IN (" + inClause + ") "
                                    + "ORDER BY vec_score DESC, c.id ASC LIMIT ?",
                            vecLit, plan.ownerTenantId(), plan.kbId(), plan.embeddingSpaceId(), plan.dimensions(),
                            modalityFilter, modalityFilter, candidateLimit);
                    for (Map<String, Object> vr : vRows) {
                        long cid = toLong(vr.get("chunk_id"));
                        ScoredHit hit = hitByChunkId.computeIfAbsent(cid, k -> buildHit(plan, vr));
                        hit.vectorScore = toDouble(vr.get("vec_score"), 0.0);
                        allVectorCandidates.add(hit);
                    }
                }

                // Leg B: GIN tsvector Weighted Full-Text Search (+ exact substring fallback)
                if ("KEYWORD".equals(searchMode) || "HYBRID".equals(searchMode)) {
                    List<Map<String, Object>> kRows = List.of();
                    if (!tsQuery.isEmpty()) {
                        kRows = jdbc().queryForList(
                                "SELECT c.id AS chunk_id, c.chunk_index, c.modality, c.asset_id, c.page_no, c.heading_path, "
                                        + "r.document_id, r.id AS rev_id, r.content_hash, left(c.content, 1200) AS excerpt, "
                                        + "a.ocr_text, a.visual_summary, "
                                        + "ts_rank_cd(c.search_tsv, to_tsquery('simple', ?), 32) AS fts_score "
                                        + "FROM yaoguang_knowledge_chunk c "
                                        + "JOIN yaoguang_knowledge_revision r ON r.id = c.revision_id AND r.kb_id = c.kb_id AND r.tenant_id = c.tenant_id AND r.deleted_at IS NULL "
                                        + "JOIN yaoguang_knowledge_document d ON d.id = r.document_id AND d.kb_id = r.kb_id AND d.tenant_id = r.tenant_id AND d.deleted_at IS NULL AND d.active_revision_id = r.id "
                                        + "LEFT JOIN yaoguang_knowledge_asset a ON a.id = c.asset_id AND a.kb_id = c.kb_id AND a.tenant_id = c.tenant_id AND a.deleted_at IS NULL "
                                        + "WHERE c.tenant_id = ? AND c.kb_id = ? AND c.deleted_at IS NULL "
                                        + "AND (? = 'ALL' OR c.modality = ?) "
                                        + "AND d.id IN (" + inClause + ") "
                                        + "AND c.search_tsv @@ to_tsquery('simple', ?) "
                                        + "ORDER BY fts_score DESC, c.id ASC LIMIT ?",
                                tsQuery, plan.ownerTenantId(), plan.kbId(),
                                modalityFilter, modalityFilter, tsQuery, candidateLimit);
                    }
                    if (kRows.isEmpty()) {
                        kRows = jdbc().queryForList(
                                "SELECT c.id AS chunk_id, c.chunk_index, c.modality, c.asset_id, c.page_no, c.heading_path, "
                                        + "r.document_id, r.id AS rev_id, r.content_hash, left(c.content, 1200) AS excerpt, "
                                        + "a.ocr_text, a.visual_summary, 0.25 AS fts_score "
                                        + "FROM yaoguang_knowledge_chunk c "
                                        + "JOIN yaoguang_knowledge_revision r ON r.id = c.revision_id AND r.kb_id = c.kb_id AND r.tenant_id = c.tenant_id AND r.deleted_at IS NULL "
                                        + "JOIN yaoguang_knowledge_document d ON d.id = r.document_id AND d.kb_id = r.kb_id AND d.tenant_id = r.tenant_id AND d.deleted_at IS NULL AND d.active_revision_id = r.id "
                                        + "LEFT JOIN yaoguang_knowledge_asset a ON a.id = c.asset_id AND a.kb_id = c.kb_id AND a.tenant_id = c.tenant_id AND a.deleted_at IS NULL "
                                        + "WHERE c.tenant_id = ? AND c.kb_id = ? AND c.deleted_at IS NULL "
                                        + "AND (? = 'ALL' OR c.modality = ?) "
                                        + "AND d.id IN (" + inClause + ") "
                                        + "AND (c.content ILIKE ? ESCAPE '\\' OR d.title ILIKE ? ESCAPE '\\') "
                                        + "ORDER BY c.id ASC LIMIT ?",
                                plan.ownerTenantId(), plan.kbId(),
                                modalityFilter, modalityFilter, likePattern, likePattern, candidateLimit);
                    }
                    for (Map<String, Object> kr : kRows) {
                        long cid = toLong(kr.get("chunk_id"));
                        ScoredHit hit = hitByChunkId.computeIfAbsent(cid, k -> buildHit(plan, kr));
                        hit.ftsScore = Math.max(hit.ftsScore == null ? 0.0 : hit.ftsScore, toDouble(kr.get("fts_score"), 0.1));
                        hit.keywordMatched = true;
                        allFtsCandidates.add(hit);
                    }
                }
                return null;
            });
        }

        // Step 4: Cross-KB Unified Weighted RRF + Exact Phrase Boost
        HybridWeights weights = lexicalTokenizer.computeWeights(query);
        allVectorCandidates.sort(Comparator.comparingDouble((ScoredHit h) -> h.vectorScore == null ? 0.0 : h.vectorScore).reversed());
        allFtsCandidates.sort(Comparator.comparingDouble((ScoredHit h) -> h.ftsScore == null ? 0.0 : h.ftsScore).reversed());

        for (int i = 0; i < allVectorCandidates.size(); i++) {
            ScoredHit h = allVectorCandidates.get(i);
            if ("VECTOR".equals(searchMode)) {
                h.score = h.vectorScore == null ? 0.0 : h.vectorScore;
            } else {
                h.score += weights.vectorWeight() / (RRF_K + i + 1);
            }
        }
        for (int i = 0; i < allFtsCandidates.size(); i++) {
            ScoredHit h = allFtsCandidates.get(i);
            if ("KEYWORD".equals(searchMode)) {
                h.score = (h.ftsScore == null ? 0.1 : h.ftsScore) + (1.0 / (RRF_K + i + 1));
            } else {
                h.score += weights.lexicalWeight() / (RRF_K + i + 1);
            }
        }

        String exactPhrase = query.trim().toLowerCase(Locale.ROOT);
        if (exactPhrase.length() >= 2) {
            for (ScoredHit h : hitByChunkId.values()) {
                if (h.title.toLowerCase(Locale.ROOT).contains(exactPhrase)
                        || h.excerpt.toLowerCase(Locale.ROOT).contains(exactPhrase)
                        || h.ocrText.toLowerCase(Locale.ROOT).contains(exactPhrase)) {
                    h.keywordMatched = true;
                    h.score += "HYBRID".equals(searchMode) ? 0.0035 : 0.10;
                }
            }
        }

        List<ScoredHit> sorted = hitByChunkId.values().stream()
                .filter(h -> h.score >= minScore)
                .sorted(Comparator.comparingDouble((ScoredHit h) -> h.score).reversed().thenComparingLong(h -> h.chunkId))
                .limit(Math.max(topK, Math.min(25, topK * 3)))
                .collect(Collectors.toCollection(ArrayList::new));

        // Step 5: Optional Pluggable Cross-Encoder Reranker
        boolean reranked = false;
        if (sorted.size() > 1 && workspaceProperties.isRerankEnabled()) {
            List<String> rerankDocs = sorted.stream()
                    .map(h -> h.title + "\n" + h.excerpt)
                    .toList();
            List<RerankItem> rerankItems = modelGatewayClient.tryRerank(query, rerankDocs, topK);
            if (!rerankItems.isEmpty()) {
                List<ScoredHit> reordered = new ArrayList<>();
                Set<Integer> used = new LinkedHashSet<>();
                for (RerankItem ri : rerankItems) {
                    if (ri.index() >= 0 && ri.index() < sorted.size() && used.add(ri.index())) {
                        ScoredHit h = sorted.get(ri.index());
                        h.rerankScore = ri.relevanceScore();
                        h.score = ri.relevanceScore();
                        reordered.add(h);
                    }
                }
                for (int i = 0; i < sorted.size() && reordered.size() < topK; i++) {
                    if (used.add(i)) {
                        reordered.add(sorted.get(i));
                    }
                }
                sorted = reordered;
                reranked = true;
            }
        }
        long searchMs = System.currentTimeMillis() - searchStart;

        List<Map<String, Object>> hits = sorted.stream()
                .limit(topK)
                .map(ScoredHit::toMap)
                .toList();

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("hits", hits);
        result.put("searchMode", searchMode);
        result.put("modalityFilter", modalityFilter);
        result.put("authorizedDocCount", totalAuthorizedDocs);
        result.put("embeddingMs", embeddingMs);
        result.put("searchMs", searchMs);
        result.put("reranked", reranked);
        return result;
    }

    /**
     * Image-to-Image and Image-to-Knowledge search: transcribes the uploaded query image into visual/OCR keywords
     * via Yuheng Vision / OCR and executes permission-scoped cross-KB Hybrid Search.
     */
    public Map<String, Object> retrieveByImage(
            AdminActor adminActor,
            MultipartFile imageFile,
            String queryHint,
            List<Long> kbIds,
            String searchMode,
            String modalityFilter,
            int topK) throws Exception {
        YaoguangTianquanActor actor = currentActor(adminActor);
        assertRetrievalAuthorized(actor);
        if (imageFile == null || imageFile.isEmpty()) {
            throw badRequest("请上传用于检索的图片");
        }
        if (kbIds == null || kbIds.isEmpty()) {
            throw badRequest("请至少选择一个知识库");
        }
        String fileName = str(imageFile.getOriginalFilename());
        if (!MultimodalDocumentParser.isImageMediaOrExtension(fileName, imageFile.getContentType())) {
            throw badRequest("以图检索仅支持 PNG / JPG / JPEG / WEBP 图片");
        }

        // Pick vision/chat model from first accessible KB to transcribe the query image
        String evalMenuCode = resolveEffectiveMenuCode(actor, "yaoguang.page.retrieval");
        KbScopeContext firstCtx = loadKbScopeContext(actor, kbIds.getFirst(), false, evalMenuCode, "yaoguang:kb:manage");
        Map<String, Object> firstKbMeta = callInTenant(firstCtx.ownerTenantId, actor.username(), () ->
                requireOne("SELECT chat_model, vision_model, egress_policy FROM yaoguang_knowledge_base WHERE tenant_id = ? AND id = ? AND deleted_at IS NULL",
                        firstCtx.ownerTenantId, kbIds.getFirst(), "知识库不存在"));

        long visionStart = System.currentTimeMillis();
        String extractedQuery = visionExtractor.analyzeQueryImage(
                imageFile.getBytes(),
                MultimodalDocumentParser.resolveCanonicalMediaType(fileName, imageFile.getContentType()),
                queryHint,
                str(firstKbMeta.get("vision_model")),
                str(firstKbMeta.get("chat_model")),
                strOrDefault(firstKbMeta.get("egress_policy"), "LOCAL_ONLY"),
                fileName);
        long visionMs = System.currentTimeMillis() - visionStart;

        Map<String, Object> retrieveBody = new LinkedHashMap<>();
        retrieveBody.put("kbIds", kbIds.stream().map(String::valueOf).toList());
        retrieveBody.put("query", extractedQuery);
        retrieveBody.put("searchMode", searchMode == null || searchMode.isBlank() ? "HYBRID" : searchMode);
        retrieveBody.put("modalityFilter", modalityFilter == null || modalityFilter.isBlank() ? "ALL" : modalityFilter);
        retrieveBody.put("topK", topK);

        Map<String, Object> result = new LinkedHashMap<>(retrieveInternal(actor, retrieveBody, evalMenuCode));
        result.put("extractedQuery", extractedQuery);
        result.put("visionMs", visionMs);
        return result;
    }

    public Map<String, Object> answer(AdminActor adminActor, Map<String, Object> body) {
        return answerInternal(adminActor, body, null);
    }

    public Map<String, Object> answerMultimodal(
            AdminActor adminActor,
            MultipartFile questionImage,
            Map<String, Object> body) throws Exception {
        YaoguangTianquanActor actor = currentActor(adminActor);
        assertAssistantAuthorized(actor);
        VisionImagePart userImg = null;
        if (questionImage != null && !questionImage.isEmpty()) {
            String fn = str(questionImage.getOriginalFilename());
            if (!MultimodalDocumentParser.isImageMediaOrExtension(fn, questionImage.getContentType())) {
                throw badRequest("提问附图仅支持 PNG / JPG / JPEG / WEBP 图片");
            }
            String mime = MultimodalDocumentParser.resolveCanonicalMediaType(fn, questionImage.getContentType());
            byte[] compact = MultimodalDocumentParser.downscaleForVisionIfNeeded(questionImage.getBytes(), mime, 1024);
            userImg = new VisionImagePart(compact == questionImage.getBytes() ? mime : "image/jpeg", compact);
        }
        return answerInternal(adminActor, body, userImg);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> answerInternal(
            AdminActor adminActor,
            Map<String, Object> body,
            VisionImagePart userQuestionImage) {
        YaoguangTianquanActor actor = currentActor(adminActor);
        assertAssistantAuthorized(actor);
        String evalMenuCode = resolveEffectiveMenuCode(actor, "yaoguang.page.assistant");
        String question = requireText(body, "question", "请输入问题");
        List<Long> kbIds = parseKbIds(body);
        if (kbIds.isEmpty()) {
            throw badRequest("请至少选择一个知识库");
        }

        // If user attached a question image (e.g. error screenshot), augment retrieval query with image semantics
        String effectiveRetrievalQuery = question;
        if (userQuestionImage != null) {
            KbScopeContext firstCtx = loadKbScopeContext(actor, kbIds.getFirst(), false, evalMenuCode, "yaoguang:kb:manage");
            Map<String, Object> kbMeta = callInTenant(firstCtx.ownerTenantId, actor.username(), () ->
                    requireOne("SELECT chat_model, vision_model, egress_policy FROM yaoguang_knowledge_base WHERE tenant_id = ? AND id = ? AND deleted_at IS NULL",
                            firstCtx.ownerTenantId, kbIds.getFirst(), "知识库不存在"));
            String imgDesc = visionExtractor.analyzeQueryImage(
                    userQuestionImage.imageBytes(), userQuestionImage.mimeType(), question,
                    str(kbMeta.get("vision_model")), str(kbMeta.get("chat_model")),
                    strOrDefault(kbMeta.get("egress_policy"), "LOCAL_ONLY"), "question-image");
            if (!imgDesc.isBlank()) {
                effectiveRetrievalQuery = question + " " + imgDesc;
            }
        }

        Map<String, Object> retrieveReq = new LinkedHashMap<>(body);
        retrieveReq.put("query", effectiveRetrievalQuery);
        Map<String, Object> retrieved = retrieveInternal(actor, retrieveReq, evalMenuCode);
        List<Map<String, Object>> hits = (List<Map<String, Object>>) retrieved.get("hits");

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("embeddingMs", retrieved.get("embeddingMs"));
        out.put("searchMs", retrieved.get("searchMs"));
        out.put("authorizedDocCount", retrieved.get("authorizedDocCount"));

        if (hits == null || hits.isEmpty()) {
            out.put("outcome", "NO_EVIDENCE");
            out.put("answer", "在您当前数据权限可访问的知识范围内（含本租户授权库与官方公共向量库），未找到可引用的依据。");
            out.put("citations", List.of());
            out.put("model", "");
            out.put("generateMs", 0L);
            out.put("multimodalUsed", false);
            return out;
        }

        Map<String, Object> topHit = hits.getFirst();
        String chatModel = str(topHit.get("chatModel"));
        String visionModel = str(topHit.get("visionModel"));
        String egressPolicy = strOrDefault(topHit.get("egressPolicy"), "LOCAL_ONLY");

        // Assemble prompt with adjacent chunk window expansion (chunk_index ± 1) and collect top matched S3 images
        StringBuilder prompt = new StringBuilder();
        prompt.append("你是企业内部严谨的多模态知识库问答助手。请严格仅依据以下【已授权检索证据】（含文本、表格及图片视觉内容）用中文回答用户问题，并在关键结论处标注引用编号如 [1]、[2]。如果证据不足以回答，请明确说明，绝不要编造。\n\n");
        if (body.get("history") instanceof List<?> hist && !hist.isEmpty()) {
            prompt.append("【近期对话上下文】\n");
            int start = Math.max(0, hist.size() - 4);
            for (int i = start; i < hist.size(); i++) {
                if (hist.get(i) instanceof Map<?, ?> turn) {
                    prompt.append("用户: ").append(str(turn.get("question"))).append("\n");
                    prompt.append("助手: ").append(str(turn.get("answer"))).append("\n");
                }
            }
            prompt.append("\n");
        }

        List<VisionImagePart> visionImages = new ArrayList<>();
        if (userQuestionImage != null) {
            visionImages.add(userQuestionImage);
        }
        int maxVisionImgs = Math.max(1, workspaceProperties.getMaxVisionQaImages());

        prompt.append("【已授权检索证据】\n");
        for (int i = 0; i < hits.size(); i++) {
            Map<String, Object> h = hits.get(i);
            String scopeLabel = WorkspaceTenantResolver.SCOPE_PLATFORM_PUBLIC.equals(h.get("kbScope")) ? "官方公共库" : "本租户库";
            String pageLabel = h.get("pageNo") != null ? (" | 第" + h.get("pageNo") + "页") : "";
            prompt.append("[").append(i + 1).append("] 来源(").append(scopeLabel).append("): ")
                    .append(h.get("kbName")).append(" / ").append(h.get("folderName"))
                    .append(" / ").append(h.get("title")).append(pageLabel).append("\n");

            String expandedEvidence = expandAdjacentWindow(actor, h);
            prompt.append(expandedEvidence).append("\n\n");

            if (visionImages.size() < maxVisionImgs && h.get("assetId") != null) {
                VisionImagePart loaded = tryLoadCompactHitImage(actor, h);
                if (loaded != null) {
                    visionImages.add(loaded);
                }
            }
        }
        prompt.append("【用户问题】\n").append(question);
        String finalPrompt = prompt.length() > 58_000 ? prompt.substring(0, 58_000) : prompt.toString();

        long genStart = System.currentTimeMillis();
        String usedModel = chatModel;
        boolean multimodalUsed = false;
        String outcome = "ANSWERED";
        String answerText;
        try {
            if (!visionImages.isEmpty()) {
                String candidateVisionModel = !visionModel.isEmpty() ? visionModel : chatModel;
                try {
                    answerText = modelGatewayClient.generateMultimodal(
                            candidateVisionModel, egressPolicy, finalPrompt, visionImages, 1200);
                    usedModel = candidateVisionModel;
                    multimodalUsed = true;
                } catch (Exception visionFallback) {
                    log.debug("Multimodal VQA fell back to OCR/summary grounded text generation model={}: {}",
                            chatModel, visionFallback.getMessage());
                    answerText = modelGatewayClient.generateText(chatModel, egressPolicy, finalPrompt, 1200);
                }
            } else {
                answerText = modelGatewayClient.generateText(chatModel, egressPolicy, finalPrompt, 1200);
            }
        } catch (Exception llmUnavailable) {
            log.warn("Chat model '{}' is not yet available in Yuheng ({}); returning grounded extractive citations",
                    chatModel, llmUnavailable.getMessage());
            outcome = "EXTRACTIVE_FALLBACK";
            answerText = buildExtractiveFallbackAnswer(hits, chatModel);
        }
        long generateMs = System.currentTimeMillis() - genStart;

        out.put("outcome", outcome);
        out.put("answer", answerText);
        out.put("citations", hits);
        out.put("model", usedModel);
        out.put("multimodalUsed", multimodalUsed);
        out.put("generateMs", generateMs);
        return out;
    }

    // ==================== 8. Manual Wiki Creation & Tenant-Isolated Global Jobs ====================

    public Map<String, Object> createManualWikiPage(AdminActor adminActor, long kbId, Map<String, Object> body) {
        YaoguangTianquanActor actor = currentActor(adminActor);
        assertWikiWriteAuthorized(actor);
        KbScopeContext ctx = loadKbScopeContext(actor, kbId, true,
                resolveEffectiveMenuCode(actor, "yaoguang.page.wiki"), "yaoguang:wiki:write");
        if (!ctx.kbLevel.atLeast(AccessLevel.EDITOR)) {
            throw forbidden("当前账号无权在此知识库创建 Wiki 页面");
        }
        String title = requireText(body, "title", "Wiki 标题不能为空");
        String markdown = strOrDefault(body.get("markdown"), "# " + title + "\n\n在此编写 Wiki 正文内容...");
        String rawSlug = str(body.get("slug"));
        String slug = rawSlug.isEmpty()
                ? ("wiki-" + Long.toString(Math.abs(nextLongId()), 36).toLowerCase(Locale.ROOT))
                : rawSlug;
        Long categoryId = toLongNullable(body.get("categoryId"));
        List<String> tags = toStringList(body.get("tags"));

        long pageId = nextLongId();
        long revId = nextLongId();
        runTxInTenant(ctx.ownerTenantId, actor.username(), () -> {
            long tid = ctx.ownerTenantId;
            Timestamp now = Timestamp.from(Instant.now());
            jdbc().update(
                    "INSERT INTO yaoguang_wiki_page (id, tenant_id, create_user_id, create_time, update_user_id, update_time, version, "
                            + "kb_id, slug, revision, org_id, dept_id, category_id) "
                            + "VALUES (?, ?, ?, ?, ?, ?, 0, ?, ?, 1, ?, ?, ?)",
                    pageId, tid, actor.username(), now, actor.username(), now,
                    kbId, slug, safeOrg(actor.orgId()), safeOrg(actor.deptId()), categoryId);

            jdbc().update(
                    "INSERT INTO yaoguang_wiki_revision (id, tenant_id, create_user_id, create_time, update_user_id, update_time, version, "
                            + "kb_id, page_id, title, markdown, tags, links, sources, content_hash, author_actor_id, publication_status, review_status, "
                            + "publication_policy_snapshot, ever_published, revision) "
                            + "VALUES (?, ?, ?, ?, ?, ?, 0, ?, ?, ?, ?, ?, '[]', '[]', ?, ?, "
                            + "'DRAFT', 'NOT_REQUIRED', 'DIRECT', false, 1)",
                    revId, tid, actor.username(), now, actor.username(), now,
                    kbId, pageId, title, markdown, toJson(tags), sha256Hex(markdown), actor.username());

            jdbc().update(
                    "UPDATE yaoguang_wiki_page SET draft_revision_id = ?, update_time = ? WHERE tenant_id = ? AND id = ? AND deleted_at IS NULL",
                    revId, now, tid, pageId);
            return null;
        });

        return Map.of("id", String.valueOf(pageId), "kbId", String.valueOf(kbId), "slug", slug, "title", title, "draftRevisionId", String.valueOf(revId));
    }

    public Map<String, Object> listGlobalJobs(AdminActor adminActor, Long kbIdFilter, String statusFilter, int page, int size) {
        YaoguangTianquanActor actor = currentActor(adminActor);
        assertJobsReadAuthorized(actor);
        YaoguangTianquanActor.CompiledDataScope jobsScope = actor.menuScope("yaoguang.page.jobs");
        long actorTid = tenantResolver.actorTenantId(actor);
        // Only list jobs belonging to the current tenant's own shard (strictly hides control's or other tenants' background jobs)
        Map<Long, String> kbNames = new LinkedHashMap<>();
        List<Map<String, Object>> ownKbs = callInTenant(actorTid, actor.username(),
                () -> queryTenantKnowledgeBases(actor, actorTid, false, "", ""));
        for (Map<String, Object> kb : ownKbs) {
            long id = Long.parseLong(String.valueOf(kb.get("id")));
            if (kbIdFilter == null || kbIdFilter == id) {
                kbNames.put(id, String.valueOf(kb.get("name")));
            }
        }
        // Also include tenant KBs within yaoguang.page.jobs RBAC3 DataScope so job-monitoring roles without KB menu still see scoped jobs
        List<Map<String, Object>> tenantKbRows = callInTenant(actorTid, actor.username(), () ->
                jdbc().queryForList(
                        "SELECT id, name, org_id, dept_id, create_user_id FROM yaoguang_knowledge_base "
                                + "WHERE tenant_id = ? AND deleted_at IS NULL",
                        actorTid));
        for (Map<String, Object> r : tenantKbRows) {
            long id = toLong(r.get("id"));
            if ((kbIdFilter == null || kbIdFilter == id)
                    && !kbNames.containsKey(id)
                    && jobsScope.matchesRow(toLongNullable(r.get("org_id")), toLongNullable(r.get("dept_id")),
                            str(r.get("create_user_id")), actor.username())) {
                kbNames.put(id, str(r.get("name")));
            }
        }
        if (kbNames.isEmpty()) {
            return Map.of("items", List.of(), "page", page, "size", size, "total", 0);
        }
        return callInTenant(actorTid, actor.username(), () -> {
            String inClause = kbNames.keySet().stream().map(String::valueOf).collect(Collectors.joining(","));
            StringBuilder where = new StringBuilder("WHERE tenant_id = ? AND deleted_at IS NULL AND kb_id IN (")
                    .append(inClause).append(")");
            List<Object> args = new ArrayList<>();
            args.add(actorTid);
            if (statusFilter != null && !statusFilter.isBlank()) {
                where.append(" AND status = ? ");
                args.add(statusFilter.trim().toUpperCase(Locale.ROOT));
            }
            appendCompiledScopePredicate(where, args, jobsScope, actor);

            Integer total = jdbc().queryForObject(
                    "SELECT COUNT(*) FROM yaoguang_knowledge_job " + where,
                    Integer.class, args.toArray());
            int safePage = Math.max(1, page);
            int safeSize = Math.max(1, Math.min(10_000, size));
            List<Object> pageArgs = new ArrayList<>(args);
            pageArgs.add(safeSize);
            pageArgs.add((safePage - 1) * safeSize);

            List<Map<String, Object>> rows = jdbc().queryForList(
                    "SELECT id, kb_id, type, resource_id, status, stage, attempt, error_code, retry_of_job_id, revision, "
                            + "org_id, dept_id, create_user_id, create_time, update_time "
                            + "FROM yaoguang_knowledge_job " + where
                            + " ORDER BY create_time DESC, id DESC LIMIT ? OFFSET ?",
                    pageArgs.toArray());

            List<Map<String, Object>> items = new ArrayList<>();
            for (Map<String, Object> r : rows) {
                if (!jobsScope.matchesRow(toLongNullable(r.get("org_id")), toLongNullable(r.get("dept_id")),
                        str(r.get("create_user_id")), actor.username())) {
                    continue;
                }
                long kid = toLong(r.get("kb_id"));
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("id", String.valueOf(toLong(r.get("id"))));
                item.put("kbId", String.valueOf(kid));
                item.put("kbName", kbNames.getOrDefault(kid, ""));
                item.put("type", str(r.get("type")));
                item.put("resourceId", r.get("resource_id") == null ? null : str(r.get("resource_id")));
                item.put("status", str(r.get("status")));
                item.put("stage", str(r.get("stage")));
                item.put("attempt", toInt(r.get("attempt"), 0));
                item.put("errorCode", str(r.get("error_code")));
                item.put("retryOfJobId", r.get("retry_of_job_id") == null ? null : String.valueOf(toLong(r.get("retry_of_job_id"))));
                item.put("revision", toLong(r.get("revision")));
                item.put("createdAt", iso(r.get("create_time")));
                item.put("updatedAt", iso(r.get("update_time")));
                items.add(item);
            }
            return Map.of("items", items, "page", safePage, "size", safeSize, "total", total == null ? 0 : total);
        });
    }

    private void assertJobsReadAuthorized(YaoguangTianquanActor actor) {
        if (actor.superAdmin() || actor.tenantAdmin()) {
            return;
        }
        if (!actor.hasPage("yaoguang.page.jobs")) {
            throw new TianquanDataScopeAccessDeniedException(
                    "DATA_SCOPE_MENU_FORBIDDEN", "当前账号缺少索引任务监控页面权限 (yaoguang.page.jobs)");
        }
    }

    private void assertRetrievalAuthorized(YaoguangTianquanActor actor) {
        if (actor.superAdmin() || actor.tenantAdmin()) {
            return;
        }
        if (!actor.hasPage("yaoguang.page.retrieval")) {
            throw new TianquanDataScopeAccessDeniedException(
                    "DATA_SCOPE_MENU_FORBIDDEN", "当前账号缺少召回与权限调试页面权限 (yaoguang.page.retrieval)");
        }
        if (!actor.hasAction("yaoguang:rag:retrieve")) {
            throw new TianquanDataScopeAccessDeniedException(
                    "DATA_SCOPE_ACTION_FORBIDDEN", "当前账号缺少召回检索操作权限 (yaoguang:rag:retrieve)");
        }
    }

    private void assertAssistantAuthorized(YaoguangTianquanActor actor) {
        if (actor.superAdmin() || actor.tenantAdmin()) {
            return;
        }
        if (!actor.hasPage("yaoguang.page.assistant")) {
            throw new TianquanDataScopeAccessDeniedException(
                    "DATA_SCOPE_MENU_FORBIDDEN", "当前账号缺少知识问答助手页面权限 (yaoguang.page.assistant)");
        }
        if (!actor.hasAction("yaoguang:rag:ask")) {
            throw new TianquanDataScopeAccessDeniedException(
                    "DATA_SCOPE_ACTION_FORBIDDEN", "当前账号缺少知识问答操作权限 (yaoguang:rag:ask)");
        }
    }

    private void assertWikiWriteAuthorized(YaoguangTianquanActor actor) {
        if (actor.superAdmin() || actor.tenantAdmin()) {
            return;
        }
        if (!actor.hasPage("yaoguang.page.wiki")) {
            throw new TianquanDataScopeAccessDeniedException(
                    "DATA_SCOPE_MENU_FORBIDDEN", "当前账号缺少 Wiki 与知识图谱页面权限 (yaoguang.page.wiki)");
        }
        if (!actor.hasAction("yaoguang:wiki:write")) {
            throw new TianquanDataScopeAccessDeniedException(
                    "DATA_SCOPE_ACTION_FORBIDDEN", "当前账号缺少编写 Wiki 页面操作权限 (yaoguang:wiki:write)");
        }
    }

    private static String resolveEffectiveMenuCode(YaoguangTianquanActor actor, String preferredMenuCode) {
        if (actor != null && actor.menuScopes() != null && actor.menuScopes().containsKey(preferredMenuCode)) {
            return preferredMenuCode;
        }
        return "yaoguang.page.knowledge";
    }

    static void appendCompiledScopePredicate(
            StringBuilder where,
            List<Object> params,
            YaoguangTianquanActor.CompiledDataScope scope,
            YaoguangTianquanActor actor) {
        if (scope == null || scope.all()) {
            return;
        }
        TianquanMeDataScopeVO starterActor = actor.toStarterVo();
        try (TianquanDataScopeContext.ScopeToken ignored = TianquanDataScopeContext.openActor(starterActor)) {
            TianquanDataScopeSqlHelper.appendScopePredicate(
                    where, params, TianquanDataScopeSqlHelper.SqlColumns.standard(null),
                    scope.toStarterScope(), starterActor);
        }
    }

    // ==================== Internal Helpers ====================

    private KbScopeContext loadKbScopeContext(YaoguangTianquanActor actor, long kbId, boolean requireWrite) {
        return loadKbScopeContext(actor, kbId, requireWrite, "yaoguang.page.knowledge", "yaoguang:kb:manage");
    }

    private KbScopeContext loadKbScopeContext(
            YaoguangTianquanActor actor,
            long kbId,
            boolean requireWrite,
            String menuCode,
            String writeActionCode) {
        long actorTid = tenantResolver.actorTenantId(actor);
        long controlTid = tenantResolver.controlTenantId();

        // 1. Check actor's own tenant shard first
        List<Map<String, Object>> ownRows = callInTenant(actorTid, actor.username(), () ->
                jdbc().queryForList(
                        "SELECT id, tenant_id, kb_scope, owner_actor_id, create_user_id, org_id, dept_id, visibility, members::text AS members_json "
                                + "FROM yaoguang_knowledge_base WHERE tenant_id = ? AND id = ? AND deleted_at IS NULL",
                        actorTid, kbId));
        if (!ownRows.isEmpty()) {
            Map<String, Object> kbMap = ownRows.getFirst();
            String kbScope = tenantResolver.normalizeKbScope(str(kbMap.get("kb_scope")));
            if (requireWrite) {
                tenantResolver.assertCanMutateKb(actor, actorTid, kbScope);
            }
            return callInTenant(actorTid, actor.username(),
                    () -> buildSameTenantKbScopeContext(actor, actorTid, kbId, kbScope, kbMap, menuCode, writeActionCode));
        }

        // 2. If actor is non-control, check control shard strictly for PLATFORM_PUBLIC KB
        if (actorTid != controlTid) {
            List<Map<String, Object>> pubRows = callInTenant(controlTid, actor.username(), () ->
                    jdbc().queryForList(
                            "SELECT id, tenant_id, kb_scope, owner_actor_id, create_user_id, org_id, dept_id, visibility, members::text AS members_json "
                                    + "FROM yaoguang_knowledge_base WHERE tenant_id = ? AND id = ? AND kb_scope = 'PLATFORM_PUBLIC' AND deleted_at IS NULL",
                            controlTid, kbId));
            if (!pubRows.isEmpty()) {
                if (requireWrite) {
                    tenantResolver.assertCanMutateKb(actor, controlTid, WorkspaceTenantResolver.SCOPE_PLATFORM_PUBLIC);
                }
                Map<String, Object> kbMap = pubRows.getFirst();
                return callInTenant(controlTid, actor.username(),
                        () -> buildCrossTenantPublicKbScopeContext(controlTid, kbId, kbMap));
            }
        }
        throw notFound("知识库不存在");
    }

    private KbScopeContext buildSameTenantKbScopeContext(
            YaoguangTianquanActor actor, long tid, long kbId, String kbScope, Map<String, Object> kbMap,
            String menuCode, String writeActionCode) {
        KbRow kb = toKbRow(kbMap);
        Map<Long, List<AclEntry>> kbAcls = new HashMap<>();
        Map<Long, List<AclEntry>> folderAcls = new HashMap<>();
        Map<Long, List<AclEntry>> docAcls = new HashMap<>();
        for (Map<String, Object> r : jdbc().queryForList(
                "SELECT resource_type, resource_id, principal_type, principal_id, principal_name, permission_level "
                        + "FROM yaoguang_knowledge_acl WHERE tenant_id = ? AND kb_id = ? AND deleted_at IS NULL", tid, kbId)) {
            AclEntry entry = new AclEntry(str(r.get("resource_type")), toLong(r.get("resource_id")),
                    str(r.get("principal_type")), str(r.get("principal_id")), str(r.get("principal_name")), str(r.get("permission_level")));
            switch (entry.resourceType()) {
                case "KB" -> kbAcls.computeIfAbsent(entry.resourceId(), k -> new ArrayList<>()).add(entry);
                case "FOLDER" -> folderAcls.computeIfAbsent(entry.resourceId(), k -> new ArrayList<>()).add(entry);
                case "DOCUMENT" -> docAcls.computeIfAbsent(entry.resourceId(), k -> new ArrayList<>()).add(entry);
                default -> {}
            }
        }

        AccessLevel kbLevel;
        if (WorkspaceTenantResolver.SCOPE_PLATFORM_PUBLIC.equals(kbScope)) {
            kbLevel = tenantResolver.canMaintainPlatformPublic(actor) ? AccessLevel.MANAGER : AccessLevel.READER;
        } else {
            kbLevel = evaluator.evaluateKb(actor, kb, kbAcls.getOrDefault(kbId, List.of()),
                    menuCode, writeActionCode);
        }

        List<FolderRow> allFolders = loadAllFolders(tid, kbId);
        Map<Long, FolderRow> folderById = new LinkedHashMap<>();
        for (FolderRow f : allFolders) folderById.put(f.id(), f);

        Map<Long, AccessLevel> folderLevelById = new HashMap<>();
        List<FolderRow> visibleFolders = new ArrayList<>();
        for (FolderRow f : allFolders) {
            AccessLevel fl = evaluator.evaluateFolder(actor, kb, kbLevel, f, folderById, folderAcls, menuCode);
            if (WorkspaceTenantResolver.SCOPE_PLATFORM_PUBLIC.equals(kbScope)
                    && !tenantResolver.canMaintainPlatformPublic(actor)
                    && fl.atLeast(AccessLevel.READER)) {
                fl = AccessLevel.READER;
            }
            folderLevelById.put(f.id(), fl);
            if (fl.atLeast(AccessLevel.READER)) visibleFolders.add(f);
        }
        return new KbScopeContext(tid, kbScope, false, kb, kbLevel, allFolders, folderById, folderLevelById, visibleFolders, folderAcls, docAcls);
    }

    private KbScopeContext buildCrossTenantPublicKbScopeContext(long controlTid, long kbId, Map<String, Object> kbMap) {
        KbRow kb = toKbRow(kbMap);
        List<FolderRow> allFolders = loadAllFolders(controlTid, kbId);
        Map<Long, FolderRow> folderById = new LinkedHashMap<>();
        for (FolderRow f : allFolders) folderById.put(f.id(), f);

        Map<Long, AccessLevel> folderLevelById = new HashMap<>();
        List<FolderRow> visibleFolders = new ArrayList<>();
        for (FolderRow f : allFolders) {
            boolean restricted = isFolderOrAncestorRestricted(f, folderById);
            AccessLevel fl = restricted ? AccessLevel.NONE : AccessLevel.READER;
            folderLevelById.put(f.id(), fl);
            if (fl.atLeast(AccessLevel.READER)) visibleFolders.add(f);
        }
        return new KbScopeContext(
                controlTid,
                WorkspaceTenantResolver.SCOPE_PLATFORM_PUBLIC,
                true,
                kb,
                AccessLevel.READER,
                allFolders,
                folderById,
                folderLevelById,
                visibleFolders,
                Map.of(),
                Map.of());
    }

    private static boolean isFolderOrAncestorRestricted(FolderRow folder, Map<Long, FolderRow> folderById) {
        FolderRow cur = folder;
        int guard = 0;
        while (cur != null && guard++ < 32) {
            if ("RESTRICTED".equalsIgnoreCase(cur.accessMode())) {
                return true;
            }
            cur = cur.parentId() == null ? null : folderById.get(cur.parentId());
        }
        return false;
    }

    private AccessLevel evaluateDocAccess(YaoguangTianquanActor actor, KbScopeContext ctx, DocScopeRow doc) {
        return evaluateDocAccess(actor, ctx, doc, "yaoguang.page.knowledge");
    }

    private AccessLevel evaluateDocAccess(
            YaoguangTianquanActor actor,
            KbScopeContext ctx,
            DocScopeRow doc,
            String menuCode) {
        if (ctx.crossTenantPublicRead) {
            if ("RESTRICTED".equalsIgnoreCase(doc.accessMode())) {
                return AccessLevel.NONE;
            }
            if (doc.folderId() != null) {
                AccessLevel fl = ctx.folderLevelById.getOrDefault(doc.folderId(), AccessLevel.NONE);
                return fl.atLeast(AccessLevel.READER) ? AccessLevel.READER : AccessLevel.NONE;
            }
            return AccessLevel.READER;
        }
        AccessLevel lvl = evaluator.evaluateDocument(actor, ctx.kb, ctx.kbLevel, doc, ctx.folderById, ctx.folderAclsById,
                ctx.docAclsById.getOrDefault(doc.id(), List.of()), menuCode);
        if (WorkspaceTenantResolver.SCOPE_PLATFORM_PUBLIC.equals(ctx.kbScope)
                && !tenantResolver.canMaintainPlatformPublic(actor)
                && lvl.atLeast(AccessLevel.READER)) {
            return AccessLevel.READER;
        }
        return lvl;
    }

    private KbRetrievalPlan compileKbRetrievalPlan(
            YaoguangTianquanActor actor,
            KbScopeContext ctx,
            long kbId,
            Long folderId,
            boolean includeSubfolders,
            Long categoryId,
            boolean applyFolderFilter,
            String evalMenuCode) {
        long tid = ctx.ownerTenantId;
        Set<Long> folderFilter = null;
        if (folderId != null && applyFolderFilter) {
            FolderRow targetFolder = ctx.folderById.get(folderId);
            if (targetFolder == null || !ctx.folderLevelById.getOrDefault(folderId, AccessLevel.NONE).atLeast(AccessLevel.READER)) {
                return null;
            }
            folderFilter = new LinkedHashSet<>();
            folderFilter.add(folderId);
            if (includeSubfolders) {
                for (FolderRow f : ctx.allFolders) {
                    if (f.treePath().startsWith(targetFolder.treePath())
                            && ctx.folderLevelById.getOrDefault(f.id(), AccessLevel.NONE).atLeast(AccessLevel.READER)) {
                        folderFilter.add(f.id());
                    }
                }
            }
        }
        List<Long> readableDocIds = new ArrayList<>();
        Map<Long, DocMeta> docMetaById = new HashMap<>();
        Map<Long, String> categoryNames = loadCategoryNameMap(tid);
        List<Map<String, Object>> docRows = jdbc().queryForList(
                "SELECT id, folder_id, category_id, title, file_name, source_type, rag_enabled, access_mode, org_id, dept_id, create_user_id "
                        + "FROM yaoguang_knowledge_document WHERE tenant_id = ? AND kb_id = ? AND deleted_at IS NULL AND active_revision_id IS NOT NULL",
                tid, kbId);
        for (Map<String, Object> dr : docRows) {
            if (Boolean.FALSE.equals(dr.get("rag_enabled"))) continue;
            long docId = toLong(dr.get("id"));
            Long dfId = toLongNullable(dr.get("folder_id"));
            Long dcId = toLongNullable(dr.get("category_id"));
            if (folderFilter != null && (dfId == null || !folderFilter.contains(dfId))) continue;
            if (categoryId != null && !ctx.crossTenantPublicRead && !Objects.equals(dcId, categoryId)) continue;

            DocScopeRow ds = new DocScopeRow(docId, kbId, dfId, dcId,
                    strOrDefault(dr.get("access_mode"), "INHERIT"),
                    toLongNullable(dr.get("org_id")), toLongNullable(dr.get("dept_id")), str(dr.get("create_user_id")));
            AccessLevel lvl = evaluateDocAccess(actor, ctx, ds, evalMenuCode);
            if (lvl.atLeast(AccessLevel.READER)) {
                readableDocIds.add(docId);
                String title = str(dr.get("title"));
                if (title.isEmpty()) title = str(dr.get("file_name"));
                String fName = dfId != null && ctx.folderById.containsKey(dfId) ? ctx.folderById.get(dfId).name() : "根目录";
                String cName = dcId != null ? categoryNames.getOrDefault(dcId, "") : "";
                docMetaById.put(docId, new DocMeta(docId, title, str(dr.get("file_name")), strOrDefault(dr.get("source_type"), "FILE"), dfId, fName, cName));
            }
        }
        if (readableDocIds.isEmpty()) {
            return null;
        }
        Map<String, Object> kbMeta = requireOne(
                "SELECT name, embedding_model, embedding_space_id, dimensions, egress_policy, chat_model, vision_model, kb_scope "
                        + "FROM yaoguang_knowledge_base WHERE tenant_id = ? AND id = ? AND deleted_at IS NULL",
                tid, kbId, "知识库不存在");
        return new KbRetrievalPlan(
                tid,
                kbId,
                str(kbMeta.get("name")),
                tenantResolver.normalizeKbScope(str(kbMeta.get("kb_scope"))),
                str(kbMeta.get("embedding_model")),
                str(kbMeta.get("embedding_space_id")),
                toInt(kbMeta.get("dimensions"), 0),
                strOrDefault(kbMeta.get("egress_policy"), "LOCAL_ONLY"),
                str(kbMeta.get("chat_model")),
                str(kbMeta.get("vision_model")),
                readableDocIds,
                docMetaById);
    }

    private String expandAdjacentWindow(YaoguangTianquanActor actor, Map<String, Object> hit) {
        String modality = strOrDefault(hit.get("modality"), "TEXT");
        String baseExcerpt = str(hit.get("excerpt"));
        if (!"TEXT".equals(modality)) {
            return baseExcerpt;
        }
        long ownerTid = toLong(hit.get("ownerTenantId"));
        long kbId = toLong(hit.get("kbId"));
        long revId = toLong(hit.get("documentRevisionId"));
        int chunkIdx = toInt(hit.get("chunkIndex"), -1);
        if (ownerTid <= 0L || kbId <= 0L || revId <= 0L || chunkIdx < 0) {
            return baseExcerpt;
        }
        try {
            return callInTenant(ownerTid, actor.username(), () -> {
                List<Map<String, Object>> neighbors = jdbc().queryForList(
                        "SELECT chunk_index, left(content, 600) AS snippet FROM yaoguang_knowledge_chunk "
                                + "WHERE tenant_id = ? AND kb_id = ? AND revision_id = ? AND modality = 'TEXT' "
                                + "AND chunk_index BETWEEN ? AND ? AND deleted_at IS NULL ORDER BY chunk_index ASC",
                        ownerTid, kbId, revId, Math.max(0, chunkIdx - 1), chunkIdx + 1);
                if (neighbors.size() <= 1) {
                    return baseExcerpt;
                }
                StringBuilder sb = new StringBuilder();
                for (Map<String, Object> n : neighbors) {
                    int idx = toInt(n.get("chunk_index"), chunkIdx);
                    if (idx == chunkIdx) {
                        sb.append(baseExcerpt).append("\n");
                    } else {
                        sb.append(str(n.get("snippet"))).append("\n");
                    }
                }
                return sb.toString().trim();
            });
        } catch (Exception ignored) {
            return baseExcerpt;
        }
    }

    private VisionImagePart tryLoadCompactHitImage(YaoguangTianquanActor actor, Map<String, Object> hit) {
        long ownerTid = toLong(hit.get("ownerTenantId"));
        long kbId = toLong(hit.get("kbId"));
        Long assetId = toLongNullable(hit.get("assetId"));
        if (ownerTid <= 0L || kbId <= 0L || assetId == null) {
            return null;
        }
        try {
            return callInTenant(ownerTid, actor.username(), () -> {
                List<Map<String, Object>> rows = jdbc().queryForList(
                        "SELECT mime_type, storage_type, storage_key, raw_bytes FROM yaoguang_knowledge_asset "
                                + "WHERE tenant_id = ? AND kb_id = ? AND id = ? AND deleted_at IS NULL",
                        ownerTid, kbId, assetId);
                if (rows.isEmpty()) return null;
                Map<String, Object> r = rows.getFirst();
                String mime = strOrDefault(r.get("mime_type"), "image/png");
                byte[] orig = objectStorage.readBytes(
                        strOrDefault(r.get("storage_type"), "INLINE"),
                        str(r.get("storage_key")),
                        r.get("raw_bytes") instanceof byte[] b ? b : null);
                byte[] compact = MultimodalDocumentParser.downscaleForVisionIfNeeded(orig, mime, 1024);
                return new VisionImagePart(compact == orig ? mime : "image/jpeg", compact);
            });
        } catch (Exception ex) {
            return null;
        }
    }

    private List<Map<String, Object>> listDocumentAssetsInternal(long tid, long kbId, long docId, Long revId) {
        String revClause = revId != null ? " AND document_revision_id = ? " : "";
        Object[] args = revId != null ? new Object[]{tid, kbId, docId, revId} : new Object[]{tid, kbId, docId};
        List<Map<String, Object>> rows = jdbc().queryForList(
                "SELECT id, asset_kind, file_name, mime_type, byte_size, width, height, page_no, asset_index, ocr_text, visual_summary "
                        + "FROM yaoguang_knowledge_asset WHERE tenant_id = ? AND kb_id = ? AND document_id = ? AND deleted_at IS NULL"
                        + revClause + " ORDER BY asset_index ASC, id ASC",
                args);
        List<Map<String, Object>> items = new ArrayList<>(rows.size());
        for (Map<String, Object> r : rows) {
            long aid = toLong(r.get("id"));
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", String.valueOf(aid));
            m.put("assetKind", str(r.get("asset_kind")));
            m.put("fileName", str(r.get("file_name")));
            m.put("mimeType", str(r.get("mime_type")));
            m.put("byteSize", toLong(r.get("byte_size")));
            m.put("width", r.get("width"));
            m.put("height", r.get("height"));
            m.put("pageNo", r.get("page_no"));
            m.put("url", buildAssetContentUrl(kbId, aid));
            m.put("ocrText", str(r.get("ocr_text")));
            m.put("visualSummary", str(r.get("visual_summary")));
            items.add(m);
        }
        return items;
    }

    private static String buildExtractiveFallbackAnswer(List<Map<String, Object>> hits, String chatModel) {
        StringBuilder sb = new StringBuilder();
        sb.append("已通过多租户混合检索（bge-m3 HNSW + 分词全文 RRF）命中 ").append(hits.size())
                .append(" 条授权依据（注：玉衡对话模型 `").append(chatModel)
                .append("` 暂未接入或不可用，以下直接列出高置信度原文与多模态摘要证据）：\n\n");
        int limit = Math.min(3, hits.size());
        for (int i = 0; i < limit; i++) {
            Map<String, Object> h = hits.get(i);
            sb.append("[").append(i + 1).append("] **").append(h.get("kbName")).append(" / ").append(h.get("title")).append("**");
            if (h.get("pageNo") != null) {
                sb.append("（第 ").append(h.get("pageNo")).append(" 页）");
            }
            sb.append("\n").append(str(h.get("excerpt"))).append("\n\n");
        }
        return sb.toString().trim();
    }

    private ResolvedEmbeddingModel resolveEmbeddingModelPolicy(String embeddingModelKey) {
        List<KnowledgeModelPolicyDTO> policies = modelGatewayClient.describeModels(
                List.of(embeddingModelKey.trim()));
        KnowledgeModelPolicyDTO emb = policies.stream()
                .filter(p -> embeddingModelKey.trim().equals(p.getModelKey()))
                .findFirst()
                .orElseThrow(() -> badRequest("未找到所选嵌入模型策略: " + embeddingModelKey));
        if (emb.getKind() != KnowledgeModelKindEnum.EMBEDDING
                || emb.getDeployments() == null
                || !emb.getDeployments().contains(KnowledgeModelDeploymentEnum.LOCAL)) {
            throw badRequest("嵌入模型必须为内网本地 EMBEDDING 类型模型");
        }
        int dims = emb.getDimensions() != null && emb.getDimensions() > 0 ? emb.getDimensions() : 1024;
        String space = StringUtils.isNotBlank(emb.getEmbeddingSpaceId())
                ? emb.getEmbeddingSpaceId().trim()
                : (embeddingModelKey.trim() + ":" + dims);
        return new ResolvedEmbeddingModel(space, dims);
    }

    private List<FolderRow> loadAllFolders(long tid, long kbId) {
        List<FolderRow> allFolders = new ArrayList<>();
        for (Map<String, Object> r : jdbc().queryForList(
                "SELECT id, kb_id, parent_id, tree_path, name, sort_order, access_mode, org_id, dept_id, create_user_id "
                        + "FROM yaoguang_knowledge_folder WHERE tenant_id = ? AND kb_id = ? AND deleted_at IS NULL "
                        + "ORDER BY sort_order ASC, id ASC", tid, kbId)) {
            allFolders.add(new FolderRow(toLong(r.get("id")), toLong(r.get("kb_id")), toLongNullable(r.get("parent_id")),
                    str(r.get("tree_path")), str(r.get("name")), toInt(r.get("sort_order"), 0),
                    strOrDefault(r.get("access_mode"), "INHERIT"), toLongNullable(r.get("org_id")),
                    toLongNullable(r.get("dept_id")), str(r.get("create_user_id"))));
        }
        return allFolders;
    }

    private List<DocScopeRow> loadKbDocScopeRows(long tid, long kbId) {
        List<DocScopeRow> out = new ArrayList<>();
        for (Map<String, Object> r : jdbc().queryForList(
                "SELECT id, kb_id, folder_id, category_id, access_mode, org_id, dept_id, create_user_id "
                        + "FROM yaoguang_knowledge_document WHERE tenant_id = ? AND kb_id = ? AND deleted_at IS NULL", tid, kbId)) {
            out.add(new DocScopeRow(toLong(r.get("id")), kbId, toLongNullable(r.get("folder_id")),
                    toLongNullable(r.get("category_id")), strOrDefault(r.get("access_mode"), "INHERIT"),
                    toLongNullable(r.get("org_id")), toLongNullable(r.get("dept_id")), str(r.get("create_user_id"))));
        }
        return out;
    }

    private DocScopeRow loadSingleDocScope(long tid, long kbId, long docId) {
        Map<String, Object> r = requireOne(
                "SELECT id, kb_id, folder_id, category_id, access_mode, org_id, dept_id, create_user_id "
                        + "FROM yaoguang_knowledge_document WHERE tenant_id = ? AND kb_id = ? AND id = ? AND deleted_at IS NULL",
                tid, kbId, docId, "知识条目不存在");
        return new DocScopeRow(toLong(r.get("id")), kbId, toLongNullable(r.get("folder_id")),
                toLongNullable(r.get("category_id")), strOrDefault(r.get("access_mode"), "INHERIT"),
                toLongNullable(r.get("org_id")), toLongNullable(r.get("dept_id")), str(r.get("create_user_id")));
    }

    private AccessLevel resolveResourceLevel(YaoguangTianquanActor actor, KbScopeContext ctx, String rt, long resourceId) {
        return switch (rt) {
            case "KB" -> ctx.kbLevel;
            case "FOLDER" -> ctx.folderLevelById.getOrDefault(resourceId, AccessLevel.NONE);
            case "DOCUMENT" -> {
                DocScopeRow ds = loadSingleDocScope(ctx.ownerTenantId, ctx.kb.id(), resourceId);
                yield evaluateDocAccess(actor, ctx, ds);
            }
            default -> AccessLevel.NONE;
        };
    }

    private String resolveCurrentAccessMode(long tid, long kbId, String rt, long resourceId) {
        return switch (rt) {
            case "KB" -> {
                List<String> l = jdbc().queryForList("SELECT visibility FROM yaoguang_knowledge_base WHERE tenant_id = ? AND id = ? AND deleted_at IS NULL", String.class, tid, kbId);
                yield l.isEmpty() ? "PRIVATE" : strOrDefault(l.getFirst(), "PRIVATE");
            }
            case "FOLDER" -> {
                List<String> l = jdbc().queryForList("SELECT access_mode FROM yaoguang_knowledge_folder WHERE tenant_id = ? AND kb_id = ? AND id = ? AND deleted_at IS NULL", String.class, tid, kbId, resourceId);
                yield l.isEmpty() ? "INHERIT" : strOrDefault(l.getFirst(), "INHERIT");
            }
            default -> {
                List<String> l = jdbc().queryForList("SELECT access_mode FROM yaoguang_knowledge_document WHERE tenant_id = ? AND kb_id = ? AND id = ? AND deleted_at IS NULL", String.class, tid, kbId, resourceId);
                yield l.isEmpty() ? "INHERIT" : strOrDefault(l.getFirst(), "INHERIT");
            }
        };
    }

    private Map<Long, List<AclEntry>> loadAclsByResource(long tid, String resourceType) {
        Map<Long, List<AclEntry>> map = new HashMap<>();
        for (Map<String, Object> r : jdbc().queryForList(
                "SELECT resource_type, resource_id, principal_type, principal_id, principal_name, permission_level "
                        + "FROM yaoguang_knowledge_acl WHERE tenant_id = ? AND resource_type = ? AND deleted_at IS NULL", tid, resourceType)) {
            AclEntry e = new AclEntry(str(r.get("resource_type")), toLong(r.get("resource_id")),
                    str(r.get("principal_type")), str(r.get("principal_id")), str(r.get("principal_name")), str(r.get("permission_level")));
            map.computeIfAbsent(e.resourceId(), k -> new ArrayList<>()).add(e);
        }
        return map;
    }

    private Map<Long, Integer> loadCountMap(String sql, Object... args) {
        Map<Long, Integer> out = new HashMap<>();
        for (Map<String, Object> r : jdbc().queryForList(sql, args)) {
            Long k = toLongNullable(r.get("k"));
            if (k != null) out.put(k, toInt(r.get("c"), 0));
        }
        return out;
    }

    private Map<Long, String> loadCategoryNameMap(long tid) {
        Map<Long, String> out = new HashMap<>();
        for (Map<String, Object> r : jdbc().queryForList(
                "SELECT id, name FROM yaoguang_knowledge_category WHERE tenant_id = ? AND deleted_at IS NULL", tid)) {
            out.put(toLong(r.get("id")), str(r.get("name")));
        }
        return out;
    }

    private Map<String, Object> requireOne(String sql, Object p1, Object p2, String notFoundMsg) {
        List<Map<String, Object>> rows = jdbc().queryForList(sql, p1, p2);
        if (rows.isEmpty()) throw notFound(notFoundMsg);
        return rows.getFirst();
    }

    private Map<String, Object> requireOne(String sql, Object p1, Object p2, Object p3, String notFoundMsg) {
        List<Map<String, Object>> rows = jdbc().queryForList(sql, p1, p2, p3);
        if (rows.isEmpty()) throw notFound(notFoundMsg);
        return rows.getFirst();
    }

    private KbRow toKbRow(Map<String, Object> r) {
        return new KbRow(toLong(r.get("id")), str(r.get("owner_actor_id")), str(r.get("create_user_id")),
                toLongNullable(r.get("org_id")), toLongNullable(r.get("dept_id")),
                strOrDefault(r.get("visibility"), "PRIVATE"), str(r.get("members_json")));
    }

    private static String buildAssetContentUrl(long kbId, long assetId) {
        return "/api/v1/yuheng/admin/workspace/assets/" + assetId + "/content?kbId=" + kbId;
    }

    private static String buildTextContent(String sourceType, String title, Map<String, Object> body) {
        if ("QA_PAIR".equals(sourceType)) {
            String q = str(body.get("question"));
            if (q.isEmpty()) q = title;
            String ans = str(body.get("answer"));
            if (ans.isEmpty()) ans = str(body.get("content"));
            StringBuilder sb = new StringBuilder();
            sb.append("# 标准问题\n").append(q).append("\n\n");
            List<String> similar = toStringList(body.get("similarQuestions"));
            if (!similar.isEmpty()) {
                sb.append("## 相似问法\n");
                for (String s : similar) sb.append("- ").append(s).append("\n");
                sb.append("\n");
            }
            sb.append("## 标准答案\n").append(ans).append("\n");
            return sb.toString();
        }
        String raw = str(body.get("content"));
        if (raw.isEmpty()) return "";
        return raw.startsWith("#") ? raw : ("# " + title + "\n\n" + raw);
    }

    private static String deriveDocStatus(Long activeRevId, String jobStatus) {
        if ("FAILED".equalsIgnoreCase(jobStatus) && activeRevId == null) return "FAILED";
        if ("QUEUED".equalsIgnoreCase(jobStatus) || "RUNNING".equalsIgnoreCase(jobStatus) || "RETRY_WAIT".equalsIgnoreCase(jobStatus)) {
            return activeRevId == null ? "PROCESSING" : "READY";
        }
        return activeRevId != null ? "READY" : "PROCESSING";
    }

    private static String sanitizeFileName(String title) {
        String clean = title.replaceAll("[\\\\/:*?\"<>|\\s]+", "_");
        if (clean.isBlank()) clean = "knowledge_note";
        return clean.length() > 80 ? clean.substring(0, 80) : clean;
    }

    private static String toPgVectorLiteral(float[] vec) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < vec.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(vec[i]);
        }
        return sb.append(']').toString();
    }

    private static String escapeLike(String raw) {
        return raw.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    public static List<Long> parseKbIds(Map<String, Object> body) {
        Set<Long> out = new LinkedHashSet<>();
        Long single = toLongNullable(body.get("kbId"));
        if (single != null && single > 0) out.add(single);
        if (body.get("kbIds") instanceof List<?> list) {
            for (Object item : list) {
                Long id = toLongNullable(item);
                if (id != null && id > 0) out.add(id);
            }
        }
        return new ArrayList<>(out);
    }

    private ScoredHit buildHit(KbRetrievalPlan plan, Map<String, Object> row) {
        long docId = toLong(row.get("document_id"));
        DocMeta meta = plan.docMetaById().get(docId);
        Long assetId = toLongNullable(row.get("asset_id"));
        return new ScoredHit(
                plan.ownerTenantId(),
                plan.kbId(),
                plan.kbName(),
                plan.kbScope(),
                plan.egressPolicy(),
                plan.chatModel(),
                plan.visionModel(),
                toLong(row.get("chunk_id")),
                toInt(row.get("chunk_index"), 0),
                docId,
                toLong(row.get("rev_id")),
                meta != null ? meta.title() : "",
                meta != null ? meta.fileName() : "",
                meta != null ? meta.sourceType() : "FILE",
                meta != null ? meta.folderName() : "根目录",
                meta != null ? meta.categoryName() : "",
                str(row.get("content_hash")),
                str(row.get("excerpt")),
                strOrDefault(row.get("modality"), "TEXT"),
                row.get("page_no") == null ? null : toInt(row.get("page_no"), 1),
                str(row.get("heading_path")),
                assetId,
                str(row.get("ocr_text")),
                str(row.get("visual_summary")));
    }

    private static String normalizeModalityFilter(String raw) {
        if (raw == null || raw.isBlank()) return "ALL";
        return switch (raw.trim().toUpperCase(Locale.ROOT)) {
            case "TEXT", "IMAGE", "TABLE" -> raw.trim().toUpperCase(Locale.ROOT);
            default -> "ALL";
        };
    }

    private static String normalizeVisibility(String raw) {
        return switch (raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT)) {
            case "PUBLIC_TENANT", "TENANT_READ" -> "PUBLIC_TENANT";
            case "RESTRICTED" -> "RESTRICTED";
            default -> "PRIVATE";
        };
    }

    private static String normalizeAccessMode(String raw) {
        return switch (raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT)) {
            case "PUBLIC_TENANT" -> "PUBLIC_TENANT";
            case "RESTRICTED" -> "RESTRICTED";
            default -> "INHERIT";
        };
    }

    private static String normalizeSourceType(String raw) {
        return switch (raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT)) {
            case "QA_PAIR" -> "QA_PAIR";
            case "FILE" -> "FILE";
            case "IMAGE" -> "IMAGE";
            default -> "TEXT";
        };
    }

    private static String normalizeResourceType(String raw) {
        return switch (raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT)) {
            case "KB" -> "KB";
            case "FOLDER" -> "FOLDER";
            case "DOCUMENT" -> "DOCUMENT";
            default -> throw badRequest("不支持的资源类型: " + raw);
        };
    }

    private static String normalizePrincipalType(String raw) {
        return switch (raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT)) {
            case "TENANT_ALL", "ORG", "ORG_AND_SUB", "DEPT", "DEPT_AND_SUB", "ROLE", "USER" -> raw.trim().toUpperCase(Locale.ROOT);
            default -> throw badRequest("不支持的授权主体类型: " + raw);
        };
    }

    private static String normalizePermissionLevel(String raw) {
        return switch (raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT)) {
            case "MANAGER", "OWNER" -> "MANAGER";
            case "EDITOR" -> "EDITOR";
            default -> "READER";
        };
    }

    private String toJson(Object value) {
        try { return objectMapper.writeValueAsString(value); } catch (Exception ex) { return "[]"; }
    }

    private List<String> parseStringList(Object raw) {
        if (raw == null) return List.of();
        try {
            List<String> list = objectMapper.readValue(String.valueOf(raw), new TypeReference<>() {});
            return list == null ? List.of() : list;
        } catch (Exception ignored) { return List.of(); }
    }

    private static List<String> toStringList(Object raw) {
        if (raw instanceof List<?> list) {
            return list.stream().map(YaoguangWorkspaceService::str).filter(s -> !s.isEmpty()).distinct().toList();
        }
        return List.of();
    }

    private static String requireText(Map<String, Object> body, String key, String message) {
        String v = body == null ? "" : str(body.get(key));
        if (v.isEmpty()) throw badRequest(message);
        return v;
    }

    private static long nextLongId() {
        return Long.parseLong(SnowflakeIdGenerator.nextId());
    }

    private static CommonException badRequest(String msg) { return new CommonException(422, "YAOGUANG_VALIDATION_FAILED", msg); }
    private static CommonException forbidden(String msg) { return new CommonException(403, "KNOWLEDGE_FORBIDDEN", msg); }
    private static CommonException notFound(String msg) { return new CommonException(404, "KNOWLEDGE_RESOURCE_NOT_FOUND", msg); }

    private static long safeOrg(Long v) { return v == null ? 0L : v; }
    private static String str(Object v) { return v == null ? "" : String.valueOf(v).trim(); }
    private static String strOrDefault(Object v, String d) { String s = str(v); return s.isEmpty() ? d : s; }
    private static long toLong(Object v) { Long n = toLongNullable(v); return n == null ? 0L : n; }
    private static Long toLongNullable(Object v) {
        if (v instanceof Number n) return n.longValue();
        if (v != null && !String.valueOf(v).isBlank()) {
            try { return Long.parseLong(String.valueOf(v).trim()); } catch (NumberFormatException ignored) { return null; }
        }
        return null;
    }
    private static int toInt(Object v, int def) {
        Integer n = toIntNullable(v);
        return n == null ? def : n;
    }
    private static Integer toIntNullable(Object v) {
        if (v instanceof Number n) return n.intValue();
        if (v != null && !String.valueOf(v).isBlank()) {
            try { return Integer.parseInt(String.valueOf(v).trim()); } catch (NumberFormatException ignored) { return null; }
        }
        return null;
    }
    private static double toDouble(Object v, double def) {
        if (v instanceof Number n) return n.doubleValue();
        if (v != null && !String.valueOf(v).isBlank()) {
            try { return Double.parseDouble(String.valueOf(v).trim()); } catch (NumberFormatException ignored) { return def; }
        }
        return def;
    }
    private static String iso(Object v) {
        if (v instanceof Timestamp ts) return ts.toInstant().toString();
        if (v instanceof Instant ins) return ins.toString();
        return v == null ? "" : String.valueOf(v);
    }

    private record ResolvedEmbeddingModel(String embeddingSpaceId, int dimensions) {}

    private record KbScopeContext(
            long ownerTenantId,
            String kbScope,
            boolean crossTenantPublicRead,
            KbRow kb,
            AccessLevel kbLevel,
            List<FolderRow> allFolders,
            Map<Long, FolderRow> folderById,
            Map<Long, AccessLevel> folderLevelById,
            List<FolderRow> visibleFolders,
            Map<Long, List<AclEntry>> folderAclsById,
            Map<Long, List<AclEntry>> docAclsById
    ) {}

    private record DocMeta(long id, String title, String fileName, String sourceType, Long folderId, String folderName, String categoryName) {}

    private record KbRetrievalPlan(
            long ownerTenantId,
            long kbId,
            String kbName,
            String kbScope,
            String embeddingModel,
            String embeddingSpaceId,
            int dimensions,
            String egressPolicy,
            String chatModel,
            String visionModel,
            List<Long> readableDocIds,
            Map<Long, DocMeta> docMetaById
    ) {}

    private static final class ScoredHit {
        final long ownerTenantId;
        final long kbId;
        final String kbName;
        final String kbScope;
        final String egressPolicy;
        final String chatModel;
        final String visionModel;
        final long chunkId;
        final int chunkIndex;
        final long documentId;
        final long revisionId;
        final String title;
        final String fileName;
        final String sourceType;
        final String folderName;
        final String categoryName;
        final String sourceHash;
        final String excerpt;
        final String modality;
        final Integer pageNo;
        final String headingPath;
        final Long assetId;
        final String ocrText;
        final String visualSummary;
        double score;
        Double vectorScore;
        Double ftsScore;
        Double rerankScore;
        boolean keywordMatched;

        ScoredHit(
                long ownerTenantId, long kbId, String kbName, String kbScope,
                String egressPolicy, String chatModel, String visionModel,
                long chunkId, int chunkIndex, long documentId, long revisionId,
                String title, String fileName, String sourceType, String folderName, String categoryName,
                String sourceHash, String excerpt, String modality, Integer pageNo, String headingPath,
                Long assetId, String ocrText, String visualSummary) {
            this.ownerTenantId = ownerTenantId;
            this.kbId = kbId;
            this.kbName = kbName;
            this.kbScope = kbScope;
            this.egressPolicy = egressPolicy;
            this.chatModel = chatModel;
            this.visionModel = visionModel;
            this.chunkId = chunkId;
            this.chunkIndex = chunkIndex;
            this.documentId = documentId;
            this.revisionId = revisionId;
            this.title = title;
            this.fileName = fileName;
            this.sourceType = sourceType;
            this.folderName = folderName;
            this.categoryName = categoryName;
            this.sourceHash = sourceHash;
            this.excerpt = excerpt;
            this.modality = modality;
            this.pageNo = pageNo;
            this.headingPath = headingPath;
            this.assetId = assetId;
            this.ocrText = ocrText;
            this.visualSummary = visualSummary;
        }

        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ownerTenantId", String.valueOf(ownerTenantId));
            m.put("kbId", String.valueOf(kbId));
            m.put("kbName", kbName);
            m.put("kbScope", kbScope);
            m.put("officialPublic", WorkspaceTenantResolver.SCOPE_PLATFORM_PUBLIC.equals(kbScope));
            m.put("egressPolicy", egressPolicy);
            m.put("chatModel", chatModel);
            m.put("visionModel", visionModel);
            m.put("chunkId", String.valueOf(chunkId));
            m.put("chunkIndex", chunkIndex);
            m.put("documentId", String.valueOf(documentId));
            m.put("documentRevisionId", String.valueOf(revisionId));
            m.put("title", title);
            m.put("fileName", fileName);
            m.put("sourceType", sourceType);
            m.put("folderName", folderName);
            m.put("categoryName", categoryName);
            m.put("sourceHash", sourceHash);
            m.put("modality", modality);
            m.put("pageNo", pageNo);
            m.put("headingPath", headingPath);
            m.put("assetId", assetId == null ? null : String.valueOf(assetId));
            m.put("assetUrl", assetId == null ? null : buildAssetContentUrl(kbId, assetId));
            m.put("ocrText", ocrText);
            m.put("visualSummary", visualSummary);
            m.put("excerpt", excerpt);
            m.put("score", Math.round(score * 10000.0) / 10000.0);
            m.put("vectorScore", vectorScore == null ? null : Math.round(vectorScore * 10000.0) / 10000.0);
            m.put("ftsScore", ftsScore == null ? null : Math.round(ftsScore * 10000.0) / 10000.0);
            m.put("rerankScore", rerankScore == null ? null : Math.round(rerankScore * 10000.0) / 10000.0);
            m.put("keywordMatched", keywordMatched);
            return m;
        }
    }

    private static String sha256Hex(String input) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest((input == null ? "" : input).getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
