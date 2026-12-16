package top.egon.cola.component.yaoguang.workspace;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;
import top.egon.cola.component.yaoguang.admin.auth.tianquan.YaoguangTianquanActor;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Unified 3-layer Data Permission evaluator for Yaoguang:
 * <ol>
 *   <li>Platform SuperAdmin -> full MANAGER access across the tenant.</li>
 *   <li>Tianquan RBAC3 CompiledDataScope (ALL / ORG_AND_SUB / ORG / REGION / DEPT_AND_SUB / DEPT / CUSTOM / SELF)
 *       evaluated against resource ownership ({@code org_id}, {@code dept_id}, {@code create_user_id}).</li>
 *   <li>Fine-grained hierarchical ACLs ({@code yaoguang_knowledge_acl}) attached at KB, Folder (inheriting along
 *       {@code tree_path}), or Document level, supporting {@code TENANT_ALL / ORG / ORG_AND_SUB / DEPT / DEPT_AND_SUB /
 *       ROLE / USER} principals and {@code INHERIT / PUBLIC_TENANT / RESTRICTED} access modes.</li>
 * </ol>
 * When a folder or document sets {@code access_mode = 'RESTRICTED'}, inheritance and regular RBAC3 DataScope bypass
 * are both blocked: only SuperAdmin, KB owner, or an explicit ACL match on that restricted node grants access.
 */
@Component("knowledgeDataPermissionEvaluator")
public class KnowledgeDataPermissionEvaluator {

    public enum AccessLevel {
        NONE(0),
        READER(1),
        EDITOR(2),
        MANAGER(3);

        private final int rank;

        AccessLevel(int rank) {
            this.rank = rank;
        }

        public int rank() {
            return rank;
        }

        public boolean atLeast(AccessLevel required) {
            return this.rank >= required.rank;
        }

        public static AccessLevel max(AccessLevel a, AccessLevel b) {
            return a.rank >= b.rank ? a : b;
        }

        public static AccessLevel parse(String raw) {
            if (raw == null) return NONE;
            return switch (raw.trim().toUpperCase()) {
                case "OWNER", "MANAGER" -> MANAGER;
                case "EDITOR" -> EDITOR;
                case "READER" -> READER;
                default -> NONE;
            };
        }
    }

    public record AclEntry(
            String resourceType,
            long resourceId,
            String principalType,
            String principalId,
            String principalName,
            String permissionLevel
    ) {}

    public record KbRow(
            long id,
            String ownerActorId,
            String createUserId,
            Long orgId,
            Long deptId,
            String visibility,
            String membersJson
    ) {}

    public record FolderRow(
            long id,
            long kbId,
            Long parentId,
            String treePath,
            String name,
            int sortOrder,
            String accessMode,
            Long orgId,
            Long deptId,
            String createUserId
    ) {}

    public record DocScopeRow(
            long id,
            long kbId,
            Long folderId,
            Long categoryId,
            String accessMode,
            Long orgId,
            Long deptId,
            String createUserId
    ) {}

    private final ObjectMapper objectMapper = new ObjectMapper();

    public AccessLevel evaluateKb(
            YaoguangTianquanActor actor,
            KbRow kb,
            List<AclEntry> kbAcls,
            String menuCode,
            String writeActionCode) {
        if (actor == null || kb == null) return AccessLevel.NONE;
        if (actor.superAdmin() || actor.tenantAdmin()) return AccessLevel.MANAGER;
        String username = safe(actor.username());
        if (!username.isEmpty() && (username.equals(kb.ownerActorId()) || username.equals(kb.createUserId()))) {
            return AccessLevel.MANAGER;
        }

        AccessLevel level = legacyMemberLevel(kb.membersJson(), username);
        level = AccessLevel.max(level, matchAclEntries(actor, kbAcls));

        String vis = safe(kb.visibility()).toUpperCase();
        if ("PUBLIC_TENANT".equals(vis) || "TENANT_READ".equals(vis)) {
            level = AccessLevel.max(level, AccessLevel.READER);
        }

        // RBAC3 DataScope match (only when KB is not strictly PRIVATE-restricted without org ownership)
        if (!"RESTRICTED".equals(vis)) {
            if (actor.menuScope(menuCode).matchesRow(kb.orgId(), kb.deptId(), kb.createUserId(), username)) {
                level = AccessLevel.max(level, AccessLevel.READER);
            }
            if (writeActionCode != null && actor.hasAction(writeActionCode)
                    && actor.actionScope(writeActionCode, menuCode).matchesRow(kb.orgId(), kb.deptId(), kb.createUserId(), username)) {
                level = AccessLevel.max(level, AccessLevel.EDITOR);
            }
        }
        return level;
    }

    public AccessLevel evaluateFolder(
            YaoguangTianquanActor actor,
            KbRow kb,
            AccessLevel kbLevel,
            FolderRow folder,
            Map<Long, FolderRow> folderById,
            Map<Long, List<AclEntry>> folderAclsById) {
        return evaluateFolder(actor, kb, kbLevel, folder, folderById, folderAclsById, "yaoguang.page.knowledge");
    }

