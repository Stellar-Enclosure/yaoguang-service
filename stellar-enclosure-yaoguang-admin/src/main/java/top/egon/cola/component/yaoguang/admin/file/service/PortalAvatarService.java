package top.egon.cola.component.yaoguang.admin.file.service;

import static top.egon.cola.component.yaoguang.admin.file.config.PortalAvatarProperties.MAX_BYTES;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.multipart.MultipartFile;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import top.egon.cola.component.common.core.exception.CommonException;
import top.egon.cola.component.yaoguang.admin.file.config.PortalAvatarProperties;
import top.egon.cola.component.yaoguang.admin.file.domain.bo.PortalAvatarContentBO;
import top.egon.cola.component.yaoguang.admin.file.domain.bo.PortalAvatarReceiptBO;
import top.egon.cola.component.yaoguang.admin.file.domain.po.PortalAvatarPO;
import top.egon.cola.component.yaoguang.admin.file.repository.PortalAvatarRepository;
import top.egon.cola.platform.tianquan.shoubing.contract.IdentityPrincipal;

@Slf4j
@Validated
@Service("portalAvatarService")
@RequiredArgsConstructor(onConstructor_ = @Autowired)
@ConditionalOnProperty(prefix = "yaoguang.portal-avatar", name = "enabled", havingValue = "true")
public class PortalAvatarService {
    private static final long MAX_PIXELS = 64_000_000;
    private static final Map<String, String> CONTENT_TYPES = Map.of(
            "png", "image/png", "jpeg", "image/jpeg", "gif", "image/gif");

    @Qualifier(PortalAvatarProperties.BEAN_NAME)
    private final PortalAvatarProperties properties;

    @Qualifier("portalAvatarRepository")
    private final PortalAvatarRepository repository;

    @Qualifier("portalAvatarS3Client")
    private final S3Client s3;

    public PortalAvatarReceiptBO upload(@NotNull IdentityPrincipal identity, @NotNull MultipartFile file,
            @NotNull URI publicAvatarDirectory) {
        byte[] bytes = uploadedBytes(file);
        String contentType = imageContentType(bytes);
        String fileId = UUID.randomUUID().toString();
        String objectKey = "yaoguang/portal-avatar/" + identity.tenantId() + "/" + fileId;
        String fileName = cleanFileName(file.getOriginalFilename());
        String sha256 = sha256(bytes);
        PortalAvatarPO row = PortalAvatarPO.builder()
                .fileId(fileId)
                .identityTenantId(Long.parseLong(identity.tenantId()))
                .ownerSubject(identity.subject())
                .fileName(fileName)
                .contentType(contentType)
                .sizeBytes((long) bytes.length)
                .objectKey(objectKey)
                .contentSha256(sha256)
                .build();

        try {
            s3.putObject(request -> request.bucket(properties.s3Bucket()).key(objectKey)
                    .contentType(contentType).metadata(Map.of("sha256", sha256)), RequestBody.fromBytes(bytes));
        } catch (SdkException failure) {
            log.warn("Portal avatar S3 upload failed: fileId={}, cause={}", fileId, failure.getClass().getSimpleName());
            throw unavailable();
        }

        boolean written;
        try {
            written = repository.saveAvatar(row);
        } catch (DataIntegrityViolationException failure) {
            removeUnreferenced(fileId, objectKey);
            throw unavailable();
        } catch (RuntimeException failure) {
            // The database commit outcome can be unknown. Preserve an object that a committed row may reference.
            log.error("Portal avatar metadata write could not be confirmed: fileId={}, cause={}",
                    fileId, failure.getClass().getSimpleName());
            throw unavailable();
        }
        if (!written) {
            removeUnreferenced(fileId, objectKey);
            throw unavailable();
        }
        String url = publicAvatarDirectory.resolve(fileId).toASCIIString();
        return new PortalAvatarReceiptBO(fileId, url, fileName, contentType, bytes.length);
    }

