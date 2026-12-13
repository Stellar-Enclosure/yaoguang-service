package top.egon.cola.component.yaoguang.admin.knowledge.domain.po;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;
import lombok.experimental.Accessors;
import lombok.experimental.SuperBuilder;
import top.egon.cola.component.common.mybatis.model.EgonModel;

@Data
@NoArgsConstructor
@AllArgsConstructor
@SuperBuilder
@Accessors(chain = true)
@EqualsAndHashCode(callSuper = true)
@TableName(value = "yaoguang_knowledge_acl", autoResultMap = true)
public class KnowledgeAclPO extends EgonModel<KnowledgeAclPO> {

    @TableField("kb_id")
    private Long kbId;

    @TableField("resource_type")
    private String resourceType;

    @TableField("resource_id")
    private Long resourceId;

    @TableField("principal_type")
    private String principalType;

    @TableField("principal_id")
    private String principalId;

    @TableField("principal_name")
    private String principalName;

    @TableField("permission_level")
    private String permissionLevel;
}
