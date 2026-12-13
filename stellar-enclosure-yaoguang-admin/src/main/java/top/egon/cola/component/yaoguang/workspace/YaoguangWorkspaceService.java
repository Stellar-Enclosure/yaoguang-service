package top.egon.cola.component.yaoguang.workspace;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import top.egon.cola.component.common.core.exception.CommonException;
import top.egon.cola.component.common.id.snowflake.SnowflakeIdGenerator;
import top.egon.cola.component.yaoguang.admin.auth.tianquan.YaoguangTianquanActor;
import top.egon.cola.component.yaoguang.admin.auth.tianquan.YaoguangTianquanActorHolder;
import top.egon.cola.component.yaoguang.admin.auth.tianquan.YaoguangTianquanActorResolver;
import top.egon.cola.component.yaoguang.admin.config.GatewayPersistenceProperties;
import top.egon.cola.component.yaoguang.admin.knowledge.domain.bo.KnowledgeUploadReceiptBO;
import top.egon.cola.component.yaoguang.admin.knowledge.domain.dto.KnowledgeBaseCommandDTO;
import top.egon.cola.component.yaoguang.admin.knowledge.domain.dto.KnowledgeUploadCommandDTO;
import top.egon.cola.component.yaoguang.admin.knowledge.domain.enums.KnowledgeEgressPolicyEnum;
import top.egon.cola.component.yaoguang.admin.knowledge.domain.vo.KnowledgeBaseVO;
import top.egon.cola.component.yaoguang.admin.knowledge.service.KnowledgeModelClientService;
import top.egon.cola.component.yaoguang.admin.knowledge.service.KnowledgeService;
import top.egon.cola.component.yaoguang.admin.shared.domain.AdminActor;
import top.egon.cola.component.yaoguang.workspace.KnowledgeDataPermissionEvaluator.AccessLevel;
import top.egon.cola.component.yaoguang.workspace.KnowledgeDataPermissionEvaluator.AclEntry;
import top.egon.cola.component.yaoguang.workspace.KnowledgeDataPermissionEvaluator.DocScopeRow;
import top.egon.cola.component.yaoguang.workspace.KnowledgeDataPermissionEvaluator.FolderRow;
import top.egon.cola.component.yaoguang.workspace.KnowledgeDataPermissionEvaluator.KbRow;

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
import java.util.stream.Collectors;

/**
 * Full-featured enterprise knowledge workspace service providing:
 * - Hierarchical Knowledge Categories (tenant taxonomy tree)
 * - Hierarchical Folder Trees inside each Knowledge Base (materialized tree_path)
 * - Dual-mode Knowledge Entries: File Upload + Direct Online Text / Markdown / QA_PAIR authoring
 * - Chunk inspection, manual Wiki page creation, cross-KB job monitoring, and Yuheng model discovery
 * - Unified 3-layer Data Permissions (Tianquan RBAC3 DataScope + KB/Folder/Doc ACL + RESTRICTED isolation)
 * - Fixed enterprise RAG pipeline with SQL-pushed data-permission filtering into pgvector & keyword search
 */
@Slf4j
@Service("yaoguangWorkspaceService")
@RequiredArgsConstructor
public class YaoguangWorkspaceService {

    private static final int RRF_K = 60;

    private final DataSource dataSource;
    private final GatewayPersistenceProperties persistenceProperties;
    private final KnowledgeDataPermissionEvaluator evaluator;
    @Qualifier("knowledgeServiceImpl")
    private final KnowledgeService knowledgeService;
    @Qualifier("knowledgeModelClientServiceImpl")
    private final KnowledgeModelClientService modelClientService;
    private final YaoguangTianquanActorResolver actorResolver;
    private final ObjectMapper objectMapper = new ObjectMapper();

    private JdbcTemplate jdbc() {
        return new JdbcTemplate(dataSource);
    }

    private long tenantId() {
        return persistenceProperties != null && persistenceProperties.getTenantId() != null
                ? persistenceProperties.getTenantId()
                : 119667689788309504L;
    }

    public YaoguangTianquanActor currentActor(AdminActor fallbackAdmin) {
        YaoguangTianquanActor actor = YaoguangTianquanActorHolder.currentActor();
        if (actor != null) {
            return actor;
        }
        String sub = fallbackAdmin != null && fallbackAdmin.actorId() != null
                ? fallbackAdmin.actorId()
                : "system";
        return new YaoguangTianquanActor(tenantId(), "control", true, 1L, sub, Set.of("yaoguang"));
    }

    // ==================== 1. Data Scope & Principals & Models ====================

    public Map<String, Object> getMyDataScope(AdminActor adminActor) {
        YaoguangTianquanActor actor = currentActor(adminActor);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tenantId", actor.tenantId());
        out.put("tenantCode", actor.tenantCode());
        out.put("superAdmin", actor.superAdmin());
        out.put("userId", actor.userId());
        out.put("username", actor.username());
        out.put("realName", actor.realName());
        out.put("orgId", actor.orgId());
        out.put("deptId", actor.deptId());
        out.put("extraDeptIds", actor.extraDeptIds());
        out.put("roleCodes", actor.roleCodes());
        out.put("pageCodes", actor.pageCodes());
        out.put("actionCodes", actor.actionCodes());
        out.put("menuScopes", actor.menuScopes());
        out.put("actionScopes", actor.actionScopes());
        return out;
    }

    public Map<String, Object> getAclPrincipals() {
        return actorResolver.fetchAclPrincipals(YaoguangTianquanActorHolder.currentToken());
    }

    public List<Map<String, Object>> listAvailableModels() {
        return modelClientService.listPublishedModels();
    }

    // ==================== 2. Knowledge Bases (Data-Permission Scoped) ====================

    public List<Map<String, Object>> listKnowledgeBases(AdminActor adminActor, String search) {
        YaoguangTianquanActor actor = currentActor(adminActor);
        long tid = tenantId();
        JdbcTemplate jdbc = jdbc();
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, name, description, owner_actor_id, create_user_id, members::text AS members_json, "
                        + "egress_policy, chat_model, embedding_model, embedding_space_id, dimensions, revision, "
                        + "org_id, dept_id, visibility, create_time, update_time "
                        + "FROM yaoguang_knowledge_base WHERE tenant_id = ? AND deleted_at IS NULL "
                        + "ORDER BY create_time DESC, id DESC", tid);
        Map<Long, List<AclEntry>> kbAcls = loadAclsByResource(tid, "KB");
        Map<Long, Integer> docCounts = loadCountMap(
                "SELECT kb_id AS k, COUNT(*) AS c FROM yaoguang_knowledge_document WHERE tenant_id = ? AND deleted_at IS NULL GROUP BY kb_id", tid);
        Map<Long, Integer> chunkCounts = loadCountMap(
                "SELECT kb_id AS k, COUNT(*) AS c FROM yaoguang_knowledge_chunk WHERE tenant_id = ? AND deleted_at IS NULL GROUP BY kb_id", tid);
        Map<Long, Integer> folderCounts = loadCountMap(
                "SELECT kb_id AS k, COUNT(*) AS c FROM yaoguang_knowledge_folder WHERE tenant_id = ? AND deleted_at IS NULL GROUP BY kb_id", tid);

