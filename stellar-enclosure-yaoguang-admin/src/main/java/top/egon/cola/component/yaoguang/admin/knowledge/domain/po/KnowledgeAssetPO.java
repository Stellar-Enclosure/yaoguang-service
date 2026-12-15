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
@TableName(value = "yaoguang_knowledge_asset", autoResultMap = true)
public class KnowledgeAssetPO extends EgonModel<KnowledgeAssetPO> {

    @TableField("kb_id")
    private Long kbId;

    @TableField("document_id")
    private Long documentId;

    @TableField("document_revision_id")
    private Long documentRevisionId;

    @TableField("asset_kind")
    private String assetKind;

    @TableField("file_name")
    private String fileName;

    @TableField("mime_type")
    private String mimeType;

    @TableField("storage_type")
    private String storageType;

    @TableField("storage_key")
    private String storageKey;

    @TableField("raw_bytes")
    private byte[] rawBytes;

    @TableField("byte_size")
    private Long byteSize;

    @TableField("width")
    private Integer width;

    @TableField("height")
    private Integer height;

    @TableField("page_no")
    private Integer pageNo;

    @TableField("asset_index")
    private Integer assetIndex;

    @TableField("sha256")
    private String sha256;

    @TableField("surrounding_caption")
    private String surroundingCaption;

    @TableField("ocr_text")
    private String ocrText;

    @TableField("visual_summary")
    private String visualSummary;
}
