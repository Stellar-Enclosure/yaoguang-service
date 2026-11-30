package top.egon.cola.component.yaoguang.admin.permission;

import static top.egon.cola.component.yaoguang.admin.file.config.PortalAvatarProperties.PATH;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.ResourceAccess;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.ResourceType;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.annotation.PermissionResource;

/** Compile-time declarations for the native Portal avatar endpoint. */
public final class PortalAvatarPermissionMetadata {
    private PortalAvatarPermissionMetadata() { }

    @PostMapping(path = PATH, consumes = MediaType.MULTIPART_FORM_DATA_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    @PermissionResource(key = "yaoguang.api.portalAvatar.upload", type = ResourceType.API,
            access = ResourceAccess.PUBLIC, labelPage = "yaoguang.permissions", labelKey = "api.portalAvatar.upload",
            oauthScopes = "portal:entry")
    public static void upload() {
        throw new UnsupportedOperationException("metadata only");
    }

    @GetMapping(PATH + "/{fileId}")
    @PermissionResource(key = "yaoguang.api.portalAvatar.download", type = ResourceType.API,
            access = ResourceAccess.PUBLIC, labelPage = "yaoguang.permissions", labelKey = "api.portalAvatar.download",
            oauthScopes = "portal:entry")
    public static void download() {
        throw new UnsupportedOperationException("metadata only");
    }
}
