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
@TableName(value = "yaoguang_knowledge_category", autoResultMap = true)
public class KnowledgeCategoryPO extends EgonModel<KnowledgeCategoryPO> {

    @TableField("parent_id")
    private Long parentId;

    @TableField("tree_path")
    private String treePath;

    @TableField("code")
    private String code;

    @TableField("name")
    private String name;

    @TableField("description")
    private String description;

    @TableField("sort_order")
    private Integer sortOrder;

    @TableField("status")
    private String status;

    @TableField("org_id")
    private Long orgId;

    @TableField("dept_id")
    private Long deptId;
}
