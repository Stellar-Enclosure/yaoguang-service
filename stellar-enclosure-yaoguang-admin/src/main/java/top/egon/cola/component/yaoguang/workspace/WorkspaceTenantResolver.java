package top.egon.cola.component.yaoguang.workspace;

import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import top.egon.cola.component.common.core.exception.CommonException;
import top.egon.cola.component.yaoguang.admin.auth.tianquan.YaoguangTianquanActor;
import top.egon.cola.component.yaoguang.admin.auth.tianquan.YaoguangTianquanActorHolder;
import top.egon.cola.component.yaoguang.admin.config.GatewayPersistenceProperties;
import top.egon.cola.component.yaoguang.admin.shared.domain.AdminActor;
import top.egon.cola.component.yaoguang.workspace.storage.WorkspaceKnowledgeProperties;

import java.util.Locale;
import java.util.Set;

/**
 * Resolves verified multi-tenant shard routing and enforces the dual-scope Knowledge Base boundary:
 * - {@code TENANT_PRIVATE}: physically stored in {@code actor.tenantId()} shard, strictly invisible across tenants.
 * - {@code PLATFORM_PUBLIC}: physically stored in {@code controlTenantId} shard, writable ONLY by authorized
 *   {@code control} tenant governance actors, and read-only accessible/searchable by all subscribed tenants.
 */
@Component("workspaceTenantResolver")
@RequiredArgsConstructor
public class WorkspaceTenantResolver {

    public static final String SCOPE_TENANT_PRIVATE = "TENANT_PRIVATE";
    public static final String SCOPE_PLATFORM_PUBLIC = "PLATFORM_PUBLIC";

    private final GatewayPersistenceProperties persistenceProperties;
    @Qualifier(WorkspaceKnowledgeProperties.BEAN_NAME)
    private final WorkspaceKnowledgeProperties workspaceProperties;

    public long controlTenantId() {
        if (workspaceProperties != null && workspaceProperties.getControlTenantId() != null
                && workspaceProperties.getControlTenantId() > 0L) {
            return workspaceProperties.getControlTenantId();
        }
        if (persistenceProperties != null && persistenceProperties.getTenantId() != null
                && persistenceProperties.getTenantId() > 0L) {
            return persistenceProperties.getTenantId();
        }
        return 119667689788309504L;
    }

    public String controlTenantCode() {
        String code = workspaceProperties == null ? null : workspaceProperties.getControlTenantCode();
        return (code == null || code.isBlank()) ? "control" : code.trim();
    }

    public YaoguangTianquanActor resolveActor(AdminActor fallbackAdmin) {
        YaoguangTianquanActor actor = YaoguangTianquanActorHolder.currentActor();
        if (actor != null) {
            if (actor.tenantId() > 0L) {
                return actor;
            }
            return new YaoguangTianquanActor(
                    controlTenantId(),
                    actor.tenantCode(),
                    actor.superAdmin(),
                    actor.userId(),
                    actor.staffId(),
                    actor.username(),
                    actor.realName(),
                    actor.orgId(),
                    actor.deptId(),
                    actor.extraDeptIds(),
                    actor.ancestorOrgIds(),
                    actor.ancestorDeptIds(),
                    actor.roleCodes(),
                    actor.subscribedApps(),
                    actor.pageCodes(),
                    actor.actionCodes(),
                    actor.menuScopes(),
                    actor.actionScopes());
        }
        String sub = fallbackAdmin != null && fallbackAdmin.actorId() != null && !fallbackAdmin.actorId().isBlank()
                ? fallbackAdmin.actorId()
                : "system";
        return new YaoguangTianquanActor(controlTenantId(), controlTenantCode(), true, 1L, sub, Set.of("yaoguang"));
    }

    public long actorTenantId(YaoguangTianquanActor actor) {
        return actor != null && actor.tenantId() > 0L ? actor.tenantId() : controlTenantId();
    }

    public boolean isControlTenant(YaoguangTianquanActor actor) {
        if (actor == null) {
            return false;
        }
        String expectedCode = controlTenantCode();
        if (actor.tenantCode() != null && !actor.tenantCode().isBlank()) {
            return expectedCode.equalsIgnoreCase(actor.tenantCode().trim());
        }
        return actor.tenantId() == controlTenantId();
    }

    /**
     * Only control tenant actors with knowledge write/admin capability may create or mutate PLATFORM_PUBLIC KBs.
     */
    public boolean canMaintainPlatformPublic(YaoguangTianquanActor actor) {
        if (!isControlTenant(actor)) {
            return false;
        }
        return actor.superAdmin()
                || actor.hasAction("yaoguang:kb:manage")
                || actor.hasAction("yaoguang:kb:create")
                || actor.hasAction("yaoguang:kb:write")
                || actor.hasAction("yuheng:knowledge:admin")
                || actor.hasAction("yuheng:knowledge:write");
    }

    public String normalizeKbScope(String rawScope) {
        if (rawScope == null || rawScope.isBlank()) {
            return SCOPE_TENANT_PRIVATE;
        }
        return SCOPE_PLATFORM_PUBLIC.equalsIgnoreCase(rawScope.trim())
                ? SCOPE_PLATFORM_PUBLIC
                : SCOPE_TENANT_PRIVATE;
    }

    public void assertCanCreateScope(YaoguangTianquanActor actor, String kbScope) {
        if (SCOPE_PLATFORM_PUBLIC.equals(kbScope) && !canMaintainPlatformPublic(actor)) {
            throw new CommonException(403, "YAOGUANG_PUBLIC_KB_FORBIDDEN",
                    "仅官方 control 治理租户管理员可创建与维护官方公共能力向量库");
        }
    }

    public void assertCanMutateKb(YaoguangTianquanActor actor, long kbOwnerTenantId, String kbScope) {
        if (SCOPE_PLATFORM_PUBLIC.equalsIgnoreCase(kbScope)) {
            if (!canMaintainPlatformPublic(actor) || kbOwnerTenantId != controlTenantId()) {
                throw new CommonException(403, "YAOGUANG_PUBLIC_KB_READ_ONLY",
                        "官方公共能力向量库由 control 官方统一维护，当前租户仅可只读浏览与检索");
            }
            return;
        }
        if (actorTenantId(actor) != kbOwnerTenantId) {
            // Foreign tenant private KB: never leak existence via 403; treat as 404 NOT_FOUND.
            throw new CommonException(404, "KNOWLEDGE_RESOURCE_NOT_FOUND", "知识库不存在");
        }
    }

    public static boolean isPlatformPublic(String rawScope) {
        return rawScope != null && SCOPE_PLATFORM_PUBLIC.equalsIgnoreCase(rawScope.trim().toUpperCase(Locale.ROOT));
    }
}
