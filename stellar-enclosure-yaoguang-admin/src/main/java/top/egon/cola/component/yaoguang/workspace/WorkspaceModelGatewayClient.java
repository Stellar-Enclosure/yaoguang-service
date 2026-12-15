package top.egon.cola.component.yaoguang.workspace;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.stereotype.Component;
import top.egon.cola.component.common.core.exception.CommonException;
import top.egon.cola.component.yaoguang.admin.config.GatewayPersistenceContextComponent;
import top.egon.cola.component.yaoguang.admin.config.GatewayPersistenceProperties;
import top.egon.cola.component.yaoguang.admin.config.properties.KnowledgeModelClientProperties;
import top.egon.cola.component.yaoguang.admin.knowledge.domain.dto.KnowledgeModelPolicyDTO;
import top.egon.cola.component.yaoguang.admin.knowledge.service.KnowledgeModelClientService;
import top.egon.cola.component.yaoguang.workspace.storage.WorkspaceKnowledgeProperties;
import top.egon.cola.platform.tianquan.shoubing.contract.ServiceTokenContext;
import top.egon.cola.platform.tianquan.shoubing.starter.autoconfigure.IdpStarterProperties;
import top.egon.cola.platform.tianquan.shoubing.starter.client.IdpServiceOAuth2Client;
import top.egon.cola.platform.tianquan.shoubing.starter.client.IdpServiceTokenRequest;
import top.egon.cola.platform.tianquan.shoubing.starter.client.IdpTransportBindingRegistry;
import top.egon.cola.platform.tianquan.shoubing.starter.client.IdpTransportBindingVO;

import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Multi-tenant & Multimodal Yuheng LLM Gateway client for Yaoguang Workspace.
 *
 * <p>Executes M2M token acquisition in Yaoguang's deployment service context so ANY tenant's workspace
 * (control, test1, test2) can invoke Yuheng embeddings, chat completions, OpenAI Vision multimodal completions,
 * and cross-encoder reranking without violating Yaoguang's single service-client registration binding.
 */
@Slf4j
@Component("workspaceModelGatewayClient")
public class WorkspaceModelGatewayClient {

    private static final String MODEL_CLIENT_PROPERTIES_BEAN =
            "yaoguang.knowledge.model-client-top.egon.cola.component.yaoguang.admin.config.properties.KnowledgeModelClientProperties";
    private static final int MAX_TOKEN_CHARACTERS = 4_096;

    public record VisionImagePart(String mimeType, byte[] imageBytes) {
        public String toDataUri() {
            String mime = (mimeType == null || mimeType.isBlank()) ? "image/png" : mimeType;
            return "data:" + mime + ";base64," + Base64.getEncoder().encodeToString(imageBytes);
        }
    }

    public record RerankItem(int index, double relevanceScore) {}

    private final KnowledgeModelClientProperties modelClientProperties;
    private final WorkspaceKnowledgeProperties workspaceProperties;
    private final KnowledgeModelClientService legacyModelClientService;
    private final GatewayPersistenceContextComponent persistenceContext;
    private final ObjectMapper objectMapper;
    private final ObjectProvider<IdpServiceOAuth2Client> serviceClients;
    private final ObjectProvider<IdpTransportBindingRegistry> transportBindings;
    private final ObjectProvider<IdpStarterProperties> identities;
    private final ObjectProvider<GatewayPersistenceProperties> persistence;

    private volatile HttpClient httpClient;

