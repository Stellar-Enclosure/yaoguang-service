package top.egon.cola.component.yaoguang.workspace.storage;

import lombok.Data;
import lombok.experimental.Accessors;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.net.URI;

/**
 * Configuration properties for Yaoguang's multi-tenant workspace, official control public vector base,
 * Ceph RGW S3 object storage decoupling, pluggable reranker, and multimodal vision/OCR extraction.
 */
@Data
@Accessors(chain = true)
@ConfigurationProperties(prefix = "yaoguang.knowledge.workspace")
public class WorkspaceKnowledgeProperties {

    public static final String BEAN_NAME =
            "yaoguang.knowledge.workspace-top.egon.cola.component.yaoguang.workspace.storage.WorkspaceKnowledgeProperties";

    /** Official platform governance tenant code allowed to author PLATFORM_PUBLIC vector bases. */
    private String controlTenantCode = "control";

    /** Optional explicit control tenant ID; falls back to yaoguang.persistence.tenant-id when null. */
    private Long controlTenantId;

    /** Object storage mode for raw revision documents and extracted multimodal image assets: INLINE or S3. */
    private String storageMode = "INLINE";

    private URI s3Endpoint;
    private String s3Region = "us-east-1";
    private String s3Bucket = "yaoguang-knowledge";
    private String s3AccessKeyId = "";
    private String s3SecretAccessKey = "";
    private boolean s3AutoCreateBucket = false;

    /** Maximum per-file upload size in workspace (default 100 MiB). */
    private long maxUploadBytes = 104_857_600L;

    /** Maximum scanned/diagram PDF pages rasterized at 150 DPI per document on CPU. */
    private int maxPdfRenderedPages = 30;

    /** Minimum image width/height in pixels to extract embedded PDF/Office images (skips tiny bullets/icons). */
    private int minEmbeddedImagePx = 64;

    /** Whether cross-encoder reranking is enabled via Yuheng /v1/rerank or configured endpoint. */
    private boolean rerankEnabled = false;
    private String rerankModel = "";
    private URI rerankEndpoint;

    /** Optional internal CPU OCR HTTP endpoint for LOCAL_ONLY knowledge bases without a local vision VLM. */
    private URI ocrEndpoint;

    /** Maximum top matched image assets attached to multimodal Vision-Grounded QA requests. */
    private int maxVisionQaImages = 3;
}
