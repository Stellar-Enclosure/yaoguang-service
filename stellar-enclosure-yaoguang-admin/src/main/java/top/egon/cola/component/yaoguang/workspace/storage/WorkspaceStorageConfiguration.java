package top.egon.cola.component.yaoguang.workspace.storage;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadBucketRequest;
import software.amazon.awssdk.services.s3.model.NoSuchBucketException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import top.egon.cola.component.common.core.exception.CommonException;

import java.time.Duration;
import java.util.Locale;
import java.util.Objects;

@Slf4j
@Configuration(value = "workspaceStorageConfiguration", proxyBeanMethods = false)
@EnableConfigurationProperties(WorkspaceKnowledgeProperties.class)
public class WorkspaceStorageConfiguration {

    @Bean(name = "knowledgeObjectStorage")
    public KnowledgeObjectStorage knowledgeObjectStorage(WorkspaceKnowledgeProperties props) {
        boolean wantS3 = "S3".equalsIgnoreCase(props.getStorageMode())
                && props.getS3Endpoint() != null
                && props.getS3Bucket() != null && !props.getS3Bucket().isBlank()
                && props.getS3AccessKeyId() != null && !props.getS3AccessKeyId().isBlank()
                && props.getS3SecretAccessKey() != null && !props.getS3SecretAccessKey().isBlank();
        if (!wantS3) {
            log.info("Initialized Yaoguang KnowledgeObjectStorage in INLINE mode");
            return new InlineKnowledgeObjectStorage();
        }
        S3Client s3Client = S3Client.builder()
                .endpointOverride(props.getS3Endpoint())
                .region(Region.of(props.getS3Region() == null || props.getS3Region().isBlank() ? "us-east-1" : props.getS3Region()))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(props.getS3AccessKeyId(), props.getS3SecretAccessKey())))
                .forcePathStyle(true)
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
                .httpClientBuilder(UrlConnectionHttpClient.builder()
                        .connectionTimeout(Duration.ofSeconds(5))
                        .socketTimeout(Duration.ofSeconds(30)))
                .overrideConfiguration(builder -> builder.apiCallTimeout(Duration.ofSeconds(45)))
                .build();
        if (props.isS3AutoCreateBucket()) {
            ensureBucketExists(s3Client, props.getS3Bucket());
        }
        log.info("Initialized Yaoguang KnowledgeObjectStorage in Ceph S3 mode: endpoint={}, bucket={}",
                props.getS3Endpoint(), props.getS3Bucket());
        return new S3KnowledgeObjectStorage(s3Client, props.getS3Bucket());
    }

    private static void ensureBucketExists(S3Client s3, String bucket) {
        try {
            s3.headBucket(HeadBucketRequest.builder().bucket(bucket).build());
        } catch (NoSuchBucketException missing) {
            s3.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
        } catch (Exception ex) {
            log.warn("Could not verify/create S3 bucket {}: {}", bucket, ex.getClass().getSimpleName());
        }
    }

    public static final class InlineKnowledgeObjectStorage implements KnowledgeObjectStorage {

        @Override
        public StoredObject putRevision(
                long tenantId, long kbId, long revisionId, String fileName, String mediaType, String sha256, byte[] content) {
            byte[] safe = Objects.requireNonNull(content, "content");
            return new StoredObject("INLINE", null, safe, safe.length);
        }

        @Override
        public StoredObject putAsset(
                long tenantId, long kbId, long revisionId, long assetId, String extension, String mimeType, byte[] content) {
            byte[] safe = Objects.requireNonNull(content, "content");
            return new StoredObject("INLINE", null, safe, safe.length);
        }

        @Override
        public byte[] readBytes(String storageType, String storageKey, byte[] inlineBytes) {
            if (inlineBytes != null) {
                return inlineBytes;
            }
            throw new CommonException(404, "KNOWLEDGE_ASSET_NOT_FOUND", "对象内容不存在或当前未启用 S3 存储");
        }
    }

    public static final class S3KnowledgeObjectStorage implements KnowledgeObjectStorage, DisposableBean {

        private final S3Client s3Client;
        private final String bucket;

        public S3KnowledgeObjectStorage(S3Client s3Client, String bucket) {
            this.s3Client = Objects.requireNonNull(s3Client, "s3Client");
            this.bucket = Objects.requireNonNull(bucket, "bucket");
        }

        @Override
        public StoredObject putRevision(
                long tenantId, long kbId, long revisionId, String fileName, String mediaType, String sha256, byte[] content) {
            byte[] safe = Objects.requireNonNull(content, "content");
            String safeHash = (sha256 == null || sha256.isBlank()) ? "blob" : sha256.toLowerCase(Locale.ROOT);
            String key = "yaoguang/tenants/" + tenantId + "/kb/" + kbId + "/revisions/" + revisionId + "/raw/" + safeHash;
            putObject(key, mediaType, safe);
            return new StoredObject("S3", key, null, safe.length);
        }

        @Override
        public StoredObject putAsset(
                long tenantId, long kbId, long revisionId, long assetId, String extension, String mimeType, byte[] content) {
            byte[] safe = Objects.requireNonNull(content, "content");
            String ext = (extension == null || extension.isBlank()) ? "png" : extension.replaceAll("[^a-zA-Z0-9]", "").toLowerCase(Locale.ROOT);
            String key = "yaoguang/tenants/" + tenantId + "/kb/" + kbId + "/revisions/" + revisionId + "/assets/" + assetId + "." + ext;
            putObject(key, mimeType, safe);
            return new StoredObject("S3", key, null, safe.length);
        }

        @Override
        public byte[] readBytes(String storageType, String storageKey, byte[] inlineBytes) {
            if ("INLINE".equalsIgnoreCase(storageType) || (storageKey == null || storageKey.isBlank())) {
                if (inlineBytes != null) {
                    return inlineBytes;
                }
                throw new CommonException(404, "KNOWLEDGE_OBJECT_EMPTY", "内联存储字节为空");
            }
            try {
                ResponseBytes<GetObjectResponse> resp = s3Client.getObjectAsBytes(
                        GetObjectRequest.builder().bucket(bucket).key(storageKey).build());
                return resp.asByteArray();
            } catch (Exception ex) {
                log.error("Failed to load object from Ceph S3 key={}: {}", storageKey, ex.getClass().getSimpleName());
                throw new CommonException(503, "KNOWLEDGE_STORAGE_UNAVAILABLE", "从对象存储读取文档或图片资产失败");
            }
        }

        private void putObject(String key, String contentType, byte[] bytes) {
            try {
                PutObjectRequest req = PutObjectRequest.builder()
                        .bucket(bucket)
                        .key(key)
                        .contentType(contentType == null || contentType.isBlank() ? "application/octet-stream" : contentType)
                        .contentLength((long) bytes.length)
                        .build();
                s3Client.putObject(req, RequestBody.fromBytes(bytes));
            } catch (Exception ex) {
                log.error("Failed to upload object to Ceph S3 key={}: {}", key, ex.getClass().getSimpleName());
                throw new CommonException(503, "KNOWLEDGE_STORAGE_UNAVAILABLE", "写入对象存储失败");
            }
        }

        @Override
        public void destroy() {
            s3Client.close();
        }
    }
}
