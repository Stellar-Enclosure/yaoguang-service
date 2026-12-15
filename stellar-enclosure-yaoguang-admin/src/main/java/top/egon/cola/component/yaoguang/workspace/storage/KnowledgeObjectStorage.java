package top.egon.cola.component.yaoguang.workspace.storage;

/**
 * Tenant-isolated object storage abstraction for raw document revisions and multimodal image assets.
 * Supports Ceph RGW S3 in cluster environments and PostgreSQL INLINE fallback for local/unit test runs,
 * while transparently reading historical INLINE records even when S3 mode is active.
 */
public interface KnowledgeObjectStorage {

    record StoredObject(
            String storageType,
            String storageKey,
            byte[] inlineBytes,
            long byteSize
    ) {}

    StoredObject putRevision(
            long tenantId,
            long kbId,
            long revisionId,
            String fileName,
            String mediaType,
            String sha256,
            byte[] content);

    StoredObject putAsset(
            long tenantId,
            long kbId,
            long revisionId,
            long assetId,
            String extension,
            String mimeType,
            byte[] content);

    byte[] readBytes(String storageType, String storageKey, byte[] inlineBytes);
}
