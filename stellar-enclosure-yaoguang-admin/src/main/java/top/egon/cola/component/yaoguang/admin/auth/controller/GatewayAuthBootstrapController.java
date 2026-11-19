package top.egon.cola.component.yaoguang.admin.auth.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import top.egon.cola.component.yaoguang.admin.permission.YaoguangPermissionCodes;
import top.egon.cola.component.yuheng.openapi.annotation.EgonApiCatalog;
import top.egon.cola.component.yuheng.openapi.annotation.EgonGatewayPolicy;
import top.egon.cola.platform.tianquan.jianshen.contract.auth.AuthorizationBootstrapView;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.PermissionManifest;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.ResourceType;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.annotation.PermissionResource;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.annotation.RequiresPermissions;
import top.egon.cola.platform.tianquan.jianshen.starter.authorization.Rbac3AboutService;
import top.egon.cola.platform.tianquan.jianshen.starter.security.RequiresPermission;

/** The authorization bootstrap for the current verified USER of the Yaoguang resource. */
@RestController("yaoguangAuthBootstrapController")
@RequiredArgsConstructor(onConstructor_ = @Autowired)
@RequestMapping("/api/v1/yaoguang/auth")
@Tag(name = "yaoguang-admin")
@EgonApiCatalog(
        businessDomainCode = "xingyuan",
        businessDomainName = "平台治理域",
        entityDomainCode = "yaoguang-admin",
        entityDomainName = "Yaoguang 知识管理实体域",
        interfaceGroupCode = "yaoguang-admin")
public class GatewayAuthBootstrapController {
    @Qualifier("rbac3AboutService")
    private final Rbac3AboutService bootstrap;

    @Operation(operationId = "admin.yaoguangAuthBootstrapController.bootstrap")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = "yaoguang.api.gatewayAuthBootstrap.bootstrap", type = ResourceType.API,
            labelPage = "yaoguang.permissions", labelKey = "api.gatewayAuthBootstrap.bootstrap",
            allowedPrincipals = PermissionManifest.PrincipalType.USER)
    @RequiresPermissions(codes = YaoguangPermissionCodes.READ)
    @GetMapping(path = "/bootstrap", produces = MediaType.APPLICATION_JSON_VALUE)
    @RequiresPermission(YaoguangPermissionCodes.READ)
    public ResponseEntity<AuthorizationBootstrapView> bootstrap(HttpServletRequest request) {
        if (!request.getParameterMap().isEmpty()) {
            throw new IllegalArgumentException("YAOGUANG_AUTH_BOOTSTRAP_QUERY_UNSUPPORTED");
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(AuthorizationBootstrapView.from(bootstrap.current()));
    }
}