    public AccessLevel evaluateFolder(
            YaoguangTianquanActor actor,
            KbRow kb,
            AccessLevel kbLevel,
            FolderRow folder,
            Map<Long, FolderRow> folderById,
            Map<Long, List<AclEntry>> folderAclsById,
            String menuCode) {
        if (actor == null || folder == null) return AccessLevel.NONE;
        if (actor.superAdmin() || actor.tenantAdmin()) return AccessLevel.MANAGER;
        String effectiveMenu = (menuCode == null || menuCode.isBlank()) ? "yaoguang.page.knowledge" : menuCode;
        String username = safe(actor.username());
        boolean isKbOwner = kb != null && !username.isEmpty() && username.equals(kb.ownerActorId());
        if (isKbOwner) return AccessLevel.MANAGER;

        // Walk ancestor chain from root -> ... -> folder so any RESTRICTED ancestor breaks inheritance cleanly
        List<FolderRow> chain = buildFolderChain(folder, folderById);
        AccessLevel current = kbLevel;
        for (FolderRow node : chain) {
            String mode = safe(node.accessMode()).toUpperCase();
            List<AclEntry> nodeAcls = folderAclsById.getOrDefault(node.id(), List.of());
            AccessLevel explicit = matchAclEntries(actor, nodeAcls);
            if ("RESTRICTED".equals(mode)) {
                // Restricted node breaks parent inheritance and RBAC3 org bypass!
                current = explicit;
                if (!username.isEmpty() && username.equals(node.createUserId())) {
                    current = AccessLevel.max(current, AccessLevel.MANAGER);
                }
            } else {
                current = AccessLevel.max(current, explicit);
                if ("PUBLIC_TENANT".equals(mode)) {
                    current = AccessLevel.max(current, AccessLevel.READER);
                }
                if (actor.menuScope(effectiveMenu).matchesRow(node.orgId(), node.deptId(), node.createUserId(), username)) {
                    current = AccessLevel.max(current, AccessLevel.READER);
                }
                if (actor.hasAction("yaoguang:folder:write")
                        && actor.actionScope("yaoguang:folder:write", effectiveMenu)
                                .matchesRow(node.orgId(), node.deptId(), node.createUserId(), username)) {
                    current = AccessLevel.max(current, AccessLevel.EDITOR);
                }
            }
        }
        return current;
    }

    public AccessLevel evaluateDocument(
            YaoguangTianquanActor actor,
            KbRow kb,
            AccessLevel kbLevel,
            DocScopeRow doc,
            Map<Long, FolderRow> folderById,
            Map<Long, List<AclEntry>> folderAclsById,
            List<AclEntry> docAcls) {
        return evaluateDocument(actor, kb, kbLevel, doc, folderById, folderAclsById, docAcls, "yaoguang.page.knowledge");
    }

    public AccessLevel evaluateDocument(
            YaoguangTianquanActor actor,
            KbRow kb,
            AccessLevel kbLevel,
            DocScopeRow doc,
            Map<Long, FolderRow> folderById,
            Map<Long, List<AclEntry>> folderAclsById,
            List<AclEntry> docAcls,
            String menuCode) {
        if (actor == null || doc == null) return AccessLevel.NONE;
        if (actor.superAdmin() || actor.tenantAdmin()) return AccessLevel.MANAGER;
        String effectiveMenu = (menuCode == null || menuCode.isBlank()) ? "yaoguang.page.knowledge" : menuCode;
        String username = safe(actor.username());
        if (kb != null && !username.isEmpty() && username.equals(kb.ownerActorId())) {
            return AccessLevel.MANAGER;
        }

        boolean ancestorRestricted = doc.folderId() != null && hasRestrictedAncestor(doc.folderId(), folderById);
        AccessLevel inherited = doc.folderId() != null && folderById.containsKey(doc.folderId())
                ? evaluateFolder(actor, kb, kbLevel, folderById.get(doc.folderId()), folderById, folderAclsById, effectiveMenu)
                : kbLevel;

        String mode = safe(doc.accessMode()).toUpperCase();
        AccessLevel explicit = matchAclEntries(actor, docAcls);
        if ("RESTRICTED".equals(mode)) {
            AccessLevel restricted = explicit;
            if (!username.isEmpty() && username.equals(doc.createUserId())) {
                restricted = AccessLevel.max(restricted, AccessLevel.MANAGER);
            }
            return restricted;
        }

        AccessLevel effective = AccessLevel.max(inherited, explicit);
        if ("PUBLIC_TENANT".equals(mode)) {
            effective = AccessLevel.max(effective, AccessLevel.READER);
        }
        // Only apply RBAC3 org/dept DataScope if no ancestor folder broke inheritance with RESTRICTED
        if (!ancestorRestricted) {
            if (actor.menuScope(effectiveMenu).matchesRow(doc.orgId(), doc.deptId(), doc.createUserId(), username)) {
                effective = AccessLevel.max(effective, AccessLevel.READER);
            }
            if ((actor.hasAction("yaoguang:doc:write_text") || actor.hasAction("yaoguang:doc:upload"))
                    && actor.actionScope("yaoguang:doc:write_text", effectiveMenu)
                            .matchesRow(doc.orgId(), doc.deptId(), doc.createUserId(), username)) {
                effective = AccessLevel.max(effective, AccessLevel.EDITOR);
            }
        }
        return effective;
    }