    @Autowired
    public WorkspaceModelGatewayClient(
            @Qualifier(MODEL_CLIENT_PROPERTIES_BEAN) KnowledgeModelClientProperties modelClientProperties,
            @Qualifier(WorkspaceKnowledgeProperties.BEAN_NAME) WorkspaceKnowledgeProperties workspaceProperties,
            @Qualifier("knowledgeModelClientServiceImpl") KnowledgeModelClientService legacyModelClientService,
            @Qualifier("gatewayPersistenceContextComponent") GatewayPersistenceContextComponent persistenceContext,
            @Qualifier("jacksonObjectMapper") ObjectMapper objectMapper,
            @Qualifier("idpServiceOAuth2Client") ObjectProvider<IdpServiceOAuth2Client> serviceClients,
            @Qualifier("idpTransportBindingRegistry") ObjectProvider<IdpTransportBindingRegistry> transportBindings,
            @Qualifier("idpStarterProperties") ObjectProvider<IdpStarterProperties> identities,
            @Qualifier(GatewayPersistenceProperties.BEAN_NAME) ObjectProvider<GatewayPersistenceProperties> persistence) {
        this.modelClientProperties = modelClientProperties;
        this.workspaceProperties = workspaceProperties;
        this.legacyModelClientService = legacyModelClientService;
        this.persistenceContext = persistenceContext;
        this.objectMapper = objectMapper;
        this.serviceClients = serviceClients;
        this.transportBindings = transportBindings;
        this.identities = identities;
        this.persistence = persistence;
    }

    public List<Map<String, Object>> listPublishedModels() {
        try {
            return persistenceContext.callInInstallationService(legacyModelClientService::listPublishedModels);
        } catch (RuntimeException re) {
            throw re;
        } catch (Exception ex) {
            return List.of();
        }
    }

    public List<KnowledgeModelPolicyDTO> describeModels(List<String> modelKeys) {
        try {
            return persistenceContext.callInInstallationService(() -> legacyModelClientService.describeModels(modelKeys));
        } catch (RuntimeException re) {
            throw re;
        } catch (Exception ex) {
            throw new CommonException(503, "KNOWLEDGE_MODEL_UNAVAILABLE", "无法从玉衡模型网关查询模型策略");
        }
    }

