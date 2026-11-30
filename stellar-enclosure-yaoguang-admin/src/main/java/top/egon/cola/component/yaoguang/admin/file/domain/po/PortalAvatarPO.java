package top.egon.cola.component.yaoguang.admin.file.domain.po;

import com.baomidou.mybatisplus.annotation.TableName;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;
import lombok.experimental.Accessors;
import lombok.experimental.SuperBuilder;
import top.egon.cola.component.common.mybatis.model.EgonModel;
import top.egon.cola.component.yaoguang.admin.file.config.PortalAvatarProperties;

@Data
@NoArgsConstructor
@AllArgsConstructor
@SuperBuilder
@Accessors(chain = true)
@EqualsAndHashCode(callSuper = true)
@TableName("yaoguang_portal_avatar")
public class PortalAvatarPO extends EgonModel<PortalAvatarPO> {

    @NotNull @Pattern(regexp = PortalAvatarProperties.FILE_ID_PATTERN)
    private String fileId;

    @NotNull @Positive
    private Long identityTenantId;

    @NotNull @Size(max = 255)
    private String ownerSubject;

    @NotNull @Size(max = 255)
    private String fileName;

    @NotNull @Pattern(regexp = "image/(png|jpeg|gif)")
    private String contentType;

    @NotNull @Positive @Max(PortalAvatarProperties.MAX_BYTES)
    private Long sizeBytes;

    @NotNull @Size(max = 255)
    private String objectKey;

    @NotNull @Pattern(regexp = "[0-9a-f]{64}")
    private String contentSha256;
}
