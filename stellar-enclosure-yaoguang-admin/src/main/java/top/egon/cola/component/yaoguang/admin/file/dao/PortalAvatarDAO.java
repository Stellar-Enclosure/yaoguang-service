package top.egon.cola.component.yaoguang.admin.file.dao;

import org.apache.ibatis.annotations.Param;
import top.egon.cola.component.common.mybatis.extension.EgonColaMapper;
import top.egon.cola.component.yaoguang.admin.file.domain.po.PortalAvatarPO;

public interface PortalAvatarDAO extends EgonColaMapper<PortalAvatarPO> {

    PortalAvatarPO selectOwned(@Param("tenantId") long tenantId,
            @Param("identityTenantId") long identityTenantId,
            @Param("ownerSubject") String ownerSubject,
            @Param("fileId") String fileId);
}
