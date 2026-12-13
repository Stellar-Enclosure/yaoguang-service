package top.egon.cola.component.yaoguang.admin.auth.tianquan;

import java.util.Set;

/**
 * Verified actor resolved from Tianquan unified session service ({@code /api/v1/tianquan/me/permissions}).
 */
public record YaoguangTianquanActor(
        long tenantId,
        String tenantCode,
        boolean superAdmin,
        Long userId,
        String username,
        Set<String> subscribedApps
) {
    public boolean hasApp(String appCode) {
        if (superAdmin) {
            return true;
        }
        return subscribedApps != null && subscribedApps.contains(appCode);
    }
}