    private boolean hasRestrictedAncestor(Long folderId, Map<Long, FolderRow> byId) {
        FolderRow cur = byId.get(folderId);
        java.util.Set<Long> seen = new java.util.HashSet<>();
        while (cur != null && seen.add(cur.id())) {
            if ("RESTRICTED".equalsIgnoreCase(safe(cur.accessMode()))) return true;
            cur = cur.parentId() != null ? byId.get(cur.parentId()) : null;
        }
        return false;
    }

    public boolean canWriteCategory(YaoguangTianquanActor actor, Long orgId, Long deptId, String createUserId) {
        if (actor == null) return false;
        if (actor.superAdmin() || actor.tenantAdmin()) return true;
        if (!actor.hasAction("yaoguang:category:write")) return false;
        return actor.actionScope("yaoguang:category:write", "yaoguang.page.categories")
                .matchesRow(orgId, deptId, createUserId, actor.username());
    }

    public boolean canReadCategory(YaoguangTianquanActor actor, Long orgId, Long deptId, String createUserId) {
        if (actor == null) return false;
        if (actor.superAdmin() || actor.tenantAdmin()) return true;
        // Categories with null org/dept are tenant-wide public taxonomy nodes
        if (orgId == null && deptId == null) return true;
        return actor.menuScope("yaoguang.page.categories")
                .matchesRow(orgId, deptId, createUserId, actor.username());
    }

    public AccessLevel matchAclEntries(YaoguangTianquanActor actor, Collection<AclEntry> entries) {
        if (actor == null || entries == null || entries.isEmpty()) return AccessLevel.NONE;
        AccessLevel best = AccessLevel.NONE;
        for (AclEntry entry : entries) {
            if (matchesPrincipal(actor, entry.principalType(), entry.principalId())) {
                best = AccessLevel.max(best, AccessLevel.parse(entry.permissionLevel()));
            }
        }
        return best;
    }

    public boolean matchesPrincipal(YaoguangTianquanActor actor, String principalType, String principalId) {
        if (actor == null || principalType == null) return false;
        String pt = principalType.trim().toUpperCase();
        String pid = safe(principalId);
        return switch (pt) {
            case "TENANT_ALL" -> true;
            case "USER" -> (!safe(actor.username()).isEmpty() && pid.equalsIgnoreCase(actor.username()))
                    || (actor.userId() != null && pid.equals(String.valueOf(actor.userId())));
            case "ROLE" -> actor.roleCodes() != null && actor.roleCodes().stream().anyMatch(r -> r.equalsIgnoreCase(pid));
            case "ORG" -> actor.orgId() != null && pid.equals(String.valueOf(actor.orgId()));
            case "ORG_AND_SUB" -> parseLong(pid) != null && actor.ancestorOrgIds() != null
                    && actor.ancestorOrgIds().contains(parseLong(pid));
            case "DEPT" -> {
                Long target = parseLong(pid);
                if (target == null) yield false;
                yield Objects.equals(actor.deptId(), target)
                        || (actor.extraDeptIds() != null && actor.extraDeptIds().contains(target));
            }
            case "DEPT_AND_SUB" -> parseLong(pid) != null && actor.ancestorDeptIds() != null
                    && actor.ancestorDeptIds().contains(parseLong(pid));
            default -> false;
        };
    }

    private AccessLevel legacyMemberLevel(String membersJson, String username) {
        if (membersJson == null || membersJson.isBlank() || username.isEmpty()) return AccessLevel.NONE;
        try {
            List<Map<String, Object>> list = objectMapper.readValue(membersJson, new TypeReference<>() {});
            AccessLevel best = AccessLevel.NONE;
            for (Map<String, Object> item : list) {
                Object aid = item.get("actorId");
                if (aid != null && username.equals(String.valueOf(aid).trim())) {
                    best = AccessLevel.max(best, AccessLevel.parse(String.valueOf(item.get("role"))));
                }
            }
            return best;
        } catch (Exception ignored) {
            return AccessLevel.NONE;
        }
    }

    private List<FolderRow> buildFolderChain(FolderRow leaf, Map<Long, FolderRow> byId) {
        java.util.ArrayDeque<FolderRow> stack = new java.util.ArrayDeque<>();
        java.util.Set<Long> seen = new java.util.HashSet<>();
        FolderRow cur = leaf;
        while (cur != null && seen.add(cur.id())) {
            stack.addFirst(cur);
            cur = cur.parentId() != null ? byId.get(cur.parentId()) : null;
        }
        return List.copyOf(stack);
    }

    private static Long parseLong(String s) {
        if (s == null || s.isBlank()) return null;
        try { return Long.parseLong(s.trim()); } catch (NumberFormatException ignored) { return null; }
    }

    private static String safe(String s) {
        return s == null ? "" : s.trim();
    }
}