        String needle = search == null ? "" : search.trim().toLowerCase(Locale.ROOT);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            long kbId = toLong(r.get("id"));
            String name = str(r.get("name"));
            if (!needle.isEmpty() && !name.toLowerCase(Locale.ROOT).contains(needle)) continue;
            KbRow kbRow = toKbRow(r);
            AccessLevel level = evaluator.evaluateKb(actor, kbRow, kbAcls.getOrDefault(kbId, List.of()),
                    "yaoguang.page.knowledge", "yaoguang:kb:manage");
            if (!level.atLeast(AccessLevel.READER)) continue;

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", String.valueOf(kbId));
            item.put("name", name);
            item.put("description", str(r.get("description")));
            item.put("ownerActorId", str(r.get("owner_actor_id")));
            item.put("egressPolicy", str(r.get("egress_policy")));
            item.put("chatModel", str(r.get("chat_model")));
            item.put("embeddingModel", str(r.get("embedding_model")));
            item.put("embeddingSpaceId", str(r.get("embedding_space_id")));
            item.put("dimensions", r.get("dimensions"));
            item.put("revision", r.get("revision"));
            item.put("orgId", toLongNullable(r.get("org_id")));
            item.put("deptId", toLongNullable(r.get("dept_id")));
            item.put("visibility", strOrDefault(r.get("visibility"), "PRIVATE"));
            item.put("myRole", level == AccessLevel.MANAGER ? "OWNER" : level.name());
            item.put("effectiveRole", level.name());
            item.put("documentCount", docCounts.getOrDefault(kbId, 0));
            item.put("chunkCount", chunkCounts.getOrDefault(kbId, 0));
            item.put("folderCount", folderCounts.getOrDefault(kbId, 0));
            item.put("createdAt", iso(r.get("create_time")));
            item.put("updatedAt", iso(r.get("update_time")));
            out.add(item);
        }
        return out;
    }

    @Transactional
    public Map<String, Object> createKnowledgeBase(
            AdminActor adminActor,
            Map<String, Object> body,
            String idempotencyKey) {
        YaoguangTianquanActor actor = currentActor(adminActor);
        if (!actor.superAdmin() && !actor.hasAction("yaoguang:kb:create") && !actor.hasAction("yaoguang:kb:write")) {
            throw forbidden("当前账号无权新建知识库");
        }
        String rawEgress = strOrDefault(body.get("egressPolicy"), "LOCAL_ONLY").toUpperCase(Locale.ROOT);
        KnowledgeEgressPolicyEnum egressEnum = "CLOUD_ALLOWED".equals(rawEgress)
                ? KnowledgeEgressPolicyEnum.CLOUD_ALLOWED
                : KnowledgeEgressPolicyEnum.LOCAL_ONLY;
        KnowledgeBaseCommandDTO cmd = new KnowledgeBaseCommandDTO()
                .setName(requireText(body, "name", "知识库名称不能为空"))
                .setDescription(str(body.get("description")))
                .setEgressPolicy(egressEnum)
                .setChatModel(requireText(body, "chatModel", "请选择对话模型"))
                .setEmbeddingModel(requireText(body, "embeddingModel", "请选择嵌入模型"));
        String idem = (idempotencyKey == null || idempotencyKey.isBlank()) ? "kb-" + UUID.randomUUID() : idempotencyKey;
        KnowledgeBaseVO created = knowledgeService.createBase(adminActor, cmd, idem);
        long kbId = Long.parseLong(created.getId());

        Long orgId = toLongNullable(body.get("orgId"));
        if (orgId == null) orgId = actor.orgId();
        Long deptId = toLongNullable(body.get("deptId"));
        if (deptId == null) deptId = actor.deptId();
        String visibility = normalizeVisibility(strOrDefault(body.get("visibility"), "PRIVATE"));

        jdbc().update(
                "UPDATE yaoguang_knowledge_base SET org_id = ?, dept_id = ?, visibility = ?, update_time = ? "
                        + "WHERE tenant_id = ? AND id = ? AND deleted_at IS NULL",
                orgId, deptId, visibility, Timestamp.from(Instant.now()), tenantId(), kbId);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", created.getId());
        out.put("name", created.getName());
        out.put("description", created.getDescription());
        out.put("egressPolicy", created.getEgressPolicy());
        out.put("chatModel", created.getChatModel());
        out.put("embeddingModel", created.getEmbeddingModel());
        out.put("embeddingSpaceId", created.getEmbeddingSpaceId());
        out.put("dimensions", created.getDimensions());
        out.put("revision", created.getRevision());
        out.put("orgId", orgId);
        out.put("deptId", deptId);
        out.put("visibility", visibility);
        out.put("myRole", "OWNER");
        return out;
    }

    // ==================== 3. Hierarchical Knowledge Categories ====================

    public List<Map<String, Object>> listCategories(AdminActor adminActor) {
        YaoguangTianquanActor actor = currentActor(adminActor);
        long tid = tenantId();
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
    }

    @Transactional
    public Map<String, Object> createCategory(AdminActor adminActor, Map<String, Object> body) {
        YaoguangTianquanActor actor = currentActor(adminActor);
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
        long tid = tenantId();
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
                parentId, treePath, code, name, str(body.get("description")), sortOrder, orgId, deptId);
        return Map.of("id", String.valueOf(id), "code", code, "name", name, "treePath", treePath);
    }

    @Transactional
    public Map<String, Object> updateCategory(AdminActor adminActor, long categoryId, Map<String, Object> body) {
        YaoguangTianquanActor actor = currentActor(adminActor);
        long tid = tenantId();
        Map<String, Object> row = requireOne(
                "SELECT id, parent_id, tree_path, code, name, description, sort_order, status, org_id, dept_id, create_user_id "
                        + "FROM yaoguang_knowledge_category WHERE tenant_id = ? AND id = ? AND deleted_at IS NULL", tid, categoryId, "知识分类不存在");
        if (!evaluator.canWriteCategory(actor, toLongNullable(row.get("org_id")), toLongNullable(row.get("dept_id")), str(row.get("create_user_id")))) {
            throw forbidden("当前账号无权修改该知识分类");
        }
        String name = body.containsKey("name") ? requireText(body, "name", "分类名称不能为空") : str(row.get("name"));
        String desc = body.containsKey("description") ? str(body.get("description")) : str(row.get("description"));
        int sortOrder = body.containsKey("sortOrder") ? toInt(body.get("sortOrder"), 0) : toInt(row.get("sort_order"), 0);
        String status = body.containsKey("status") ? ("DISABLED".equalsIgnoreCase(str(body.get("status"))) ? "DISABLED" : "ACTIVE") : str(row.get("status"));
        jdbc().update(
                "UPDATE yaoguang_knowledge_category SET name = ?, description = ?, sort_order = ?, status = ?, update_user_id = ?, update_time = ?, version = version + 1 "
                        + "WHERE tenant_id = ? AND id = ? AND deleted_at IS NULL",
                name, desc, sortOrder, status, actor.username(), Timestamp.from(Instant.now()), tid, categoryId);
        return Map.of("id", String.valueOf(categoryId), "name", name, "status", status);
    }

    @Transactional
    public void deleteCategory(AdminActor adminActor, long categoryId) {
        YaoguangTianquanActor actor = currentActor(adminActor);
        long tid = tenantId();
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
    }

    // ==================== 4. Hierarchical Folder Trees Inside Knowledge Base ====================

    public List<Map<String, Object>> listFolders(AdminActor adminActor, long kbId) {
        YaoguangTianquanActor actor = currentActor(adminActor);
        long tid = tenantId();
        KbScopeContext ctx = loadKbScopeContext(tid, kbId, actor);
        if (!ctx.kbLevel.atLeast(AccessLevel.READER) && ctx.visibleFolders.isEmpty()) {
            throw forbidden("无权访问该知识库目录");
        }

        Map<Long, Integer> readableDocCounts = new HashMap<>();
        for (DocScopeRow doc : loadKbDocScopeRows(tid, kbId)) {
            if (doc.folderId() == null) continue;
            AccessLevel dl = evaluator.evaluateDocument(actor, ctx.kb, ctx.kbLevel, doc, ctx.folderById, ctx.folderAclsById,
                    ctx.docAclsById.getOrDefault(doc.id(), List.of()));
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
    }

    @Transactional
    public Map<String, Object> createFolder(AdminActor adminActor, long kbId, Map<String, Object> body) {
        YaoguangTianquanActor actor = currentActor(adminActor);
        long tid = tenantId();
        KbScopeContext ctx = loadKbScopeContext(tid, kbId, actor);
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
        Timestamp now = Timestamp.from(Instant.now());
        jdbc().update(
                "INSERT INTO yaoguang_knowledge_folder (id, tenant_id, create_user_id, create_time, update_user_id, update_time, version, "
                        + "kb_id, parent_id, tree_path, name, sort_order, access_mode, org_id, dept_id) "
                        + "VALUES (?, ?, ?, ?, ?, ?, 0, ?, ?, ?, ?, ?, ?, ?, ?)",
                id, tid, actor.username(), now, actor.username(), now,
                kbId, parentId, treePath, name, sortOrder, accessMode, orgId, deptId);
        return Map.of("id", String.valueOf(id), "kbId", String.valueOf(kbId), "name", name, "treePath", treePath, "accessMode", accessMode);
    }

    @Transactional
    public Map<String, Object> updateFolder(AdminActor adminActor, long kbId, long folderId, Map<String, Object> body) {
        YaoguangTianquanActor actor = currentActor(adminActor);
        long tid = tenantId();
        KbScopeContext ctx = loadKbScopeContext(tid, kbId, actor);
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

        Timestamp now = Timestamp.from(Instant.now());
        jdbc().update(
                "UPDATE yaoguang_knowledge_folder SET name = ?, parent_id = ?, tree_path = ?, sort_order = ?, access_mode = ?, "
                        + "update_user_id = ?, update_time = ?, version = version + 1 "
                        + "WHERE tenant_id = ? AND kb_id = ? AND id = ? AND deleted_at IS NULL",
                name, newParentId, newPath, sortOrder, accessMode, actor.username(), now, tid, kbId, folderId);

        if (!newPath.equals(oldPath)) {
            for (FolderRow child : ctx.allFolders) {
                if (child.id() != folderId && child.treePath().startsWith(oldPath)) {
                    String updatedChildPath = newPath + child.treePath().substring(oldPath.length());
                    jdbc().update(
                            "UPDATE yaoguang_knowledge_folder SET tree_path = ?, update_user_id = ?, update_time = ?, version = version + 1 "
                                    + "WHERE tenant_id = ? AND kb_id = ? AND id = ? AND deleted_at IS NULL",
                            updatedChildPath, actor.username(), now, tid, kbId, child.id());
                }
            }
        }
        return Map.of("id", String.valueOf(folderId), "name", name, "treePath", newPath, "accessMode", accessMode);
    }

    @Transactional
    public void deleteFolder(AdminActor adminActor, long kbId, long folderId) {
        YaoguangTianquanActor actor = currentActor(adminActor);
        long tid = tenantId();
        KbScopeContext ctx = loadKbScopeContext(tid, kbId, actor);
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
        Timestamp now = Timestamp.from(Instant.now());
        // Move docs in this folder up to its parent folder cleanly so knowledge is never lost
        jdbc().update(
                "UPDATE yaoguang_knowledge_document SET folder_id = ?, update_user_id = ?, update_time = ? "
                        + "WHERE tenant_id = ? AND kb_id = ? AND folder_id = ? AND deleted_at IS NULL",
                existing.parentId(), actor.username(), now, tid, kbId, folderId);
        jdbc().update(
                "UPDATE yaoguang_knowledge_folder SET deleted_at = ?, update_user_id = ?, update_time = ?, version = version + 1 "
                        + "WHERE tenant_id = ? AND kb_id = ? AND id = ? AND deleted_at IS NULL",
                now, actor.username(), now, tid, kbId, folderId);
    }

    // ==================== 5. Dual-Mode Documents (File Upload + Online Text / QA_PAIR + Chunks) ====================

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
        long tid = tenantId();
        KbScopeContext ctx = loadKbScopeContext(tid, kbId, actor);

        Set<Long> allowedFolderIds = null;
        if (folderId != null) {
            FolderRow targetFolder = ctx.folderById.get(folderId);
            if (targetFolder == null || !ctx.folderLevelById.getOrDefault(folderId, AccessLevel.NONE).atLeast(AccessLevel.READER)) {
                return Map.of("items", List.of(), "page", page, "size", size, "total", 0);
            }
            allowedFolderIds = new LinkedHashSet<>();
            allowedFolderIds.add(folderId);
            if (includeSubfolders) {
                for (FolderRow f : ctx.allFolders) {
                    if (f.treePath().startsWith(targetFolder.treePath())
                            && ctx.folderLevelById.getOrDefault(f.id(), AccessLevel.NONE).atLeast(AccessLevel.READER)) {
                        allowedFolderIds.add(f.id());
                    }
                }
            }
        }

        Map<Long, String> categoryNames = loadCategoryNameMap(tid);
        Map<Long, Integer> chunkCountByRev = loadCountMap(
                "SELECT revision_id AS k, COUNT(*) AS c FROM yaoguang_knowledge_chunk WHERE tenant_id = ? AND kb_id = ? AND deleted_at IS NULL GROUP BY revision_id",
                tid, kbId);
        List<Map<String, Object>> rows = jdbc().queryForList(
                "SELECT d.id, d.kb_id, d.file_name, d.title, d.source_type, d.folder_id, d.category_id, "
                        + "d.tags::text AS tags_json, d.rag_enabled, d.access_mode, d.org_id, d.dept_id, "
                        + "d.active_revision_id, d.latest_job_id, d.revision, d.create_user_id, d.create_time, d.update_time, "
                        + "r.status AS rev_status, j.status AS job_status "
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
            AccessLevel level = evaluator.evaluateDocument(actor, ctx.kb, ctx.kbLevel, docScope, ctx.folderById, ctx.folderAclsById,
                    ctx.docAclsById.getOrDefault(docId, List.of()));
            if (!level.atLeast(AccessLevel.READER)) continue;

            Long activeRevId = toLongNullable(r.get("active_revision_id"));
            String derivedStatus = deriveDocStatus(activeRevId, str(r.get("job_status")));
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", String.valueOf(docId));
            item.put("kbId", String.valueOf(kbId));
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
            item.put("activeRevisionId", activeRevId == null ? null : String.valueOf(activeRevId));
            item.put("latestJobId", r.get("latest_job_id") == null ? null : String.valueOf(toLong(r.get("latest_job_id"))));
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
        int safeSize = Math.max(1, Math.min(100, size));
        int from = Math.min((safePage - 1) * safeSize, matched.size());
        int to = Math.min(from + safeSize, matched.size());
        return Map.of("items", matched.subList(from, to), "page", safePage, "size", safeSize, "total", matched.size());
    }

    @Transactional
    public Map<String, Object> createTextDocument(
            AdminActor adminActor,
            long kbId,
            Map<String, Object> body,
            String idempotencyKey) {
        YaoguangTianquanActor actor = currentActor(adminActor);
        long tid = tenantId();
        KbScopeContext ctx = loadKbScopeContext(tid, kbId, actor);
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

        String safeFileName = sanitizeFileName(title) + ".md";
        KnowledgeUploadCommandDTO uploadCmd = new KnowledgeUploadCommandDTO()
                .setFileName(safeFileName)
                .setMediaType("text/markdown")
                .setContent(markdown.getBytes(StandardCharsets.UTF_8));
        String idem = (idempotencyKey == null || idempotencyKey.isBlank()) ? "txt-" + UUID.randomUUID() : idempotencyKey;
        KnowledgeUploadReceiptBO receipt = knowledgeService.uploadDocument(adminActor, String.valueOf(kbId), uploadCmd, idem);

        long docId = Long.parseLong(receipt.getDocumentId());
        Long categoryId = toLongNullable(body.get("categoryId"));
        List<String> tags = toStringList(body.get("tags"));
        boolean ragEnabled = !Boolean.FALSE.equals(body.get("ragEnabled"));
        String accessMode = normalizeAccessMode(strOrDefault(body.get("accessMode"), "INHERIT"));
        Long orgId = toLongNullable(body.get("orgId"));
        if (orgId == null) orgId = actor.orgId();
        Long deptId = toLongNullable(body.get("deptId"));
        if (deptId == null) deptId = actor.deptId();

        jdbc().update(
                "UPDATE yaoguang_knowledge_document SET title = ?, source_type = ?, folder_id = ?, category_id = ?, "
                        + "tags = CAST(? AS jsonb), rag_enabled = ?, access_mode = ?, org_id = ?, dept_id = ?, update_time = ? "
                        + "WHERE tenant_id = ? AND kb_id = ? AND id = ? AND deleted_at IS NULL",
                title, sourceType, folderId, categoryId, toJson(tags), ragEnabled, accessMode, orgId, deptId,
                Timestamp.from(Instant.now()), tid, kbId, docId);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("documentId", receipt.getDocumentId());
        out.put("revisionId", receipt.getRevisionId());
        out.put("jobId", receipt.getJobId());
        out.put("status", receipt.getStatus());
        out.put("title", title);
        out.put("sourceType", sourceType);
        return out;
    }

    @Transactional
    public Map<String, Object> updateTextDocument(
            AdminActor adminActor,
            long kbId,
            long docId,
            Map<String, Object> body,
            String idempotencyKey) {
        YaoguangTianquanActor actor = currentActor(adminActor);
        long tid = tenantId();
        KbScopeContext ctx = loadKbScopeContext(tid, kbId, actor);
        DocScopeRow docScope = loadSingleDocScope(tid, kbId, docId);
        AccessLevel docLevel = evaluator.evaluateDocument(actor, ctx.kb, ctx.kbLevel, docScope, ctx.folderById, ctx.folderAclsById,
                ctx.docAclsById.getOrDefault(docId, List.of()));
        if (!docLevel.atLeast(AccessLevel.EDITOR)) {
            throw forbidden("当前账号无权编辑该知识条目");
        }

        Map<String, Object> docRow = requireOne(
                "SELECT id, title, source_type, folder_id, category_id, tags::text AS tags_json, rag_enabled, access_mode, revision "
                        + "FROM yaoguang_knowledge_document WHERE tenant_id = ? AND kb_id = ? AND id = ? AND deleted_at IS NULL",
                tid, kbId, docId, "知识条目不存在");
        String sourceType = body.containsKey("sourceType") ? normalizeSourceType(str(body.get("sourceType"))) : strOrDefault(docRow.get("source_type"), "TEXT");
        String title = body.containsKey("title") ? requireText(body, "title", "知识标题不能为空") : str(docRow.get("title"));
        Long folderId = body.containsKey("folderId") ? toLongNullable(body.get("folderId")) : toLongNullable(docRow.get("folder_id"));
        Long categoryId = body.containsKey("categoryId") ? toLongNullable(body.get("categoryId")) : toLongNullable(docRow.get("category_id"));
        List<String> tags = body.containsKey("tags") ? toStringList(body.get("tags")) : parseStringList(docRow.get("tags_json"));
        boolean ragEnabled = body.containsKey("ragEnabled") ? !Boolean.FALSE.equals(body.get("ragEnabled")) : !Boolean.FALSE.equals(docRow.get("rag_enabled"));
        String accessMode = body.containsKey("accessMode") ? normalizeAccessMode(str(body.get("accessMode"))) : strOrDefault(docRow.get("access_mode"), "INHERIT");

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("documentId", String.valueOf(docId));

        if (body.containsKey("content") || body.containsKey("question") || body.containsKey("answer")) {
            String markdown = buildTextContent(sourceType, title, body);
            if (!markdown.isBlank()) {
                long currentRevision = toLong(docRow.get("revision"));
                KnowledgeUploadCommandDTO uploadCmd = new KnowledgeUploadCommandDTO()
                        .setFileName(sanitizeFileName(title) + ".md")
                        .setMediaType("text/markdown")
                        .setContent(markdown.getBytes(StandardCharsets.UTF_8))
                        .setDocumentId(String.valueOf(docId))
                        .setExpectedRevision(currentRevision);
                String idem = (idempotencyKey == null || idempotencyKey.isBlank()) ? "txtedit-" + UUID.randomUUID() : idempotencyKey;
                KnowledgeUploadReceiptBO receipt = knowledgeService.uploadDocument(adminActor, String.valueOf(kbId), uploadCmd, idem);
                out.put("revisionId", receipt.getRevisionId());
                out.put("jobId", receipt.getJobId());
                out.put("status", receipt.getStatus());
            }
        }

        jdbc().update(
                "UPDATE yaoguang_knowledge_document SET title = ?, source_type = ?, folder_id = ?, category_id = ?, "
                        + "tags = CAST(? AS jsonb), rag_enabled = ?, access_mode = ?, update_user_id = ?, update_time = ? "
                        + "WHERE tenant_id = ? AND kb_id = ? AND id = ? AND deleted_at IS NULL",
                title, sourceType, folderId, categoryId, toJson(tags), ragEnabled, accessMode,
                actor.username(), Timestamp.from(Instant.now()), tid, kbId, docId);
        out.put("title", title);
        out.put("ragEnabled", ragEnabled);
        return out;
    }

    @Transactional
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
        YaoguangTianquanActor actor = currentActor(adminActor);
        long tid = tenantId();
        KbScopeContext ctx = loadKbScopeContext(tid, kbId, actor);
        AccessLevel writeLevel = folderId != null
                ? ctx.folderLevelById.getOrDefault(folderId, AccessLevel.NONE)
                : ctx.kbLevel;
        if (!writeLevel.atLeast(AccessLevel.EDITOR)) {
            throw forbidden("当前账号无权在此目录上传知识文件");
        }

        KnowledgeUploadCommandDTO cmd = new KnowledgeUploadCommandDTO()
                .setFileName(file.getOriginalFilename())
                .setMediaType(file.getContentType())
                .setContent(file.getBytes())
                .setDocumentId(documentId != null && !documentId.isBlank() ? documentId : null)
                .setExpectedRevision(expectedRevision);
        String idem = (idempotencyKey == null || idempotencyKey.isBlank()) ? "upload-" + UUID.randomUUID() : idempotencyKey;
        KnowledgeUploadReceiptBO receipt = knowledgeService.uploadDocument(adminActor, String.valueOf(kbId), cmd, idem);

        long docId = Long.parseLong(receipt.getDocumentId());
        String resolvedTitle = (title != null && !title.isBlank()) ? title.trim() : str(file.getOriginalFilename());
        Long orgId = actor.orgId();
        Long deptId = actor.deptId();
        jdbc().update(
                "UPDATE yaoguang_knowledge_document SET title = ?, source_type = 'FILE', folder_id = ?, category_id = ?, "
                        + "tags = CAST(? AS jsonb), rag_enabled = ?, access_mode = ?, org_id = COALESCE(org_id, ?), dept_id = COALESCE(dept_id, ?), update_time = ? "
                        + "WHERE tenant_id = ? AND kb_id = ? AND id = ? AND deleted_at IS NULL",
                resolvedTitle, folderId, categoryId, toJson(tags == null ? List.of() : tags), ragEnabled,
                normalizeAccessMode(accessMode), orgId, deptId, Timestamp.from(Instant.now()), tid, kbId, docId);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("documentId", receipt.getDocumentId());
        out.put("revisionId", receipt.getRevisionId());
        out.put("jobId", receipt.getJobId());
        out.put("status", receipt.getStatus());
        out.put("title", resolvedTitle);
        return out;
    }

    public Map<String, Object> getDocumentDetail(AdminActor adminActor, long kbId, long docId) {
        YaoguangTianquanActor actor = currentActor(adminActor);
        long tid = tenantId();
        KbScopeContext ctx = loadKbScopeContext(tid, kbId, actor);
        DocScopeRow docScope = loadSingleDocScope(tid, kbId, docId);
        AccessLevel level = evaluator.evaluateDocument(actor, ctx.kb, ctx.kbLevel, docScope, ctx.folderById, ctx.folderAclsById,
                ctx.docAclsById.getOrDefault(docId, List.of()));
        if (!level.atLeast(AccessLevel.READER)) {
            throw forbidden("当前账号无权查看该知识条目");
        }
        Map<String, Object> r = requireOne(
                "SELECT d.id, d.kb_id, d.file_name, d.title, d.source_type, d.folder_id, d.category_id, "
                        + "d.tags::text AS tags_json, d.rag_enabled, d.access_mode, d.org_id, d.dept_id, "
                        + "d.active_revision_id, d.latest_job_id, d.revision, d.create_user_id, d.create_time, d.update_time "
                        + "FROM yaoguang_knowledge_document d WHERE d.tenant_id = ? AND d.kb_id = ? AND d.id = ? AND d.deleted_at IS NULL",
                tid, kbId, docId, "知识条目不存在");

        // Load latest revision text (prefer active revision, fallback to latest staging revision so user can edit immediately)
        List<Map<String, Object>> revRows = jdbc().queryForList(
                "SELECT id, status, media_type, byte_count, content_hash, extracted_text, raw_bytes, chunk_count, create_time "
                        + "FROM yaoguang_knowledge_revision WHERE tenant_id = ? AND kb_id = ? AND document_id = ? AND deleted_at IS NULL "
                        + "ORDER BY id DESC LIMIT 1", tid, kbId, docId);
        String contentText = "";
        String revStatus = "PROCESSING";
        Long revId = null;
        int chunkCount = 0;
        if (!revRows.isEmpty()) {
            Map<String, Object> rev = revRows.getFirst();
            revId = toLong(rev.get("id"));
            revStatus = str(rev.get("status"));
            chunkCount = toInt(rev.get("chunk_count"), 0);
            String extracted = str(rev.get("extracted_text"));
            if (!extracted.isEmpty()) {
                contentText = extracted;
            } else if (rev.get("raw_bytes") instanceof byte[] raw && str(rev.get("media_type")).startsWith("text/")) {
                contentText = new String(raw, StandardCharsets.UTF_8);
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", String.valueOf(docId));
        out.put("kbId", String.valueOf(kbId));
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
        out.put("revision", toLong(r.get("revision")));
        out.put("latestRevisionId", revId == null ? null : String.valueOf(revId));
        out.put("revisionStatus", revStatus);
        out.put("chunkCount", chunkCount);
        out.put("content", contentText);
        out.put("effectiveRole", level.name());
        out.put("createdAt", iso(r.get("create_time")));
        out.put("updatedAt", iso(r.get("update_time")));
        return out;
    }

    public Map<String, Object> listDocumentChunks(AdminActor adminActor, long kbId, long docId, int page, int size) {
        YaoguangTianquanActor actor = currentActor(adminActor);
        long tid = tenantId();
        KbScopeContext ctx = loadKbScopeContext(tid, kbId, actor);
        DocScopeRow docScope = loadSingleDocScope(tid, kbId, docId);
        AccessLevel level = evaluator.evaluateDocument(actor, ctx.kb, ctx.kbLevel, docScope, ctx.folderById, ctx.folderAclsById,
                ctx.docAclsById.getOrDefault(docId, List.of()));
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
        int safeSize = Math.max(1, Math.min(100, size));
        Integer total = jdbc().queryForObject(
                "SELECT COUNT(*) FROM yaoguang_knowledge_chunk WHERE tenant_id = ? AND kb_id = ? AND revision_id = ? AND deleted_at IS NULL",
                Integer.class, tid, kbId, activeRevId);
        List<Map<String, Object>> rows = jdbc().queryForList(
                "SELECT id, chunk_index, content, content_hash, embedding_space_id, dimensions, create_time "
                        + "FROM yaoguang_knowledge_chunk WHERE tenant_id = ? AND kb_id = ? AND revision_id = ? AND deleted_at IS NULL "
                        + "ORDER BY chunk_index ASC, id ASC LIMIT ? OFFSET ?",
                tid, kbId, activeRevId, safeSize, (safePage - 1) * safeSize);
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            String content = str(r.get("content"));
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", String.valueOf(toLong(r.get("id"))));
            item.put("chunkIndex", toInt(r.get("chunk_index"), 0));
            item.put("content", content);
            item.put("charCount", content.length());
            item.put("contentHash", str(r.get("content_hash")));
            item.put("embeddingSpaceId", str(r.get("embedding_space_id")));
            item.put("dimensions", toInt(r.get("dimensions"), 0));
            item.put("createdAt", iso(r.get("create_time")));
            items.add(item);
        }
        return Map.of("items", items, "page", safePage, "size", safeSize, "total", total == null ? 0 : total);
    }

    // ==================== 6. Three-Level Data Permission ACL Management ====================

    public Map<String, Object> getAcl(AdminActor adminActor, long kbId, String resourceType, long resourceId) {
        YaoguangTianquanActor actor = currentActor(adminActor);
        long tid = tenantId();
        String rt = normalizeResourceType(resourceType);
        KbScopeContext ctx = loadKbScopeContext(tid, kbId, actor);
        AccessLevel level = resolveResourceLevel(actor, ctx, rt, resourceId);
        if (!level.atLeast(AccessLevel.READER)) {
            throw forbidden("无权查看该资源的数据权限配置");
        }
        String accessMode = resolveCurrentAccessMode(tid, kbId, rt, resourceId);
        List<Map<String, Object>> entries = new ArrayList<>();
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
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("kbId", String.valueOf(kbId));
        out.put("resourceType", rt);
        out.put("resourceId", String.valueOf(resourceId));
        out.put("accessMode", accessMode);
        out.put("canManage", level.atLeast(AccessLevel.MANAGER));
        out.put("entries", entries);
        return out;
    }

    @Transactional
    @SuppressWarnings("unchecked")
    public Map<String, Object> replaceAcl(AdminActor adminActor, long kbId, Map<String, Object> body) {
        YaoguangTianquanActor actor = currentActor(adminActor);
        long tid = tenantId();
        String rt = normalizeResourceType(requireText(body, "resourceType", "缺少 resourceType"));
        long resourceId = toLong(body.get("resourceId"));
        if (resourceId <= 0) throw badRequest("缺少有效的 resourceId");

        KbScopeContext ctx = loadKbScopeContext(tid, kbId, actor);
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
                String mode = normalizeAccessMode(str(body.get("accessMode")));
                jdbc().update(
                        "UPDATE yaoguang_knowledge_folder SET access_mode = ?, update_user_id = ?, update_time = ?, version = version + 1 "
                                + "WHERE tenant_id = ? AND kb_id = ? AND id = ? AND deleted_at IS NULL",
                        mode, actor.username(), now, tid, kbId, resourceId);
            } else {
                String mode = normalizeAccessMode(str(body.get("accessMode")));
                jdbc().update(
                        "UPDATE yaoguang_knowledge_document SET access_mode = ?, update_user_id = ?, update_time = ? "
                                + "WHERE tenant_id = ? AND kb_id = ? AND id = ? AND deleted_at IS NULL",
                        mode, actor.username(), now, tid, kbId, resourceId);
            }
        }

        // Soft-delete existing ACL bindings for this resource and insert the authoritative new set
        jdbc().update(
                "UPDATE yaoguang_knowledge_acl SET deleted_at = ?, update_user_id = ?, update_time = ?, version = version + 1 "
                        + "WHERE tenant_id = ? AND kb_id = ? AND resource_type = ? AND resource_id = ? AND deleted_at IS NULL",
                now, actor.username(), now, tid, kbId, rt, resourceId);

        if (body.get("entries") instanceof List<?> rawList) {
            Set<String> dedup = new LinkedHashSet<>();
            for (Object item : rawList) {
                if (!(item instanceof Map<?, ?> m)) continue;
                Map<String, Object> em = (Map<String, Object>) m;
                String pType = normalizePrincipalType(str(em.get("principalType")));
                String pId = "TENANT_ALL".equals(pType) ? "ALL" : str(em.get("principalId"));
                if (pId.isEmpty()) continue;
                String pName = str(em.get("principalName"));
                String pLevel = normalizePermissionLevel(strOrDefault(em.get("permissionLevel"), "READER"));
                String key = pType + ":" + pId;
                if (!dedup.add(key)) continue;
                long aclId = nextLongId();
                jdbc().update(
                        "INSERT INTO yaoguang_knowledge_acl (id, tenant_id, create_user_id, create_time, update_user_id, update_time, version, "
                                + "kb_id, resource_type, resource_id, principal_type, principal_id, principal_name, permission_level) "
                                + "VALUES (?, ?, ?, ?, ?, ?, 0, ?, ?, ?, ?, ?, ?, ?)",
                        aclId, tid, actor.username(), now, actor.username(), now,
                        kbId, rt, resourceId, pType, pId, pName, pLevel);
            }
        }
        return getAcl(adminActor, kbId, rt, resourceId);
    }

    // ==================== 7. Permission-Scoped Retrieval Lab & Fixed Enterprise RAG ====================

    public Map<String, Object> retrieve(AdminActor adminActor, Map<String, Object> body) {
        YaoguangTianquanActor actor = currentActor(adminActor);
        long tid = tenantId();
        String query = requireText(body, "query", "请输入检索内容");
        String searchMode = strOrDefault(body.get("searchMode"), "HYBRID").toUpperCase(Locale.ROOT);
        int topK = Math.max(1, Math.min(20, toInt(body.get("topK"), 8)));
        double minScore = toDouble(body.get("minScore"), 0.0);
        Long folderId = toLongNullable(body.get("folderId"));
        boolean includeSubfolders = !Boolean.FALSE.equals(body.get("includeSubfolders"));
        Long categoryId = toLongNullable(body.get("categoryId"));

        List<Long> requestedKbIds = parseKbIds(body);
        if (requestedKbIds.isEmpty()) {
            throw badRequest("请至少选择一个知识库");
        }

        // Step 1: Compile exact authorized & RAG-enabled document IDs per KB BEFORE hitting pgvector
        Map<Long, KbRetrievalPlan> plans = new LinkedHashMap<>();
        int totalAuthorizedDocs = 0;
        for (Long kbId : requestedKbIds) {
            KbScopeContext ctx = loadKbScopeContext(tid, kbId, actor);
            Set<Long> folderFilter = null;
            if (folderId != null && requestedKbIds.size() == 1) {
                FolderRow targetFolder = ctx.folderById.get(folderId);
                if (targetFolder == null || !ctx.folderLevelById.getOrDefault(folderId, AccessLevel.NONE).atLeast(AccessLevel.READER)) {
                    continue;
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
                if (categoryId != null && !Objects.equals(dcId, categoryId)) continue;
                DocScopeRow ds = new DocScopeRow(docId, kbId, dfId, dcId,
                        strOrDefault(dr.get("access_mode"), "INHERIT"),
                        toLongNullable(dr.get("org_id")), toLongNullable(dr.get("dept_id")), str(dr.get("create_user_id")));
                AccessLevel lvl = evaluator.evaluateDocument(actor, ctx.kb, ctx.kbLevel, ds, ctx.folderById, ctx.folderAclsById,
                        ctx.docAclsById.getOrDefault(docId, List.of()));
                if (lvl.atLeast(AccessLevel.READER)) {
                    readableDocIds.add(docId);
                    String title = str(dr.get("title"));
                    if (title.isEmpty()) title = str(dr.get("file_name"));
                    String fName = dfId != null && ctx.folderById.containsKey(dfId) ? ctx.folderById.get(dfId).name() : "根目录";
                    docMetaById.put(docId, new DocMeta(docId, title, str(dr.get("file_name")), strOrDefault(dr.get("source_type"), "FILE"), dfId, fName, dcId));
                }
            }
            if (!readableDocIds.isEmpty()) {
                Map<String, Object> kbMeta = requireOne(
                        "SELECT name, embedding_space_id, dimensions, egress_policy, chat_model FROM yaoguang_knowledge_base WHERE tenant_id = ? AND id = ? AND deleted_at IS NULL",
                        tid, kbId, "知识库不存在");
                plans.put(kbId, new KbRetrievalPlan(kbId, str(kbMeta.get("name")), str(kbMeta.get("embedding_space_id")),
                        toInt(kbMeta.get("dimensions"), 0), str(kbMeta.get("egress_policy")), str(kbMeta.get("chat_model")),
                        readableDocIds, docMetaById));
                totalAuthorizedDocs += readableDocIds.size();
            }
        }

        if (plans.isEmpty()) {
            return Map.of("hits", List.of(), "searchMode", searchMode, "authorizedDocCount", 0, "embeddingMs", 0L, "searchMs", 0L);
        }

        Map<Long, String> categoryNames = loadCategoryNameMap(tid);
        long embedStart = System.currentTimeMillis();
        Map<Long, float[]> queryVectors = new HashMap<>();
        if ("VECTOR".equals(searchMode) || "HYBRID".equals(searchMode)) {
            for (KbRetrievalPlan plan : plans.values()) {
                if (plan.dimensions() > 0) {
                    List<float[]> vecs = modelClientService.embed(String.valueOf(plan.kbId()), List.of(query), plan.dimensions());
                    if (!vecs.isEmpty()) {
                        queryVectors.put(plan.kbId(), vecs.getFirst());
                    }
                }
            }
        }
        long embeddingMs = System.currentTimeMillis() - embedStart;

        long searchStart = System.currentTimeMillis();
        Map<Long, ScoredHit> fused = new LinkedHashMap<>();
        int candidateLimit = Math.min(50, topK * 4);
        String likePattern = "%" + escapeLike(query) + "%";

        for (KbRetrievalPlan plan : plans.values()) {
            String inClause = plan.readableDocIds().stream().map(String::valueOf).collect(Collectors.joining(","));

            if (("VECTOR".equals(searchMode) || "HYBRID".equals(searchMode)) && queryVectors.containsKey(plan.kbId())) {
                String vectorLiteral = toPgVectorLiteral(queryVectors.get(plan.kbId()));
                List<Map<String, Object>> vRows = jdbc().queryForList(
                        "SELECT c.id AS chunk_id, r.document_id, r.id AS rev_id, r.content_hash, left(c.content, 1000) AS excerpt, "
                                + "1 - cosine_distance(c.embedding, CAST(? AS vector)) AS score "
                                + "FROM yaoguang_knowledge_chunk c "
                                + "JOIN yaoguang_knowledge_revision r ON r.id = c.revision_id AND r.kb_id = c.kb_id AND r.tenant_id = c.tenant_id AND r.deleted_at IS NULL "
                                + "JOIN yaoguang_knowledge_document d ON d.id = r.document_id AND d.kb_id = r.kb_id AND d.tenant_id = r.tenant_id AND d.deleted_at IS NULL AND d.active_revision_id = r.id "
                                + "WHERE c.tenant_id = ? AND c.kb_id = ? AND c.deleted_at IS NULL "
                                + "AND c.embedding_space_id = ? AND c.dimensions = ? "
                                + "AND d.id IN (" + inClause + ") "
                                + "ORDER BY cosine_distance(c.embedding, CAST(? AS vector)) ASC, c.id ASC LIMIT ?",
                        vectorLiteral, tid, plan.kbId(), plan.embeddingSpaceId(), plan.dimensions(), vectorLiteral, candidateLimit);
                for (int i = 0; i < vRows.size(); i++) {
                    Map<String, Object> vr = vRows.get(i);
                    long chunkId = toLong(vr.get("chunk_id"));
                    double vecScore = toDouble(vr.get("score"), 0.0);
                    double rrf = "HYBRID".equals(searchMode) ? (1.0 / (RRF_K + i + 1)) : vecScore;
                    ScoredHit hit = fused.computeIfAbsent(chunkId, k -> buildHit(plan, vr, categoryNames));
                    hit.vectorScore = vecScore;
                    hit.score += rrf;
                }
            }

            if ("KEYWORD".equals(searchMode) || "HYBRID".equals(searchMode)) {
                List<Map<String, Object>> kRows = jdbc().queryForList(
                        "SELECT c.id AS chunk_id, r.document_id, r.id AS rev_id, r.content_hash, left(c.content, 1000) AS excerpt "
                                + "FROM yaoguang_knowledge_chunk c "
                                + "JOIN yaoguang_knowledge_revision r ON r.id = c.revision_id AND r.kb_id = c.kb_id AND r.tenant_id = c.tenant_id AND r.deleted_at IS NULL "
                                + "JOIN yaoguang_knowledge_document d ON d.id = r.document_id AND d.kb_id = r.kb_id AND d.tenant_id = r.tenant_id AND d.deleted_at IS NULL AND d.active_revision_id = r.id "
                                + "WHERE c.tenant_id = ? AND c.kb_id = ? AND c.deleted_at IS NULL "
                                + "AND d.id IN (" + inClause + ") "
                                + "AND (c.content ILIKE ? ESCAPE '\\' OR d.title ILIKE ? ESCAPE '\\') "
                                + "ORDER BY c.id ASC LIMIT ?",
                        tid, plan.kbId(), likePattern, likePattern, candidateLimit);
                for (int i = 0; i < kRows.size(); i++) {
                    Map<String, Object> kr = kRows.get(i);
                    long chunkId = toLong(kr.get("chunk_id"));
                    double rrf = 1.0 / (RRF_K + i + 1);
                    ScoredHit hit = fused.computeIfAbsent(chunkId, k -> buildHit(plan, kr, categoryNames));
                    hit.keywordMatched = true;
                    hit.score += rrf;
                }
            }
        }
        long searchMs = System.currentTimeMillis() - searchStart;

        List<Map<String, Object>> hits = fused.values().stream()
                .filter(h -> h.score >= minScore)
                .sorted(Comparator.comparingDouble((ScoredHit h) -> h.score).reversed().thenComparingLong(h -> h.chunkId))
                .limit(topK)
                .map(ScoredHit::toMap)
                .toList();

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("hits", hits);
        result.put("searchMode", searchMode);
        result.put("authorizedDocCount", totalAuthorizedDocs);
        result.put("embeddingMs", embeddingMs);
        result.put("searchMs", searchMs);
        return result;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> answer(AdminActor adminActor, Map<String, Object> body) {
        String question = requireText(body, "question", "请输入问题");
        Map<String, Object> retrieveReq = new LinkedHashMap<>(body);
        retrieveReq.put("query", question);
        Map<String, Object> retrieved = retrieve(adminActor, retrieveReq);
        List<Map<String, Object>> hits = (List<Map<String, Object>>) retrieved.get("hits");

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("embeddingMs", retrieved.get("embeddingMs"));
        out.put("searchMs", retrieved.get("searchMs"));
        out.put("authorizedDocCount", retrieved.get("authorizedDocCount"));

        if (hits == null || hits.isEmpty()) {
            out.put("outcome", "NO_EVIDENCE");
            out.put("answer", "在您当前数据权限可访问的知识范围内，未找到可引用的依据。");
            out.put("citations", List.of());
            out.put("model", "");
            out.put("generateMs", 0L);
            return out;
        }

        String primaryKbId = String.valueOf(hits.getFirst().get("kbId"));
        StringBuilder prompt = new StringBuilder();
        prompt.append("你是企业内部严谨的知识库问答助手。请严格仅依据以下【已授权检索证据】用中文回答用户问题，并在关键结论处标注引用编号如 [1]、[2]。如果证据不足以回答，请明确说明，绝不要编造。\n\n");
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
        prompt.append("【已授权检索证据】\n");
        for (int i = 0; i < hits.size(); i++) {
            Map<String, Object> h = hits.get(i);
            prompt.append("[").append(i + 1).append("] 来源: ")
                    .append(h.get("kbName")).append(" / ").append(h.get("folderName"))
                    .append(" / ").append(h.get("title")).append("\n")
                    .append(h.get("excerpt")).append("\n\n");
        }
        prompt.append("【用户问题】\n").append(question);
        String finalPrompt = prompt.length() > 58_000 ? prompt.substring(0, 58_000) : prompt.toString();

        long genStart = System.currentTimeMillis();
        String answerText = modelClientService.generate(primaryKbId, finalPrompt, 1024);
        long generateMs = System.currentTimeMillis() - genStart;

        out.put("outcome", "ANSWERED");
        out.put("answer", answerText);
        out.put("citations", hits);
        out.put("model", hits.getFirst().getOrDefault("chatModel", ""));
        out.put("generateMs", generateMs);
        return out;
    }

    // ==================== 8. Manual Wiki Creation & Cross-KB Jobs ====================

    @Transactional
    public Map<String, Object> createManualWikiPage(AdminActor adminActor, long kbId, Map<String, Object> body) {
        YaoguangTianquanActor actor = currentActor(adminActor);
        long tid = tenantId();
        KbScopeContext ctx = loadKbScopeContext(tid, kbId, actor);
        if (!ctx.kbLevel.atLeast(AccessLevel.EDITOR)) {
            throw forbidden("当前账号无权在此知识库创建 Wiki 页面");
        }
        String title = requireText(body, "title", "Wiki 标题不能为空");
        String markdown = strOrDefault(body.get("markdown"), "# " + title + "\n\n在此编写 Wiki 正文内容...");
        String slug = str(body.get("slug"));
        if (slug.isEmpty()) {
            slug = "wiki-" + Long.toString(Math.abs(nextLongId()), 36).toLowerCase(Locale.ROOT);
        }
        Long categoryId = toLongNullable(body.get("categoryId"));
        List<String> tags = toStringList(body.get("tags"));

        long pageId = nextLongId();
        long revId = nextLongId();
        Timestamp now = Timestamp.from(Instant.now());

        jdbc().update(
                "INSERT INTO yaoguang_wiki_page (id, tenant_id, create_user_id, create_time, update_user_id, update_time, version, "
                        + "kb_id, slug, revision, org_id, dept_id, category_id) "
                        + "VALUES (?, ?, ?, ?, ?, ?, 0, ?, ?, 1, ?, ?, ?)",
                pageId, tid, actor.username(), now, actor.username(), now,
                kbId, slug, actor.orgId(), actor.deptId(), categoryId);

        jdbc().update(
                "INSERT INTO yaoguang_wiki_revision (id, tenant_id, create_user_id, create_time, update_user_id, update_time, version, "
                        + "kb_id, page_id, title, markdown, tags, links, sources, content_hash, author_actor_id, publication_status, review_status, "
                        + "publication_policy_snapshot, ever_published, revision) "
                        + "VALUES (?, ?, ?, ?, ?, ?, 0, ?, ?, ?, ?, CAST(? AS jsonb), '[]'::jsonb, '[]'::jsonb, ?, ?, "
                        + "'DRAFT', 'NOT_REQUIRED', 'DIRECT', false, 1)",
                revId, tid, actor.username(), now, actor.username(), now,
                kbId, pageId, title, markdown, toJson(tags), sha256Hex(markdown), actor.username());

        jdbc().update(
                "UPDATE yaoguang_wiki_page SET draft_revision_id = ?, update_time = ? WHERE tenant_id = ? AND id = ? AND deleted_at IS NULL",
                revId, now, tid, pageId);

        return Map.of("id", String.valueOf(pageId), "kbId", String.valueOf(kbId), "slug", slug, "title", title, "draftRevisionId", String.valueOf(revId));
    }

    public Map<String, Object> listGlobalJobs(AdminActor adminActor, Long kbIdFilter, String statusFilter, int page, int size) {
        List<Map<String, Object>> readableKbs = listKnowledgeBases(adminActor, null);
        Map<Long, String> kbNames = new LinkedHashMap<>();
        for (Map<String, Object> kb : readableKbs) {
            long id = Long.parseLong(String.valueOf(kb.get("id")));
            if (kbIdFilter == null || kbIdFilter == id) {
                kbNames.put(id, String.valueOf(kb.get("name")));
            }
        }
        if (kbNames.isEmpty()) {
            return Map.of("items", List.of(), "page", page, "size", size, "total", 0);
        }
        long tid = tenantId();
        String inClause = kbNames.keySet().stream().map(String::valueOf).collect(Collectors.joining(","));
        String statusClause = (statusFilter != null && !statusFilter.isBlank()) ? " AND status = ? " : "";
        List<Object> args = new ArrayList<>();
        args.add(tid);
        if (!statusClause.isEmpty()) args.add(statusFilter.trim().toUpperCase(Locale.ROOT));

        Integer total = jdbc().queryForObject(
                "SELECT COUNT(*) FROM yaoguang_knowledge_job WHERE tenant_id = ? AND deleted_at IS NULL AND kb_id IN (" + inClause + ")" + statusClause,
                Integer.class, args.toArray());
        int safePage = Math.max(1, page);
        int safeSize = Math.max(1, Math.min(100, size));
        args.add(safeSize);
        args.add((safePage - 1) * safeSize);

        List<Map<String, Object>> rows = jdbc().queryForList(
                "SELECT id, kb_id, type, resource_id, status, stage, attempt, error_code, retry_of_job_id, revision, create_time, update_time "
                        + "FROM yaoguang_knowledge_job WHERE tenant_id = ? AND deleted_at IS NULL AND kb_id IN (" + inClause + ")" + statusClause
                        + "ORDER BY create_time DESC, id DESC LIMIT ? OFFSET ?",
                args.toArray());

        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            long kid = toLong(r.get("kb_id"));
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", String.valueOf(toLong(r.get("id"))));
            item.put("kbId", String.valueOf(kid));
            item.put("kbName", kbNames.getOrDefault(kid, ""));
            item.put("type", str(r.get("type")));
            item.put("resourceId", r.get("resource_id") == null ? null : String.valueOf(toLong(r.get("resource_id"))));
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
    }

    // ==================== Internal Helpers ====================

    private KbScopeContext loadKbScopeContext(long tid, long kbId, YaoguangTianquanActor actor) {
        Map<String, Object> kbMap = requireOne(
                "SELECT id, owner_actor_id, create_user_id, org_id, dept_id, visibility, members::text AS members_json "
                        + "FROM yaoguang_knowledge_base WHERE tenant_id = ? AND id = ? AND deleted_at IS NULL",
                tid, kbId, "知识库不存在");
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

        AccessLevel kbLevel = evaluator.evaluateKb(actor, kb, kbAcls.getOrDefault(kbId, List.of()),
                "yaoguang.page.knowledge", "yaoguang:kb:manage");

        List<FolderRow> allFolders = new ArrayList<>();
        Map<Long, FolderRow> folderById = new LinkedHashMap<>();
        for (Map<String, Object> r : jdbc().queryForList(
                "SELECT id, kb_id, parent_id, tree_path, name, sort_order, access_mode, org_id, dept_id, create_user_id "
                        + "FROM yaoguang_knowledge_folder WHERE tenant_id = ? AND kb_id = ? AND deleted_at IS NULL "
                        + "ORDER BY sort_order ASC, id ASC", tid, kbId)) {
            FolderRow f = new FolderRow(toLong(r.get("id")), toLong(r.get("kb_id")), toLongNullable(r.get("parent_id")),
                    str(r.get("tree_path")), str(r.get("name")), toInt(r.get("sort_order"), 0),
                    strOrDefault(r.get("access_mode"), "INHERIT"), toLongNullable(r.get("org_id")),
                    toLongNullable(r.get("dept_id")), str(r.get("create_user_id")));
            allFolders.add(f);
            folderById.put(f.id(), f);
        }

        Map<Long, AccessLevel> folderLevelById = new HashMap<>();
        List<FolderRow> visibleFolders = new ArrayList<>();
        for (FolderRow f : allFolders) {
            AccessLevel fl = evaluator.evaluateFolder(actor, kb, kbLevel, f, folderById, folderAcls);
            folderLevelById.put(f.id(), fl);
            if (fl.atLeast(AccessLevel.READER)) visibleFolders.add(f);
        }
        return new KbScopeContext(kb, kbLevel, allFolders, folderById, folderLevelById, visibleFolders, folderAcls, docAcls);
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
                DocScopeRow ds = loadSingleDocScope(tenantId(), ctx.kb.id(), resourceId);
                yield evaluator.evaluateDocument(actor, ctx.kb, ctx.kbLevel, ds, ctx.folderById, ctx.folderAclsById,
                        ctx.docAclsById.getOrDefault(resourceId, List.of()));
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
        if ("QUEUED".equalsIgnoreCase(jobStatus) || "RUNNING".equalsIgnoreCase(jobStatus)) {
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

    private static List<Long> parseKbIds(Map<String, Object> body) {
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

    private ScoredHit buildHit(KbRetrievalPlan plan, Map<String, Object> row, Map<Long, String> categoryNames) {
        long docId = toLong(row.get("document_id"));
        DocMeta meta = plan.docMetaById().get(docId);
        return new ScoredHit(
                plan.kbId(), plan.kbName(), plan.chatModel(),
                toLong(row.get("chunk_id")), docId, toLong(row.get("rev_id")),
                meta != null ? meta.title() : "",
                meta != null ? meta.fileName() : "",
                meta != null ? meta.sourceType() : "FILE",
                meta != null ? meta.folderName() : "根目录",
                meta != null && meta.categoryId() != null ? categoryNames.getOrDefault(meta.categoryId(), "") : "",
                str(row.get("content_hash")),
                str(row.get("excerpt")));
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
        if (v instanceof Number n) return n.intValue();
        if (v != null && !String.valueOf(v).isBlank()) {
            try { return Integer.parseInt(String.valueOf(v).trim()); } catch (NumberFormatException ignored) { return def; }
        }
        return def;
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

    private record KbScopeContext(
            KbRow kb, AccessLevel kbLevel, List<FolderRow> allFolders,
            Map<Long, FolderRow> folderById, Map<Long, AccessLevel> folderLevelById,
            List<FolderRow> visibleFolders, Map<Long, List<AclEntry>> folderAclsById,
            Map<Long, List<AclEntry>> docAclsById
    ) {}

    private record DocMeta(long id, String title, String fileName, String sourceType, Long folderId, String folderName, Long categoryId) {}

    private record KbRetrievalPlan(
            long kbId, String kbName, String embeddingSpaceId, int dimensions,
            String egressPolicy, String chatModel, List<Long> readableDocIds, Map<Long, DocMeta> docMetaById
    ) {}

    private static final class ScoredHit {
        final long kbId;
        final String kbName;
        final String chatModel;
        final long chunkId;
        final long documentId;
        final long revisionId;
        final String title;
        final String fileName;
        final String sourceType;
        final String folderName;
        final String categoryName;
        final String sourceHash;
        final String excerpt;
        double score;
        Double vectorScore;
        boolean keywordMatched;

        ScoredHit(long kbId, String kbName, String chatModel, long chunkId, long documentId, long revisionId,
                  String title, String fileName, String sourceType, String folderName, String categoryName,
                  String sourceHash, String excerpt) {
            this.kbId = kbId; this.kbName = kbName; this.chatModel = chatModel;
            this.chunkId = chunkId; this.documentId = documentId; this.revisionId = revisionId;
            this.title = title; this.fileName = fileName; this.sourceType = sourceType;
            this.folderName = folderName; this.categoryName = categoryName;
            this.sourceHash = sourceHash; this.excerpt = excerpt;
        }

        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("kbId", String.valueOf(kbId));
            m.put("kbName", kbName);
            m.put("chatModel", chatModel);
            m.put("chunkId", String.valueOf(chunkId));
            m.put("documentId", String.valueOf(documentId));
            m.put("documentRevisionId", String.valueOf(revisionId));
            m.put("title", title);
            m.put("fileName", fileName);
            m.put("sourceType", sourceType);
            m.put("folderName", folderName);
            m.put("categoryName", categoryName);
            m.put("sourceHash", sourceHash);
            m.put("excerpt", excerpt);
            m.put("score", Math.round(score * 10000.0) / 10000.0);
            m.put("vectorScore", vectorScore == null ? null : Math.round(vectorScore * 10000.0) / 10000.0);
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
