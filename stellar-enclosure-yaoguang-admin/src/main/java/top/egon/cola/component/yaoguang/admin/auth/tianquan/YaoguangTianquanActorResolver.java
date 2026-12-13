package top.egon.cola.component.yaoguang.admin.auth.tianquan;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Resolves a verified {@link YaoguangTianquanActor} from an opaque Tianquan session bearer token.
 */
public interface YaoguangTianquanActorResolver {
    YaoguangTianquanActor requireActor(HttpServletRequest request);
}

@Slf4j
@Component("yaoguangTianquanActorResolver")
class TianquanHttpYaoguangActorResolver implements YaoguangTianquanActorResolver {

    private static final long CACHE_TTL_MS = 5_000L;

    private final String tianquanBaseUrl;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final ConcurrentHashMap<String, CachedActor> cache = new ConcurrentHashMap<>();

    TianquanHttpYaoguangActorResolver(
            @Value("${yaoguang.tianquan.base-url:${TIANQUAN_SERVICE_BASE_URL:http://tianquan-service.ziwei-test.svc.cluster.local:18120}}")
            String tianquanBaseUrl) {
        this.tianquanBaseUrl = tianquanBaseUrl == null ? "" : tianquanBaseUrl.replaceAll("/+$", "");
        this.objectMapper = new ObjectMapper();
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .build();
    }

    @Override
    public YaoguangTianquanActor requireActor(HttpServletRequest request) {
        String authHeader = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (authHeader == null || !authHeader.regionMatches(true, 0, "Bearer ", 0, 7)) {
            throw YaoguangTianquanSessionException.unauthorized("请先登录星垣工作台后再访问知识库与 Wiki");
        }
        String token = authHeader.substring(7).trim();
        if (token.isEmpty()) {
            throw YaoguangTianquanSessionException.unauthorized("无效的访问令牌");
        }

        String key = sha256(token);
        CachedActor cached = cache.get(key);
        long now = System.currentTimeMillis();
        if (cached != null && cached.expiresAtMs > now) {
            return cached.actor;
        }

        YaoguangTianquanActor resolved = fetchFromTianquan(token);
        if (cache.size() > 512) {
            cache.clear();
        }
        cache.put(key, new CachedActor(resolved, now + CACHE_TTL_MS));
        return resolved;
    }

    @SuppressWarnings("unchecked")
    private YaoguangTianquanActor fetchFromTianquan(String token) {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(tianquanBaseUrl + "/api/v1/tianquan/me/permissions"))
                    .timeout(Duration.ofSeconds(3))
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                    .header(HttpHeaders.ACCEPT, "application/json")
                    .GET()
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() == 401) {
                throw YaoguangTianquanSessionException.unauthorized("登录会话已失效，请重新登录");
            }
            if (resp.statusCode() == 403) {
                throw YaoguangTianquanSessionException.forbidden("当前账号无权访问知识库与 Wiki");
            }
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                log.warn("Tianquan token verification returned HTTP {}", resp.statusCode());
                throw YaoguangTianquanSessionException.unauthorized("天权身份校验失败 (HTTP " + resp.statusCode() + ")");
            }
            Map<String, Object> envelope = objectMapper.readValue(resp.body(), new TypeReference<>() {});
            Object dataObj = envelope.get("data");
            if (!(dataObj instanceof Map<?, ?> rawData)) {
                throw YaoguangTianquanSessionException.unauthorized("天权身份信息格式无效");
            }
            Map<String, Object> data = (Map<String, Object>) rawData;
            long tenantId = data.get("tenantId") instanceof Number n ? n.longValue() : 0L;
            if (tenantId <= 0) {
                throw YaoguangTianquanSessionException.unauthorized("未能解析当前租户身份");
            }
            String tenantCode = data.get("tenantCode") == null ? "" : String.valueOf(data.get("tenantCode"));
            boolean superAdmin = Boolean.TRUE.equals(data.get("superAdmin"));
            Long userId = data.get("userId") instanceof Number n ? n.longValue() : null;
            String username = data.get("username") == null ? "" : String.valueOf(data.get("username"));
            LinkedHashSet<String> apps = new LinkedHashSet<>();
            if (data.get("subscribedApps") instanceof Collection<?> rawApps) {
                for (Object item : rawApps) {
                    if (item != null && !String.valueOf(item).isBlank()) {
                        apps.add(String.valueOf(item).trim());
                    }
                }
            }
            return new YaoguangTianquanActor(tenantId, tenantCode, superAdmin, userId, username, apps);
        } catch (YaoguangTianquanSessionException ex) {
            throw ex;
        } catch (Exception ex) {
            log.warn("Failed to verify bearer token with Tianquan at {}: {}", tianquanBaseUrl, ex.getMessage());
            throw YaoguangTianquanSessionException.unauthorized("天权身份校验服务暂不可用");
        }
    }

    private static String sha256(String raw) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return Base64.getEncoder().encodeToString(md.digest(raw.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            return String.valueOf(raw.hashCode());
        }
    }

    private record CachedActor(YaoguangTianquanActor actor, long expiresAtMs) {}
}