    public PortalAvatarContentBO download(@NotNull IdentityPrincipal identity,
            @NotNull @Pattern(regexp = PortalAvatarProperties.FILE_ID_PATTERN) String fileId) {
        PortalAvatarPO row = repository.findOwned(Long.parseLong(identity.tenantId()), identity.subject(), fileId);
        if (row == null) {
            throw new CommonException(404, "PORTAL_AVATAR_NOT_FOUND", "未找到头像文件");
        }

        try (var object = s3.getObject(request -> request.bucket(properties.s3Bucket()).key(row.getObjectKey()))) {
            if (!row.getSizeBytes().equals(object.response().contentLength())) {
                object.abort();
                throw unavailable();
            }
            byte[] bytes = object.readNBytes(row.getSizeBytes().intValue() + 1);
            if (bytes.length != row.getSizeBytes() || !row.getContentSha256().equals(sha256(bytes))) {
                log.warn("Portal avatar object did not match its metadata: fileId={}", fileId);
                throw unavailable();
            }
            return new PortalAvatarContentBO(row.getContentType(), bytes);
        } catch (SdkException | IOException failure) {
            log.warn("Portal avatar object could not be read: fileId={}, cause={}", fileId, failure.getClass().getSimpleName());
            throw unavailable();
        }
    }

    private void removeUnreferenced(String fileId, String objectKey) {
        try {
            s3.deleteObject(request -> request.bucket(properties.s3Bucket()).key(objectKey));
        } catch (SdkException failure) {
            log.warn("Portal avatar unreferenced object could not be cleaned up: fileId={}, cause={}",
                    fileId, failure.getClass().getSimpleName());
        }
    }

    private static byte[] uploadedBytes(MultipartFile file) {
        if (file.getSize() > MAX_BYTES) {
            throw tooLarge();
        }
        try (var stream = file.getInputStream()) {
            byte[] bytes = stream.readNBytes(MAX_BYTES + 1);
            if (bytes.length > MAX_BYTES) {
                throw tooLarge();
            }
            if (bytes.length == 0) {
                throw invalidImage();
            }
            return bytes;
        } catch (IOException failure) {
            throw invalidImage();
        }
    }

    private static String imageContentType(byte[] bytes) {
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) {
                throw invalidImage();
            }
            var reader = readers.next();
            try {
                String contentType = CONTENT_TYPES.get(reader.getFormatName().toLowerCase(Locale.ROOT));
                if (contentType == null) {
                    throw invalidImage();
                }
                reader.setInput(input, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (width < 1 || height < 1 || (long) width * height > MAX_PIXELS) {
                    throw new CommonException(422, "PORTAL_AVATAR_DIMENSIONS_TOO_LARGE", "头像尺寸过大，请缩小图片后重试");
                }
                return contentType;
            } finally {
                reader.dispose();
            }
        } catch (IOException | IllegalArgumentException failure) {
            throw invalidImage();
        }
    }

    private static String cleanFileName(String filename) {
        if (filename == null) {
            return "avatar";
        }
        String name = filename.replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1).replaceAll("\\p{Cntrl}", "").strip();
        if (name.length() <= 255) {
            return name.isEmpty() ? "avatar" : name;
        }
        return name.substring(0, Character.isHighSurrogate(name.charAt(254)) ? 254 : 255);
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static CommonException tooLarge() {
        return new CommonException(413, "PORTAL_AVATAR_TOO_LARGE", "头像文件不能超过 2 MB");
    }

    private static CommonException invalidImage() {
        return new CommonException(422, "PORTAL_AVATAR_INVALID_IMAGE", "请选择有效的 PNG、JPEG 或 GIF 图片");
    }

    private static CommonException unavailable() {
        return new CommonException(503, "PORTAL_AVATAR_UNAVAILABLE", "头像存储暂不可用，请稍后重试");
    }
}
