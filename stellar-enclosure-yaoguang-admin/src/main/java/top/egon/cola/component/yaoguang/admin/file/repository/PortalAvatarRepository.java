package top.egon.cola.component.yaoguang.admin.file.repository;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Repository;
import org.springframework.validation.annotation.Validated;
import top.egon.cola.component.common.mybatis.autoconfigure.EgonColaMybatisPlusProperties;
import top.egon.cola.component.common.mybatis.extension.EgonColaRepository;
import top.egon.cola.component.yaoguang.admin.config.GatewayPersistenceContextComponent;
import top.egon.cola.component.yaoguang.admin.file.config.PortalAvatarProperties;
import top.egon.cola.component.yaoguang.admin.file.dao.PortalAvatarDAO;
import top.egon.cola.component.yaoguang.admin.file.domain.po.PortalAvatarPO;

@Slf4j
@Validated
@Repository("portalAvatarRepository")
@RequiredArgsConstructor(onConstructor_ = @Autowired)
public class PortalAvatarRepository extends EgonColaRepository<PortalAvatarDAO, PortalAvatarPO> {

    @Getter
    @Qualifier("portalAvatarDAO")
    private final PortalAvatarDAO baseMapper;

    @Getter(AccessLevel.PROTECTED)
    @Qualifier("egon.cola.component.mybatis-plus-top.egon.cola.component.common.mybatis.autoconfigure.EgonColaMybatisPlusProperties")
    private final EgonColaMybatisPlusProperties properties;

    @Qualifier("gatewayPersistenceContextComponent")
    private final GatewayPersistenceContextComponent context;

    public boolean saveAvatar(@Valid @NotNull PortalAvatarPO avatar) {
        return save(avatar);
    }

    public PortalAvatarPO findOwned(@Positive long identityTenantId, @NotBlank String ownerSubject,
            @NotNull @Pattern(regexp = PortalAvatarProperties.FILE_ID_PATTERN) String fileId) {
        return getBaseMapper().selectOwned(context.installationTenantId(), identityTenantId, ownerSubject, fileId);
    }
}
