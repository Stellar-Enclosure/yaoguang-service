package top.egon.cola.component.yaoguang.admin.auth.tianquan;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Verified actor resolved from Tianquan unified session service, including RBAC3
 * organizational context and compiled menu/action data scopes.
 */
public record YaoguangTianquanActor(
        long tenantId,
        String tenantCode,
        boolean superAdmin,
        Long userId,
        Long staffId,
        String username,
        String realName,
        Long orgId,
        Long deptId,
        List<Long> extraDeptIds,
        List<Long> ancestorOrgIds,
        List<Long> ancestorDeptIds,
        Set<String> roleCodes,
        Set<String> subscribedApps,
        Set<String> pageCodes,
        Set<String> actionCodes,
        Map<String, CompiledDataScope> menuScopes,
        Map<String, CompiledDataScope> actionScopes
) {
    public YaoguangTianquanActor(
            long tenantId,
            String tenantCode,
            boolean superAdmin,
            Long userId,
            String username,
            Set<String> subscribedApps) {
        this(tenantId, tenantCode, superAdmin, userId, null, username, username,
                null, null, List.of(), List.of(), List.of(),
                Set.of(), subscribedApps == null ? Set.of() : subscribedApps,
                Set.of(), Set.of(), Map.of(), Map.of());
    }

    public boolean tenantAdmin() {
        if (superAdmin) {
            return true;
        }
        return roleCodes != null
                && (roleCodes.contains("TENANT_ADMIN") || roleCodes.contains("SYSTEM_SUPER_ADMIN"));
    }

    public boolean hasApp(String appCode) {
        if (superAdmin) {
            return true;
        }
        return subscribedApps != null && subscribedApps.contains(appCode);
    }

    public boolean hasPage(String pageCode) {
        if (superAdmin || tenantAdmin()) return true;
        return pageCodes != null && pageCodes.contains(pageCode);
    }

    public boolean hasAction(String actionCode) {
        if (superAdmin || tenantAdmin()) return true;
        return actionCodes != null && actionCodes.contains(actionCode);
    }

    public CompiledDataScope menuScope(String menuCode) {
        if (superAdmin || tenantAdmin()) return CompiledDataScope.allScope();
        if (menuScopes == null || menuScopes.isEmpty()) return CompiledDataScope.selfScope();
        return menuScopes.getOrDefault(menuCode, CompiledDataScope.selfScope());
    }

    public CompiledDataScope actionScope(String actionCode, String fallbackMenuCode) {
        if (superAdmin || tenantAdmin()) return CompiledDataScope.allScope();
        if (actionScopes != null && actionScopes.containsKey(actionCode)) {
            return actionScopes.get(actionCode);
        }
        return menuScope(fallbackMenuCode);
    }

    public record CompiledDataScope(
            String scope,
            boolean all,
            boolean selfOnly,
            List<Long> orgIds,
            List<Long> deptIds
    ) {
        public static CompiledDataScope allScope() {
            return new CompiledDataScope("ALL", true, false, List.of(), List.of());
        }

        public static CompiledDataScope selfScope() {
            return new CompiledDataScope("SELF", false, true, List.of(), List.of());
        }

        public boolean matchesRow(Long rowOrgId, Long rowDeptId, String rowCreator, String actorUsername) {
            if (all) return true;
            if (actorUsername != null && actorUsername.equals(rowCreator)) return true;
            if (selfOnly) return false;
            if (rowOrgId != null && orgIds != null && orgIds.contains(rowOrgId)) return true;
            if (rowDeptId != null && deptIds != null && deptIds.contains(rowDeptId)) return true;
            return false;
        }
    }
}
