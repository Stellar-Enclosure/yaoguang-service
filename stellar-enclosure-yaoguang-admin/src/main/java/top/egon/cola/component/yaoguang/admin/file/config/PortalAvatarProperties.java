package top.egon.cola.component.yaoguang.admin.file.config;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.net.URI;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties(prefix = "yaoguang.portal-avatar", ignoreUnknownFields = false)
public record PortalAvatarProperties(
        boolean enabled,
        @NotNull URI resource,
        @NotNull URI issuer,
        @NotBlank @Pattern(regexp = "[1-9][0-9]{0,18}") String tenantId,
        @NotNull URI s3Endpoint,
        @NotBlank String s3Region,
        @NotBlank String s3Bucket,
        @NotBlank String s3AccessKeyId,
        @NotBlank String s3SecretAccessKey) {

    public static final String PATH = "/api/v1/portal/files/avatar";
    public static final String INGRESS_APP_CODE = "portal";
    public static final String INGRESS_PATH = "/portal" + PATH;
    public static final String FILE_ID_PATTERN = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";
    public static final int MAX_BYTES = 2 * 1024 * 1024;
    public static final String BEAN_NAME = "yaoguang.portal-avatar-top.egon.cola.component.yaoguang.admin.file.config.PortalAvatarProperties";

    public PortalAvatarProperties {
        if (enabled && (!isHttps(resource) || !isHttps(issuer) || !isHttps(s3Endpoint)
                || !issuer.getPath().endsWith("/tenants/" + tenantId)
                || !s3Endpoint.getPath().isEmpty() && !"/".equals(s3Endpoint.getPath()))) {
            throw new IllegalArgumentException("YAOGUANG_PORTAL_AVATAR_BINDING_INVALID");
        }
    }

    private static boolean isHttps(URI uri) {
        return uri != null && "https".equals(uri.getScheme()) && uri.getHost() != null
                && uri.getUserInfo() == null && uri.getQuery() == null && uri.getFragment() == null
                && uri.equals(uri.normalize());
    }

    public URI legacyAvatarDirectory() {
        return resource.resolve(PATH + "/");
    }

    @Override
    public String toString() {
        return "PortalAvatarProperties[enabled=" + enabled + ", resource=" + resource + ", s3Bucket=" + s3Bucket + "]";
    }
}