    /**
     * Direct embedding call by model alias and dimensions (tenant-agnostic, safe across any shard).
     */
    public List<float[]> embedTexts(String embeddingModel, int expectedDimensions, List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return List.of();
        }
        String alias = StringUtils.trimToNull(embeddingModel);
        if (alias == null || expectedDimensions <= 0) {
            throw new CommonException(503, "KNOWLEDGE_MODEL_UNAVAILABLE", "知识库未绑定有效的嵌入模型或向量维度");
        }
        List<float[]> allVectors = new ArrayList<>(texts.size());
        int batchSize = 64;
        for (int offset = 0; offset < texts.size(); offset += batchSize) {
            List<String> batch = texts.subList(offset, Math.min(offset + batchSize, texts.size()));
            ObjectNode req = objectMapper.createObjectNode();
            req.put("model", alias);
            ArrayNode input = req.putArray("input");
            batch.forEach(input::add);
            req.put("encoding_format", "float");
            req.put("dimensions", expectedDimensions);
            JsonNode doc = postJson("v1/embeddings", req, "LOCAL_ONLY", alias);
            allVectors.addAll(parseAndValidateVectors(doc, batch.size(), expectedDimensions));
        }
        return allVectors;
    }

    /**
     * Text-only grounded chat generation via Yuheng /v1/chat/completions.
     */
    public String generateText(String chatModel, String egressPolicy, String prompt, int maxTokens) {
        return generateMultimodal(chatModel, egressPolicy, prompt, List.of(), maxTokens);
    }

    /**
     * OpenAI Vision compatible multimodal generation via Yuheng /v1/chat/completions.
     * When {@code images} is empty, sends standard plain-text content for universal LLM compatibility;
     * when {@code images} is non-empty, sends standard OpenAI multimodal content array
     * {@code [{type: "text", text: ...}, {type: "image_url", image_url: {url: "data:image/...;base64,..."}}]}.
     */
    public String generateMultimodal(
            String modelAlias,
            String egressPolicy,
            String textPrompt,
            List<VisionImagePart> images,
            int maxTokens) {
        String alias = StringUtils.trimToNull(modelAlias);
        if (alias == null) {
            throw new CommonException(503, "KNOWLEDGE_MODEL_UNAVAILABLE", "知识库未配置对话或视觉模型");
        }
        String safeEgress = (egressPolicy == null || egressPolicy.isBlank()) ? "LOCAL_ONLY" : egressPolicy;
        ObjectNode req = objectMapper.createObjectNode();
        req.put("model", alias);
        ArrayNode messages = req.putArray("messages");
        ObjectNode userMsg = messages.addObject();
        userMsg.put("role", "user");
        if (images == null || images.isEmpty()) {
            userMsg.put("content", textPrompt == null ? "" : textPrompt);
        } else {
            ArrayNode parts = userMsg.putArray("content");
            ObjectNode textPart = parts.addObject();
            textPart.put("type", "text");
            textPart.put("text", textPrompt == null ? "" : textPrompt);
            for (VisionImagePart img : images) {
                if (img == null || img.imageBytes() == null || img.imageBytes().length == 0) {
                    continue;
                }
                ObjectNode imgPart = parts.addObject();
                imgPart.put("type", "image_url");
                ObjectNode urlObj = imgPart.putObject("image_url");
                urlObj.put("url", img.toDataUri());
            }
        }
        req.put("max_tokens", Math.max(64, maxTokens));
        req.put("stream", false);

        JsonNode doc = postJson("v1/chat/completions", req, safeEgress, alias);
        JsonNode choices = doc == null ? null : doc.get("choices");
        if (choices == null || !choices.isArray() || choices.isEmpty()) {
            throw new CommonException(503, "KNOWLEDGE_MODEL_UNAVAILABLE", "模型网关未返回有效回答选项");
        }
        JsonNode contentNode = choices.get(0).path("message").path("content");
        String answer = contentNode.isTextual() ? contentNode.asText() : "";
        if (StringUtils.isBlank(answer)) {
            throw new CommonException(503, "KNOWLEDGE_MODEL_UNAVAILABLE", "模型网关返回内容为空");
        }
        return answer;
    }

    /**
     * Optional Cross-Encoder Rerank via /v1/rerank or configured rerankEndpoint.
     * Returns empty list on unconfigured or unavailable endpoint so Hybrid Search seamlessly falls back to RRF.
     */
    public List<RerankItem> tryRerank(String query, List<String> documents, int topN) {
        if (workspaceProperties == null || !workspaceProperties.isRerankEnabled()
                || documents == null || documents.size() <= 1 || StringUtils.isBlank(query)) {
            return List.of();
        }
        String model = StringUtils.trimToNull(workspaceProperties.getRerankModel());
        if (model == null) {
            return List.of();
        }
        try {
            ObjectNode req = objectMapper.createObjectNode();
            req.put("model", model);
            req.put("query", query);
            req.put("top_n", Math.min(topN, documents.size()));
            ArrayNode docsNode = req.putArray("documents");
            documents.forEach(docsNode::add);

            JsonNode resp;
            if (workspaceProperties.getRerankEndpoint() != null) {
                HttpRequest httpReq = HttpRequest.newBuilder(workspaceProperties.getRerankEndpoint())
                        .timeout(Duration.ofSeconds(15))
                        .header("Content-Type", "application/json")
                        .header("Accept", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(objectMapper.writeValueAsBytes(req)))
                        .build();
                HttpResponse<byte[]> raw = httpClient().send(httpReq, HttpResponse.BodyHandlers.ofByteArray());
                if (raw.statusCode() < 200 || raw.statusCode() >= 300) {
                    return List.of();
                }
                resp = objectMapper.readTree(raw.body());
            } else {
                resp = postJson("v1/rerank", req, "LOCAL_ONLY", model);
            }
            JsonNode results = resp.has("results") ? resp.get("results") : resp.get("data");
            if (results == null || !results.isArray()) {
                return List.of();
            }
            List<RerankItem> items = new ArrayList<>();
            for (JsonNode item : results) {
                int idx = item.path("index").asInt(-1);
                double score = item.has("relevance_score")
                        ? item.path("relevance_score").asDouble(0.0)
                        : item.path("score").asDouble(0.0);
                if (idx >= 0 && idx < documents.size()) {
                    items.add(new RerankItem(idx, score));
                }
            }
            items.sort(Comparator.comparingDouble(RerankItem::relevanceScore).reversed());
            return items;
        } catch (Exception ex) {
            log.debug("Reranker unavailable, gracefully falling back to RRF fusion: {}", ex.getMessage());
            return List.of();
        }
    }

    /**
     * Optional local CPU OCR endpoint call for LOCAL_ONLY KBs when an internal RapidOCR / PaddleOCR HTTP sidecar is configured.
     */
    public String tryLocalOcr(byte[] imageBytes, String mimeType) {
        if (workspaceProperties == null || workspaceProperties.getOcrEndpoint() == null
                || imageBytes == null || imageBytes.length == 0) {
            return "";
        }
        try {
            ObjectNode req = objectMapper.createObjectNode();
            req.put("image_base64", Base64.getEncoder().encodeToString(imageBytes));
            req.put("mime_type", mimeType == null ? "image/png" : mimeType);
            HttpRequest httpReq = HttpRequest.newBuilder(workspaceProperties.getOcrEndpoint())
                    .timeout(Duration.ofSeconds(20))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(objectMapper.writeValueAsBytes(req)))
                    .build();
            HttpResponse<byte[]> resp = httpClient().send(httpReq, HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() >= 200 && resp.statusCode() < 300 && resp.body() != null) {
                JsonNode root = objectMapper.readTree(resp.body());
                if (root.has("text")) {
                    return root.path("text").asText("");
                }
            }
        } catch (Exception ex) {
            log.debug("Local OCR endpoint call skipped/failed: {}", ex.getMessage());
        }
        return "";
    }

    protected JsonNode postJson(String pathSuffix, ObjectNode body, String egressPolicy, String alias) {
        try {
            return persistenceContext.callInInstallationService(() -> {
                byte[] payload = objectMapper.writeValueAsBytes(body);
                // Allow up to 7.5 MiB for multimodal vision requests (Yuheng supports up to 8 MiB)
                long reqCeiling = Math.max(responseCeiling(), 7_864_320L);
                if (payload.length > reqCeiling) {
                    throw new CommonException(422, "KNOWLEDGE_VALIDATION_FAILED", "多模态模型请求体超过网关大小上限");
                }
                HttpRequest request = buildAuthorizedBuilder(pathSuffix, "POST")
                        .header("Content-Type", "application/json")
                        .header("X-Egon-Llm-Egress-Policy", egressPolicy)
                        .POST(HttpRequest.BodyPublishers.ofByteArray(payload))
                        .build();
                HttpResponse<InputStream> response = httpClient().send(request, HttpResponse.BodyHandlers.ofInputStream());
                try (InputStream in = response.body()) {
                    if (response.statusCode() < 200 || response.statusCode() > 299) {
                        log.warn("Workspace model gateway rejected path={} alias={} status={}",
                                pathSuffix, alias, response.statusCode());
                        throw new CommonException(503, "KNOWLEDGE_MODEL_UNAVAILABLE", "模型网关拒绝或暂不可用 (HTTP " + response.statusCode() + ")");
                    }
                    long respCeiling = Math.max(responseCeiling(), 4_194_304L);
                    byte[] bytes = in.readNBytes((int) Math.min(respCeiling, Integer.MAX_VALUE - 1L) + 1);
                    if (bytes.length == 0 || bytes.length > respCeiling) {
                        throw new CommonException(503, "KNOWLEDGE_MODEL_UNAVAILABLE", "模型网关响应为空或超出上限");
                    }
                    JsonNode parsed = objectMapper.readTree(bytes);
                    if (parsed == null || !parsed.isObject()) {
                        throw new CommonException(503, "KNOWLEDGE_MODEL_UNAVAILABLE", "模型网关响应格式异常");
                    }
                    return parsed;
                }
            });
        } catch (CommonException ce) {
            throw ce;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new CommonException(503, "KNOWLEDGE_MODEL_UNAVAILABLE", "模型网关调用被中断");
        } catch (Exception ex) {
            log.warn("Workspace model gateway invocation failed path={} alias={} err={}",
                    pathSuffix, alias, ex.getClass().getSimpleName());
            throw new CommonException(503, "KNOWLEDGE_MODEL_UNAVAILABLE", "模型网关调用失败或不可达");
        }
    }

    private HttpRequest.Builder buildAuthorizedBuilder(String pathSuffix, String method) {
        URI canonical = resolveEndpoint(pathSuffix);
        if (modelClientProperties.getTokenMode() == KnowledgeModelClientProperties.TokenModeEnum.FILE) {
            return HttpRequest.newBuilder(canonical)
                    .timeout(readTimeout())
                    .header("Accept", "application/json")
                    .header("Authorization", "Bearer " + resolveFileToken());
        }
        modelClientProperties.requireUsable();
        if (serviceClients == null || transportBindings == null || identities == null
                || persistence == null || !"https".equalsIgnoreCase(canonical.getScheme())) {
            throw new CommonException(503, "KNOWLEDGE_MODEL_UNAVAILABLE", "受管模型网关身份组件未就绪");
        }
        var tenant = persistence.getObject();
        String identityTenant = tenant.getIdentityTenantId().toString();
        var identity = identities.getObject().getServiceClient();
        String registration = modelClientProperties.getServiceRegistrationId();
        if (!registration.equals(identity.registrationIdForTenant(identityTenant))) {
            throw new CommonException(503, "KNOWLEDGE_MODEL_UNAVAILABLE", "受管模型网关客户端注册不匹配");
        }
        Set<String> required = Set.of("GET".equalsIgnoreCase(method) ? "yuheng:llm:read" : "yuheng:llm:invoke");
        var tokenReq = new IdpServiceTokenRequest(
                registration,
                identity.getAppId(),
                modelClientProperties.getResourceUri(),
                ServiceTokenContext.TENANT,
                identityTenant,
                required);
        var client = serviceClients.getObject();
        var key = client.authorizationKey(tokenReq);
        URI issuer = URI.create(key.issuer());
        var bound = transportBindings.getObject().select(
                issuer, canonical, tokenReq.audience(), registration,
                IdpTransportBindingVO.Operation.RESOURCE, method).orElseThrow();
        OAuth2AccessToken token = client.authorizeBounded(tokenReq, issuer.toString(), readTimeout());
        if (token == null || token.getExpiresAt() == null || !token.getExpiresAt().isAfter(Instant.now())
                || token.getTokenValue() == null || token.getTokenValue().length() > MAX_TOKEN_CHARACTERS) {
            throw new CommonException(503, "KNOWLEDGE_MODEL_UNAVAILABLE", "受管模型网关访问令牌获取失败");
        }
        return HttpRequest.newBuilder(bound.physicalUri())
                .version(HttpClient.Version.HTTP_1_1)
                .timeout(readTimeout())
                .header("Accept", "application/json")
                .header("Authorization", "Bearer " + token.getTokenValue());
    }

    private URI resolveEndpoint(String pathSuffix) {
        String configured = StringUtils.trimToNull(modelClientProperties.getBaseUrl());
        if (configured == null) {
            throw new CommonException(503, "KNOWLEDGE_MODEL_UNAVAILABLE", "未配置玉衡模型网关地址");
        }
        try {
            URI base = new URI(configured);
            String root = StringUtils.removeEnd(StringUtils.trimToEmpty(base.getRawPath()), "/");
            String path = (root.isEmpty() ? "" : root) + "/" + pathSuffix;
            return new URI(base.getScheme(), null, base.getHost(), base.getPort(), path, null, null);
        } catch (Exception ex) {
            throw new CommonException(503, "KNOWLEDGE_MODEL_UNAVAILABLE", "玉衡模型网关地址配置非法");
        }
    }

    private String resolveFileToken() {
        String reference = StringUtils.trimToNull(modelClientProperties.getServiceTokenRef());
        if (reference == null || reference.contains("..")) {
            throw new CommonException(503, "KNOWLEDGE_MODEL_UNAVAILABLE", "未配置模型访问令牌文件");
        }
        try {
            Path absolute = Path.of(reference).toAbsolutePath().normalize();
            Path parent = absolute.getParent();
            String fileName = absolute.getFileName() == null ? null : absolute.getFileName().toString();
            if (parent == null || fileName == null) {
                throw new CommonException(503, "KNOWLEDGE_MODEL_UNAVAILABLE", "模型访问令牌文件路径非法");
            }
            Path root = parent.toRealPath();
            Path target = root.resolve(fileName).toRealPath();
            if (!target.startsWith(root) || !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                throw new CommonException(503, "KNOWLEDGE_MODEL_UNAVAILABLE", "模型访问令牌文件不合规");
            }
            String token = Files.readString(target, StandardCharsets.UTF_8).trim();
            if (token.isEmpty() || token.length() > MAX_TOKEN_CHARACTERS || token.indexOf('\n') >= 0) {
                throw new CommonException(503, "KNOWLEDGE_MODEL_UNAVAILABLE", "模型访问令牌格式异常");
            }
            return token;
        } catch (CommonException ce) {
            throw ce;
        } catch (Exception ex) {
            throw new CommonException(503, "KNOWLEDGE_MODEL_UNAVAILABLE", "无法读取模型访问令牌");
        }
    }

    private List<float[]> parseAndValidateVectors(JsonNode document, int expectedEntries, int expectedDimensions) {
        JsonNode data = document == null ? null : document.get("data");
        if (data == null || !data.isArray() || data.size() != expectedEntries) {
            throw new CommonException(503, "KNOWLEDGE_MODEL_UNAVAILABLE", "嵌入模型返回向量数量与请求不一致");
        }
        float[][] placed = new float[expectedEntries][];
        Set<Integer> seen = new HashSet<>();
        for (JsonNode entry : data) {
            int pos = entry.path("index").asInt(-1);
            JsonNode vec = entry.get("embedding");
            if (pos < 0 || pos >= expectedEntries || !seen.add(pos)
                    || vec == null || !vec.isArray() || vec.size() != expectedDimensions) {
                throw new CommonException(503, "KNOWLEDGE_MODEL_UNAVAILABLE", "嵌入模型返回向量维度不匹配");
            }
            float[] values = new float[expectedDimensions];
            boolean nonZero = false;
            for (int i = 0; i < expectedDimensions; i++) {
                JsonNode c = vec.get(i);
                if (c == null || !c.isNumber() || !Double.isFinite(c.asDouble())) {
                    throw new CommonException(503, "KNOWLEDGE_MODEL_UNAVAILABLE", "嵌入模型返回非法浮点值");
                }
                float f = (float) c.asDouble();
                if (!Float.isFinite(f)) {
                    throw new CommonException(503, "KNOWLEDGE_MODEL_UNAVAILABLE", "嵌入模型返回溢出浮点值");
                }
                nonZero |= f != 0f;
                values[i] = f;
            }
            if (!nonZero) {
                throw new CommonException(503, "KNOWLEDGE_MODEL_UNAVAILABLE", "嵌入模型返回全零退化向量");
            }
            placed[pos] = values;
        }
        List<float[]> out = new ArrayList<>(expectedEntries);
        for (int i = 0; i < expectedEntries; i++) {
            out.add(placed[i]);
        }
        return out;
    }

    private HttpClient httpClient() {
        HttpClient built = httpClient;
        if (built != null) {
            return built;
        }
        synchronized (this) {
            if (httpClient == null) {
                Duration connect = modelClientProperties.getConnectTimeout();
                httpClient = HttpClient.newBuilder()
                        .connectTimeout(connect == null || connect.isNegative() || connect.isZero() ? Duration.ofSeconds(5) : connect)
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build();
            }
            return httpClient;
        }
    }

    private Duration readTimeout() {
        Duration read = modelClientProperties.getReadTimeout();
        return (read == null || read.isNegative() || read.isZero()) ? Duration.ofSeconds(45) : read;
    }

    private long responseCeiling() {
        long c = modelClientProperties.getMaxResponseBytes();
        return c > 0 ? c : 2_097_152L;
    }
}
