package top.egon.cola.component.yaoguang.admin.file.converter;

import org.mapstruct.Mapper;
import org.mapstruct.MappingConstants;
import org.mapstruct.ReportingPolicy;
import top.egon.cola.component.common.core.converter.BaseForwardConverter;
import top.egon.cola.component.yaoguang.admin.file.domain.bo.PortalAvatarReceiptBO;
import top.egon.cola.component.yaoguang.admin.file.domain.vo.PortalAvatarReceiptVO;

@Mapper(componentModel = MappingConstants.ComponentModel.SPRING, unmappedTargetPolicy = ReportingPolicy.ERROR)
public interface PortalAvatarReceiptConverter extends BaseForwardConverter<PortalAvatarReceiptBO, PortalAvatarReceiptVO> {
    @Override
    PortalAvatarReceiptVO toTarget(PortalAvatarReceiptBO source);
}
