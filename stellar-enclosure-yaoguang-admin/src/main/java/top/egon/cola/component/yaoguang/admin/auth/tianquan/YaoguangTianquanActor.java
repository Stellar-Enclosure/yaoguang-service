package top.egon.cola.component.yaoguang.admin.auth.tianquan;

import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanCompiledScopeVO;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanMeDataScopeVO;

import java.util.LinkedHashMap;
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

    public TianquanMeDataScopeVO toStarterVo() {
        return toStarterVo(false);
    }

    public TianquanMeDataScopeVO toStarterVo(boolean serviceAccount) {
        if (serviceAccount) {
            return TianquanMeDataScopeVO.serviceAll(tenantId, tenantCode, username);
        }
        Map<String, TianquanCompiledScopeVO> starterMenuScopes = new LinkedHashMap<>();
        if (menuScopes != null) {
            menuScopes.forEach((k, v) -> {
                if (k != null && !k.isBlank() && v != null) {
                    starterMenuScopes.put(k, v.toStarterScope());
                }
            });
        }
        Map<String, TianquanCompiledScopeVO> starterActionScopes = new LinkedHashMap<>();
        if (actionScopes != null) {
            actionScopes.forEach((k, v) -> {
                if (k != null && !k.isBlank() && v != null) {
                    starterActionScopes.put(k, v.toStarterScope());
                }
            });
        }
        return new TianquanMeDataScopeVO(
                tenantId,
                tenantCode,
                superAdmin,
                false,
                userId,
                staffId,
                username,
                realName,
                orgId,
                deptId,
                extraDeptIds,
                ancestorOrgIds,
                ancestorDeptIds,
                roleCodes,
                subscribedApps,
                pageCodes,
                actionCodes,
                starterMenuScopes,
                starterActionScopes
        );
    }

    public static YaoguangTianquanActor fromStarterVo(TianquanMeDataScopeVO vo) {
        if (vo == null) {
            return null;
        }
        Map<String, CompiledDataScope> menus = new LinkedHashMap<>();
        if (vo.menuScopes() != null) {
            vo.menuScopes().forEach((k, v) -> {
                if (k != null && !k.isBlank() && v != null) {
                    menus.put(k, CompiledDataScope.fromStarterScope(v));
                }
            });
        }
        Map<String, CompiledDataScope> actions = new LinkedHashMap<>();
        if (vo.actionScopes() != null) {
            vo.actionScopes().forEach((k, v) -> {
                if (k != null && !k.isBlank() && v != null) {
                    actions.put(k, CompiledDataScope.fromStarterScope(v));
                }
            });
        }
        return new YaoguangTianquanActor(
                vo.tenantId(),
                vo.tenantCode(),
                vo.superAdmin() || vo.serviceAccount(),
                vo.userId(),
                vo.staffId(),
                vo.username(),
                vo.realName(),
                vo.orgId(),
                vo.deptId(),
                vo.extraDeptIds(),
                vo.ancestorOrgIds(),
                vo.ancestorDeptIds(),
                vo.roleCodes(),
                vo.subscribedApps(),
                vo.pageCodes(),
                vo.actionCodes(),
                menus,
                actions
        );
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

        public static CompiledDataScope fromStarterScope(TianquanCompiledScopeVO vo) {
            if (vo == null || vo.deny()) {
                return selfScope();
            }
            if (vo.all()) {
                return allScope();
            }
            return new CompiledDataScope(vo.scope(), false, vo.selfOnly(), vo.orgIds(), vo.deptIds());
        }

        public TianquanCompiledScopeVO toStarterScope() {
            if (all) {
                return TianquanCompiledScopeVO.allScope();
            }
            return TianquanCompiledScopeVO.of(scope, false, selfOnly, orgIds, deptIds);
        }

        public boolean matchesRow(Long rowOrgId, Long rowDeptId, String rowCreator, String actorUsername) {
            if (all) return true;
            if (actorUsername != null && !actorUsername.isBlank() && rowCreator != null) {
                String trimmedCreator = rowCreator.trim();
                String trimmedActor = actorUsername.trim();
                if (trimmedActor.equals(trimmedCreator) || ("user:" + trimmedActor).equals(trimmedCreator)) {
                    return true;
                }
            }
            if (selfOnly) return false;
            if (rowOrgId != null && rowOrgId > 0L && orgIds != null && orgIds.contains(rowOrgId)) return true;
            if (rowDeptId != null && rowDeptId > 0L && deptIds != null && deptIds.contains(rowDeptId)) return true;
            return false;
        }
    }
}
