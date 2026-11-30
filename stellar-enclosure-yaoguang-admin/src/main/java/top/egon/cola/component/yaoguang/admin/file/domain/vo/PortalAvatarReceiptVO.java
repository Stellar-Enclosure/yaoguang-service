package top.egon.cola.component.yaoguang.admin.file.domain.vo;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.experimental.Accessors;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.ResourceAccess;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.ResourceType;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.annotation.PermissionResource;

@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
@Accessors(chain = true)
public class PortalAvatarReceiptVO {
    @PermissionResource(key = "yaoguang.field.PortalAvatarReceiptVO.fileId", type = ResourceType.FIELD,
            access = ResourceAccess.PUBLIC, labelPage = "yaoguang.permissions", labelKey = "field.avatar.fileId")
    private String fileId;

    @PermissionResource(key = "yaoguang.field.PortalAvatarReceiptVO.url", type = ResourceType.FIELD,
            access = ResourceAccess.PUBLIC, labelPage = "yaoguang.permissions", labelKey = "field.avatar.url")
    private String url;

    @PermissionResource(key = "yaoguang.field.PortalAvatarReceiptVO.fileName", type = ResourceType.FIELD,
            access = ResourceAccess.PUBLIC, labelPage = "yaoguang.permissions", labelKey = "field.fileName")
    private String fileName;

    @PermissionResource(key = "yaoguang.field.PortalAvatarReceiptVO.contentType", type = ResourceType.FIELD,
            access = ResourceAccess.PUBLIC, labelPage = "yaoguang.permissions", labelKey = "field.avatar.contentType")
    private String contentType;

    @PermissionResource(key = "yaoguang.field.PortalAvatarReceiptVO.size", type = ResourceType.FIELD,
            access = ResourceAccess.PUBLIC, labelPage = "yaoguang.permissions", labelKey = "field.size")
    private long size;
}
