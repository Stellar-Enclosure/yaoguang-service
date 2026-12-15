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
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Resolves a verified {@link YaoguangTianquanActor} (including RBAC3 compiled data scopes)
 * from an opaque Tianquan session bearer token.
 */
public interface YaoguangTianquanActorResolver {
    YaoguangTianquanActor requireActor(HttpServletRequest request);

    default YaoguangTianquanActor resolveByToken(String rawBearerToken) {
        return null;
    }

    default Map<String, Object> fetchAclPrincipals(String rawBearerToken) {
        return Map.of("orgs", List.of(), "depts", List.of(), "roles", List.of(), "users", List.of());
    }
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
        return resolveByToken(token);
    }

    @Override
    public YaoguangTianquanActor resolveByToken(String token) {
        if (token == null || token.isBlank()) {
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

    @Override
    @SuppressWarnings("unchecked")
    public Map<String, Object> fetchAclPrincipals(String rawBearerToken) {
        if (rawBearerToken == null || rawBearerToken.isBlank()) {
            return Map.of("orgs", List.of(), "depts", List.of(), "roles", List.of(), "users", List.of());
        }
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(tianquanBaseUrl + "/api/v1/tianquan/me/acl-principals"))
                    .timeout(Duration.ofSeconds(3))
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + rawBearerToken)
                    .header(HttpHeaders.ACCEPT, "application/json")
                    .GET()
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                Map<String, Object> env = objectMapper.readValue(resp.body(), new TypeReference<>() {});
                if (env.get("data") instanceof Map<?, ?> data) {
                    return (Map<String, Object>) data;
                }
            }
        } catch (Exception ex) {
            log.warn("Failed to load ACL principals from Tianquan: {}", ex.getMessage());
        }
        return Map.of("orgs", List.of(), "depts", List.of(), "roles", List.of(), "users", List.of());
    }

    @SuppressWarnings("unchecked")
    private YaoguangTianquanActor fetchFromTianquan(String token) {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(tianquanBaseUrl + "/api/v1/tianquan/me/data-scope?appCode=yaoguang"))
                    .timeout(Duration.ofSeconds(3))
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                    .header(HttpHeaders.ACCEPT, "application/json")
                    .GET()
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() == 404) {
                // Graceful fallback to legacy /me/permissions while Tianquan rolls out
                req = HttpRequest.newBuilder()
                        .uri(URI.create(tianquanBaseUrl + "/api/v1/tianquan/me/permissions"))
                        .timeout(Duration.ofSeconds(3))
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .header(HttpHeaders.ACCEPT, "application/json")
                        .GET()
                        .build();
                resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            }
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
            String tenantCode = str(data.get("tenantCode"));
            boolean superAdmin = Boolean.TRUE.equals(data.get("superAdmin"));
            Long userId = toLong(data.get("userId"));
            Long staffId = toLong(data.get("staffId"));
            String username = str(data.get("username"));
            String realName = str(data.get("realName"));
            if (realName.isEmpty()) realName = username;
            Long orgId = toLong(data.get("orgId"));
            Long deptId = toLong(data.get("deptId"));

            List<Long> extraDeptIds = toLongList(data.get("extraDeptIds"));
            List<Long> ancestorOrgIds = toLongList(data.get("ancestorOrgIds"));
            List<Long> ancestorDeptIds = toLongList(data.get("ancestorDeptIds"));
            Set<String> roleCodes = toStringSet(data.get("roleCodes"));
            Set<String> apps = toStringSet(data.get("subscribedApps"));
            Set<String> pageCodes = toStringSet(data.get("pageCodes"));
            Set<String> actionCodes = toStringSet(data.get("actionCodes"));
            Map<String, YaoguangTianquanActor.CompiledDataScope> menuScopes = toScopeMap(data.get("menuScopes"));
            Map<String, YaoguangTianquanActor.CompiledDataScope> actionScopes = toScopeMap(data.get("actionScopes"));

            return new YaoguangTianquanActor(
                    tenantId, tenantCode, superAdmin, userId, staffId, username, realName,
                    orgId, deptId, extraDeptIds, ancestorOrgIds, ancestorDeptIds,
                    roleCodes, apps, pageCodes, actionCodes, menuScopes, actionScopes);
        } catch (YaoguangTianquanSessionException ex) {
            throw ex;
        } catch (Exception ex) {
            log.warn("Failed to verify bearer token with Tianquan at {}: {}", tianquanBaseUrl, ex.getMessage());
            throw YaoguangTianquanSessionException.unauthorized("天权身份校验服务暂不可用");
        }
    }

    private static String str(Object v) {
        return v == null ? "" : String.valueOf(v).trim();
    }

    private static Long toLong(Object v) {
        if (v instanceof Number n) return n.longValue();
        if (v != null) {
            try { return Long.parseLong(String.valueOf(v).trim()); } catch (NumberFormatException ignored) { return null; }
        }
        return null;
    }

    private static List<Long> toLongList(Object raw) {
        if (!(raw instanceof Collection<?> col)) return List.of();
        List<Long> out = new ArrayList<>();
        for (Object item : col) {
            Long id = toLong(item);
            if (id != null) out.add(id);
        }
        return List.copyOf(out);
    }

    private static Set<String> toStringSet(Object raw) {
        if (!(raw instanceof Collection<?> col)) return Set.of();
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (Object item : col) {
            String s = str(item);
            if (!s.isEmpty()) out.add(s);
        }
        return Set.copyOf(out);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, YaoguangTianquanActor.CompiledDataScope> toScopeMap(Object raw) {
        if (!(raw instanceof Map<?, ?> map)) return Map.of();
        Map<String, YaoguangTianquanActor.CompiledDataScope> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            String key = str(entry.getKey());
            if (key.isEmpty() || !(entry.getValue() instanceof Map<?, ?> v)) continue;
            Map<String, Object> vm = (Map<String, Object>) v;
            out.put(key, new YaoguangTianquanActor.CompiledDataScope(
                    str(vm.get("scope")).isEmpty() ? "SELF" : str(vm.get("scope")),
                    Boolean.TRUE.equals(vm.get("all")),
                    Boolean.TRUE.equals(vm.get("selfOnly")),
                    toLongList(vm.get("orgIds")),
                    toLongList(vm.get("deptIds"))));
        }
        return Map.copyOf(out);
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
