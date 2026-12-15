package top.egon.cola.component.yaoguang.workspace.worker;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import top.egon.cola.component.common.core.exception.CommonException;
import top.egon.cola.component.common.id.snowflake.SnowflakeIdGenerator;
import top.egon.cola.component.yaoguang.admin.config.GatewayPersistenceContextComponent;
import top.egon.cola.component.yaoguang.workspace.WorkspaceModelGatewayClient;
import top.egon.cola.component.yaoguang.workspace.WorkspaceTenantResolver;
import top.egon.cola.component.yaoguang.workspace.chunk.SmartFormatChunker;
import top.egon.cola.component.yaoguang.workspace.chunk.SmartFormatChunker.ChunkingOptions;
import top.egon.cola.component.yaoguang.workspace.chunk.SmartFormatChunker.ContextMeta;
import top.egon.cola.component.yaoguang.workspace.chunk.SmartFormatChunker.InputSegment;
import top.egon.cola.component.yaoguang.workspace.chunk.SmartFormatChunker.ProducedChunk;
import top.egon.cola.component.yaoguang.workspace.multimodal.MultimodalDocumentParser;
import top.egon.cola.component.yaoguang.workspace.multimodal.MultimodalDocumentParser.ExtractedAsset;
import top.egon.cola.component.yaoguang.workspace.multimodal.MultimodalDocumentParser.ExtractedTextBlock;
import top.egon.cola.component.yaoguang.workspace.multimodal.MultimodalDocumentParser.ParseOutcome;
import top.egon.cola.component.yaoguang.workspace.multimodal.VisionSemanticExtractor;
import top.egon.cola.component.yaoguang.workspace.multimodal.VisionSemanticExtractor.VisionSemantics;
import top.egon.cola.component.yaoguang.workspace.storage.KnowledgeObjectStorage;
import top.egon.cola.component.yaoguang.workspace.storage.KnowledgeObjectStorage.StoredObject;
import top.egon.cola.component.yaoguang.workspace.storage.WorkspaceKnowledgeProperties;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import top.egon.cola.component.yaoguang.workspace.search.KnowledgeLexicalTokenizer;

/**
 * Multi-tenant & Multimodal document ingestion orchestrator and worker.
 *
 * <p>Handles atomic staging of raw documents into Ceph RGW S3 (or INLINE fallback) and executes the
 * 5-stage multimodal indexing pipeline ({@code EXTRACT -> VISION_EXTRACT -> CHUNK -> EMBED -> INDEX -> DONE})
 * under the owning tenant's shard context ({@code actor.tenantId()} for private KBs, {@code controlTenantId}
 * for official {@code PLATFORM_PUBLIC} KBs).
 */
@Slf4j
@Service("workspaceMultimodalIngestionService")
public class WorkspaceMultimodalIngestionService {

    private static final Pattern INLINE_ASSET_LINK =
            Pattern.compile("/api/v1/yuheng/admin/workspace/assets/([0-9]+)/content|yg-asset://([0-9]+)");

    public record EnqueueRequest(
            long tenantId,
            long kbId,
            String actorId,
            Long existingDocumentId,
            Long expectedDocumentRevision,
            String fileName,
            String mediaType,
            byte[] contentBytes,
            String title,
            String sourceType,
            Long folderId,
            Long categoryId,
            List<String> tags,
            boolean ragEnabled,
            String accessMode,
            Long orgId,
            Long deptId,
            String chunkStrategyOverride,
            Integer chunkSizeOverride,
            Integer chunkOverlapOverride,
            String idempotencyKey
    ) {}

    public record EnqueueReceipt(
            String documentId,
            String revisionId,
            String jobId,
            String status,
            String title,
            String sourceType
    ) {}

    private final DataSource dataSource;
    private final PlatformTransactionManager transactionManager;
    private final GatewayPersistenceContextComponent persistenceContext;
    private final WorkspaceTenantResolver tenantResolver;
    private final WorkspaceKnowledgeProperties workspaceProperties;
    private final KnowledgeObjectStorage objectStorage;
    private final MultimodalDocumentParser documentParser;
    private final VisionSemanticExtractor visionExtractor;
    private final SmartFormatChunker smartChunker;
    private final KnowledgeLexicalTokenizer lexicalTokenizer;
    private final WorkspaceModelGatewayClient modelGatewayClient;
    private final ObjectMapper objectMapper;
    private final boolean knowledgeEnabled;

    private final Set<Long> activeTenants = ConcurrentHashMap.newKeySet();
    private final Set<Long> runningJobIds = ConcurrentHashMap.newKeySet();
    private final ExecutorService executor = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "yaoguang-multimodal-ingest");
        t.setDaemon(true);
        return t;
    });

    public WorkspaceMultimodalIngestionService(
            DataSource dataSource,
            @Qualifier("gatewayTransactionManager") PlatformTransactionManager transactionManager,
            @Qualifier("gatewayPersistenceContextComponent") GatewayPersistenceContextComponent persistenceContext,
            WorkspaceTenantResolver tenantResolver,
            @Qualifier(WorkspaceKnowledgeProperties.BEAN_NAME) WorkspaceKnowledgeProperties workspaceProperties,
            @Qualifier("knowledgeObjectStorage") KnowledgeObjectStorage objectStorage,
            MultimodalDocumentParser documentParser,
            VisionSemanticExtractor visionExtractor,
            SmartFormatChunker smartChunker,
            KnowledgeLexicalTokenizer lexicalTokenizer,
            WorkspaceModelGatewayClient modelGatewayClient,
            @Qualifier("jacksonObjectMapper") ObjectMapper objectMapper,
            @Value("${yaoguang.knowledge.enabled:false}") boolean knowledgeEnabled) {
        this.dataSource = dataSource;
        this.transactionManager = transactionManager;
        this.persistenceContext = persistenceContext;
        this.tenantResolver = tenantResolver;
        this.workspaceProperties = workspaceProperties;
        this.objectStorage = objectStorage;
        this.documentParser = documentParser;
        this.visionExtractor = visionExtractor;
        this.smartChunker = smartChunker;
        this.lexicalTokenizer = lexicalTokenizer;
        this.modelGatewayClient = modelGatewayClient;
        this.objectMapper = objectMapper;
        this.knowledgeEnabled = knowledgeEnabled;
        this.activeTenants.add(tenantResolver.controlTenantId());
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }

    public void registerActiveTenant(long tenantId) {
        if (tenantId > 0L) {
            activeTenants.add(tenantId);
        }
    }

    private JdbcTemplate jdbc() {
        return new JdbcTemplate(dataSource);
    }

    /**
     * Stages a file, standalone image, online text/Markdown, or QA_PAIR entry into S3/INLINE object storage,
     * commits document + staging revision + DOCUMENT_INGEST job in the owning tenant shard, and triggers
     * immediate background multimodal ingestion after commit.
     */
    public EnqueueReceipt enqueueIngestion(EnqueueRequest req) {
        if (req.contentBytes() == null || req.contentBytes().length == 0) {
            throw new CommonException(422, "KNOWLEDGE_VALIDATION_FAILED", "文档或图片内容不能为空");
        }
        long maxBytes = workspaceProperties.getMaxUploadBytes() > 0
                ? workspaceProperties.getMaxUploadBytes()
                : 104_857_600L;
        if (req.contentBytes().length > maxBytes) {
            throw new CommonException(413, "KNOWLEDGE_PAYLOAD_TOO_LARGE",
                    "上传文件超过单文件大小上限 (" + (maxBytes / (1024 * 1024)) + " MiB)");
        }
        String canonicalMedia = MultimodalDocumentParser.resolveCanonicalMediaType(req.fileName(), req.mediaType());
        String contentHash = MultimodalDocumentParser.sha256Hex(req.contentBytes());
        registerActiveTenant(req.tenantId());

        JdbcTemplate jdbc = jdbc();
        List<Map<String, Object>> kbRows = jdbc.queryForList(
                "SELECT id, embedding_space_id, dimensions, chunk_strategy, chunk_size, chunk_overlap "
                        + "FROM yaoguang_knowledge_base WHERE tenant_id = ? AND id = ? AND deleted_at IS NULL",
                req.tenantId(), req.kbId());
        if (kbRows.isEmpty()) {
            throw new CommonException(404, "KNOWLEDGE_RESOURCE_NOT_FOUND", "知识库不存在");
        }
        Map<String, Object> kb = kbRows.getFirst();
        String embeddingSpaceId = String.valueOf(kb.get("embedding_space_id"));
        int dimensions = ((Number) kb.get("dimensions")).intValue();
        String strategy = (req.chunkStrategyOverride() != null && !req.chunkStrategyOverride().isBlank())
                ? SmartFormatChunker.normalizeStrategy(req.chunkStrategyOverride())
                : SmartFormatChunker.normalizeStrategy(str(kb.get("chunk_strategy")));
        int chunkSize = req.chunkSizeOverride() != null
                ? req.chunkSizeOverride()
                : toInt(kb.get("chunk_size"), 800);
        int chunkOverlap = req.chunkOverlapOverride() != null
                ? req.chunkOverlapOverride()
                : toInt(kb.get("chunk_overlap"), 120);
        ChunkingOptions chunkOpts = ChunkingOptions.normalized(strategy, chunkSize, chunkOverlap);

        long revisionId = nextId();
        StoredObject stored = objectStorage.putRevision(
                req.tenantId(), req.kbId(), revisionId, req.fileName(), canonicalMedia, contentHash, req.contentBytes());

        EnqueueReceipt receipt = new TransactionTemplate(transactionManager).execute(status -> {
            Timestamp now = Timestamp.from(Instant.now());
            long docId;
            if (req.existingDocumentId() != null && req.existingDocumentId() > 0L) {
                docId = req.existingDocumentId();
                List<Map<String, Object>> existingDoc = jdbc.queryForList(
                        "SELECT id, revision FROM yaoguang_knowledge_document WHERE tenant_id = ? AND kb_id = ? AND id = ? AND deleted_at IS NULL",
                        req.tenantId(), req.kbId(), docId);
                if (existingDoc.isEmpty()) {
                    throw new CommonException(404, "KNOWLEDGE_RESOURCE_NOT_FOUND", "目标知识文档不存在");
                }
                if (req.expectedDocumentRevision() != null) {
                    long currentRev = ((Number) existingDoc.getFirst().get("revision")).longValue();
                    if (currentRev != req.expectedDocumentRevision()) {
                        throw new CommonException(409, "KNOWLEDGE_REVISION_CONFLICT", "文档版本已变更，请刷新后重试");
                    }
                }
            } else {
                docId = nextId();
                jdbc.update(
                        "INSERT INTO yaoguang_knowledge_document ("
                                + "id, tenant_id, org_id, dept_id, create_user_id, create_time, update_user_id, update_time, version, "
                                + "kb_id, file_name, title, source_type, folder_id, category_id, tags, rag_enabled, access_mode, "
                                + "chunk_strategy, asset_count, revision) "
                                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, 1)",
                        docId, req.tenantId(), safeOrg(req.orgId()), safeOrg(req.deptId()),
                        req.actorId(), now, req.actorId(), now,
                        req.kbId(), req.fileName(), req.title(), req.sourceType(), req.folderId(), req.categoryId(),
                        toJson(req.tags() == null ? List.of() : req.tags()), req.ragEnabled(), req.accessMode(),
                        chunkOpts.strategy());
            }

            Map<String, Object> chunkConfigMap = new LinkedHashMap<>();
            chunkConfigMap.put("strategy", chunkOpts.strategy());
            chunkConfigMap.put("chunkSize", chunkOpts.chunkSize());
            chunkConfigMap.put("overlap", chunkOpts.chunkOverlap());
            chunkConfigMap.put("maxChunks", 9999);

            jdbc.update(
                    "INSERT INTO yaoguang_knowledge_revision ("
                            + "id, tenant_id, org_id, dept_id, create_user_id, create_time, update_user_id, update_time, version, "
                            + "kb_id, document_id, file_name, media_type, storage_type, storage_key, raw_bytes, byte_count, "
                            + "content_hash, embedding_space_id, dimensions, chunking_config, status, chunk_count, revision) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'STAGING', 0, 1)",
                    revisionId, req.tenantId(), safeOrg(req.orgId()), safeOrg(req.deptId()),
                    req.actorId(), now, req.actorId(), now,
                    req.kbId(), docId, req.fileName(), canonicalMedia,
                    stored.storageType(), stored.storageKey(), stored.inlineBytes(), stored.byteSize(),
                    contentHash, embeddingSpaceId, dimensions, toJson(chunkConfigMap));

            long jobId = nextId();
            String safeIdem = normalizeIdemKey(req.idempotencyKey());
            Map<String, Object> payload = Map.of(
                    "revisionId", String.valueOf(revisionId),
                    "documentId", String.valueOf(docId),
                    "pipeline", "MULTIMODAL_V2");

            jdbc.update(
                    "INSERT INTO yaoguang_knowledge_job ("
                            + "id, tenant_id, org_id, dept_id, create_user_id, create_time, update_user_id, update_time, version, "
                            + "kb_id, type, resource_id, actor_id, payload, idempotency_key, request_hash, "
                            + "status, stage, attempt, next_attempt_at, lease_token, revision) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, 0, ?, 'DOCUMENT_INGEST', ?, ?, ?, ?, ?, "
                            + "'QUEUED', 'EXTRACT', 0, ?, 0, 1)",
                    jobId, req.tenantId(), safeOrg(req.orgId()), safeOrg(req.deptId()),
                    req.actorId(), now, req.actorId(), now,
                    req.kbId(), String.valueOf(docId), req.actorId(), toJson(payload), safeIdem, contentHash, now);

            jdbc.update(
                    "UPDATE yaoguang_knowledge_document SET file_name = ?, title = ?, source_type = ?, folder_id = ?, category_id = ?, "
                            + "tags = ?, rag_enabled = ?, access_mode = ?, chunk_strategy = ?, latest_job_id = ?, "
                            + "update_user_id = ?, update_time = ?, version = version + 1 "
                            + "WHERE tenant_id = ? AND kb_id = ? AND id = ? AND deleted_at IS NULL",
                    req.fileName(), req.title(), req.sourceType(), req.folderId(), req.categoryId(),
                    toJson(req.tags() == null ? List.of() : req.tags()), req.ragEnabled(), req.accessMode(),
                    chunkOpts.strategy(), jobId, req.actorId(), now,
                    req.tenantId(), req.kbId(), docId);

            return new EnqueueReceipt(
                    String.valueOf(docId),
                    String.valueOf(revisionId),
                    String.valueOf(jobId),
                    "QUEUED",
                    req.title(),
                    req.sourceType());
        });

        long triggerTenant = req.tenantId();
        long triggerJob = Long.parseLong(receipt.jobId());
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    triggerAsyncJob(triggerTenant, triggerJob);
                }
            });
        } else {
            triggerAsyncJob(triggerTenant, triggerJob);
        }
        return receipt;
    }

    public void triggerAsyncJob(long tenantId, long jobId) {
        if (!knowledgeEnabled) {
            return;
        }
        executor.submit(() -> processSingleJob(tenantId, jobId));
    }

    /**
     * Periodic multi-tenant sweep across all registered/discovered tenant shards to pick up any queued or retryable jobs.
     */
    @Scheduled(fixedDelayString = "${yaoguang.knowledge.heartbeat:PT30S}", initialDelayString = "PT15S")
    public void pollMultiTenantJobs() {
        if (!knowledgeEnabled) {
            return;
        }
        discoverActiveTenantsBestEffort();
        for (Long tenantId : new ArrayList<>(activeTenants)) {
            if (tenantId == null || tenantId <= 0L) {
                continue;
            }
            try {
                persistenceContext.callAsTenant(tenantId, "yaoguang-multimodal-worker", () -> {
                    Timestamp now = Timestamp.from(Instant.now());
                    List<Long> jobIds = jdbc().queryForList(
                            "SELECT id FROM yaoguang_knowledge_job WHERE tenant_id = ? AND deleted_at IS NULL "
                                    + "AND payload ->> 'pipeline' = 'MULTIMODAL_V2' "
                                    + "AND ((status IN ('QUEUED', 'RETRY_WAIT') AND next_attempt_at <= ?) "
                                    + "     OR (status = 'RUNNING' AND lease_expires_at IS NOT NULL AND lease_expires_at <= ?)) "
                                    + "ORDER BY next_attempt_at ASC, id ASC LIMIT 4",
                            Long.class, tenantId, now, now);
                    for (Long jid : jobIds) {
                        if (jid != null) {
                            triggerAsyncJob(tenantId, jid);
                        }
                    }
                    return null;
                });
            } catch (Exception ex) {
                log.debug("Multi-tenant job sweep skipped tenant={}: {}", tenantId, ex.getClass().getSimpleName());
            }
        }
    }

    public void processSingleJob(long tenantId, long jobId) {
        if (!runningJobIds.add(jobId)) {
            return;
        }
        try {
            persistenceContext.callAsTenant(tenantId, "yaoguang-multimodal-worker", () -> {
                executeClaimedJob(tenantId, jobId);
                return null;
            });
        } catch (Exception ex) {
            log.warn("Multimodal job worker top-level failure tenant={} job={}: {}",
                    tenantId, jobId, ex.getMessage());
        } finally {
            runningJobIds.remove(jobId);
        }
    }

    private void executeClaimedJob(long tenantId, long jobId) {
        JdbcTemplate jdbc = jdbc();
        Timestamp now = Timestamp.from(Instant.now());
        Timestamp leaseUntil = Timestamp.from(Instant.now().plusSeconds(180));
        int claimed = jdbc.update(
                "UPDATE yaoguang_knowledge_job SET status = 'RUNNING', stage = 'EXTRACT', "
                        + "lease_owner = 'multimodal-worker', lease_token = lease_token + 1, lease_expires_at = ?, "
                        + "update_time = ?, version = version + 1 "
                        + "WHERE tenant_id = ? AND id = ? AND deleted_at IS NULL "
                        + "AND ((status IN ('QUEUED', 'RETRY_WAIT') AND next_attempt_at <= ?) "
                        + "     OR (status = 'RUNNING' AND lease_expires_at IS NOT NULL AND lease_expires_at <= ?))",
                leaseUntil, now, tenantId, jobId, now, now);
        if (claimed <= 0) {
            return;
        }

        List<Map<String, Object>> jobRows = jdbc.queryForList(
                "SELECT id, kb_id, resource_id, actor_id, payload::text AS payload_json, attempt "
                        + "FROM yaoguang_knowledge_job WHERE tenant_id = ? AND id = ? AND deleted_at IS NULL",
                tenantId, jobId);
        if (jobRows.isEmpty()) {
            return;
        }
        Map<String, Object> job = jobRows.getFirst();
        long kbId = toLong(job.get("kb_id"));
        int prevAttempt = toInt(job.get("attempt"), 0);
        Map<String, Object> payloadMap = parseMap(str(job.get("payload_json")));
        long revisionId = toLong(payloadMap.get("revisionId"));
        long docId = toLong(job.get("resource_id"));

        try {
            Map<String, Object> kbRow = requireRow(jdbc,
                    "SELECT id, name, egress_policy, chat_model, vision_model, embedding_model, embedding_space_id, "
                            + "dimensions, chunk_strategy, chunk_size, chunk_overlap "
                            + "FROM yaoguang_knowledge_base WHERE tenant_id = ? AND id = ? AND deleted_at IS NULL",
                    tenantId, kbId, "KNOWLEDGE_RESOURCE_NOT_FOUND");
            Map<String, Object> docRow = requireRow(jdbc,
                    "SELECT id, file_name, title, source_type, folder_id, category_id, tags::text AS tags_json, "
                            + "org_id, dept_id, chunk_strategy "
                            + "FROM yaoguang_knowledge_document WHERE tenant_id = ? AND kb_id = ? AND id = ? AND deleted_at IS NULL",
                    tenantId, kbId, docId, "KNOWLEDGE_RESOURCE_NOT_FOUND");
            Map<String, Object> revRow = requireRow(jdbc,
                    "SELECT id, file_name, media_type, storage_type, storage_key, raw_bytes, chunking_config::text AS cfg_json "
                            + "FROM yaoguang_knowledge_revision WHERE tenant_id = ? AND kb_id = ? AND id = ? AND deleted_at IS NULL",
                    tenantId, kbId, revisionId, "KNOWLEDGE_RESOURCE_NOT_FOUND");

            // ---- Stage 1: EXTRACT ----
            byte[] rawBytes = objectStorage.readBytes(
                    strOrDefault(revRow.get("storage_type"), "INLINE"),
                    str(revRow.get("storage_key")),
                    revRow.get("raw_bytes") instanceof byte[] b ? b : null);
            ParseOutcome parsed = documentParser.parse(
                    str(revRow.get("file_name")), str(revRow.get("media_type")), rawBytes);

            String kbName = str(kbRow.get("name"));
            String egressPolicy = strOrDefault(kbRow.get("egress_policy"), "LOCAL_ONLY");
            String chatModel = str(kbRow.get("chat_model"));
            String visionModel = str(kbRow.get("vision_model"));
            String embeddingModel = str(kbRow.get("embedding_model"));
            String embeddingSpaceId = str(kbRow.get("embedding_space_id"));
            int dimensions = toInt(kbRow.get("dimensions"), 1024);

            String docTitle = str(docRow.get("title"));
            if (docTitle.isEmpty()) {
                docTitle = str(docRow.get("file_name"));
            }
            String sourceType = strOrDefault(docRow.get("source_type"), "FILE");
            Long folderId = toLongNullable(docRow.get("folder_id"));
            Long categoryId = toLongNullable(docRow.get("category_id"));
            Long orgId = toLongNullable(docRow.get("org_id"));
            Long deptId = toLongNullable(docRow.get("dept_id"));
            List<String> tags = parseStringList(docRow.get("tags_json"));
            String folderPath = resolveFolderPathName(jdbc, tenantId, kbId, folderId);
            String categoryName = resolveCategoryName(jdbc, tenantId, categoryId);

            // ---- Stage 2: VISION_EXTRACT ----
            List<InputSegment> segments = new ArrayList<>();
            for (ExtractedTextBlock tb : parsed.textBlocks()) {
                segments.add(new InputSegment(tb.modality(), tb.text(), tb.pageNo(), tb.headingPath(), null));
            }

            record StagedAssetRow(
                    long assetId,
                    ExtractedAsset raw,
                    StoredObject stored,
                    VisionSemantics semantics
            ) {}
            List<StagedAssetRow> stagedAssets = new ArrayList<>();
            Map<Integer, Long> assetIdByIndex = new HashMap<>();

            if (!parsed.assets().isEmpty()) {
                updateJobStage(jdbc, tenantId, jobId, "VISION_EXTRACT");
                for (ExtractedAsset asset : parsed.assets()) {
                    long assetId = nextId();
                    StoredObject storedAsset = objectStorage.putAsset(
                            tenantId, kbId, revisionId, assetId, asset.extension(), asset.mimeType(), asset.bytes());
                    VisionSemantics sem = visionExtractor.extractAssetSemantics(
                            visionModel, chatModel, egressPolicy, docTitle, asset);
                    stagedAssets.add(new StagedAssetRow(assetId, asset, storedAsset, sem));
                    assetIdByIndex.put(asset.assetIndex(), assetId);
                    String pageHeading = asset.pageNo() != null ? ("第" + asset.pageNo() + "页图片") : "文档图片";
                    segments.add(new InputSegment("IMAGE", sem.searchableChunkText(), asset.pageNo(), pageHeading, asset.assetIndex()));
                }
            }

            // Also link any inline pasted workspace assets referenced inside Markdown text
            Set<Long> inlinePastedAssetIds = detectInlinePastedAssetIds(parsed.fullExtractedText());
            for (Long inlineAssetId : inlinePastedAssetIds) {
                List<Map<String, Object>> inlineRows = jdbc.queryForList(
                        "SELECT id, file_name, ocr_text, visual_summary FROM yaoguang_knowledge_asset "
                                + "WHERE tenant_id = ? AND kb_id = ? AND id = ? AND deleted_at IS NULL",
                        tenantId, kbId, inlineAssetId);
                if (!inlineRows.isEmpty()) {
                    Map<String, Object> ir = inlineRows.getFirst();
                    int syntheticIdx = 10_000 + assetIdByIndex.size();
                    assetIdByIndex.put(syntheticIdx, inlineAssetId);
                    String summary = str(ir.get("visual_summary"));
                    String ocr = str(ir.get("ocr_text"));
                    String combined = "【内嵌粘贴图片】" + str(ir.get("file_name"))
                            + (summary.isEmpty() ? "" : ("\n视觉摘要: " + summary))
                            + (ocr.isEmpty() ? "" : ("\n图中文字(OCR): " + ocr));
                    segments.add(new InputSegment("IMAGE", combined, null, "内嵌图片", syntheticIdx));
                }
            }

            // ---- Stage 3: CHUNK ----
            updateJobStage(jdbc, tenantId, jobId, "CHUNK");
            Map<String, Object> cfg = parseMap(str(revRow.get("cfg_json")));
            ChunkingOptions chunkOpts = ChunkingOptions.normalized(
                    strOrDefault(cfg.get("strategy"), strOrDefault(kbRow.get("chunk_strategy"), "AUTO")),
                    toInt(cfg.get("chunkSize"), toInt(kbRow.get("chunk_size"), 800)),
                    toInt(cfg.get("overlap"), toInt(kbRow.get("chunk_overlap"), 120)));
            ContextMeta ctxMeta = new ContextMeta(
                    kbName, folderPath, categoryName, docTitle, sourceType, str(revRow.get("file_name")), tags);
            List<ProducedChunk> chunks = smartChunker.chunkDocument(segments, chunkOpts, ctxMeta);
            if (chunks.isEmpty()) {
                markJobFailed(jdbc, tenantId, jobId, revisionId, prevAttempt + 1, "CHUNK", "KNOWLEDGE_EMPTY_CONTENT", false);
                return;
            }

            // ---- Stage 4: EMBED (strictly outside DB transaction) ----
            updateJobStage(jdbc, tenantId, jobId, "EMBED");
            List<String> textsToEmbed = chunks.stream().map(ProducedChunk::contextualText).toList();
            List<float[]> embeddings = modelGatewayClient.embedTexts(embeddingModel, dimensions, textsToEmbed);
            if (embeddings.size() != chunks.size()) {
                throw new CommonException(503, "KNOWLEDGE_MODEL_UNAVAILABLE", "向量条数与分块数量不一致");
            }

            // ---- Stage 5: INDEX (atomic transaction switching active_revision_id) ----
            updateJobStage(jdbc, tenantId, jobId, "INDEX");
            String tsvWeightA = lexicalTokenizer.tokenizeForIndex(docTitle);
            String baseMetaTokens = folderPath + " " + categoryName + " " + String.join(" ", tags);
            String fullPreviewText = buildPreviewExtractedText(parsed.fullExtractedText(), stagedAssets);

            new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
                Timestamp commitAt = Timestamp.from(Instant.now());
                for (StagedAssetRow sa : stagedAssets) {
                    jdbc.update(
                            "INSERT INTO yaoguang_knowledge_asset ("
                                    + "id, tenant_id, org_id, dept_id, create_user_id, create_time, update_user_id, update_time, version, "
                                    + "kb_id, document_id, document_revision_id, asset_kind, file_name, mime_type, "
                                    + "storage_type, storage_key, raw_bytes, byte_size, width, height, page_no, asset_index, "
                                    + "sha256, surrounding_caption, ocr_text, visual_summary) "
                                    + "VALUES (?, ?, ?, ?, 'multimodal-worker', ?, 'multimodal-worker', ?, 0, "
                                    + "?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                            sa.assetId(), tenantId, safeOrg(orgId), safeOrg(deptId), commitAt, commitAt,
                            kbId, docId, revisionId, sa.raw().assetKind(), sa.raw().fileName(), sa.raw().mimeType(),
                            sa.stored().storageType(), sa.stored().storageKey(), sa.stored().inlineBytes(), sa.stored().byteSize(),
                            sa.raw().width(), sa.raw().height(), sa.raw().pageNo(), sa.raw().assetIndex(),
                            sa.raw().sha256(), sa.raw().surroundingCaption(), sa.semantics().ocrText(), sa.semantics().visualSummary());
                }

                // Clear any partial staged chunks on retry of same revision
                jdbc.update("DELETE FROM yaoguang_knowledge_chunk WHERE tenant_id = ? AND kb_id = ? AND revision_id = ?",
                        tenantId, kbId, revisionId);

                for (int i = 0; i < chunks.size(); i++) {
                    ProducedChunk c = chunks.get(i);
                    Long linkedAssetId = c.assetIndex() == null ? null : assetIdByIndex.get(c.assetIndex());
                    String tsvWeightB = lexicalTokenizer.tokenizeForIndex(baseMetaTokens + " " + c.headingPath());
                    String tsvWeightC = "IMAGE".equals(c.modality()) ? "" : lexicalTokenizer.tokenizeForIndex(c.content());
                    String tsvWeightD = "IMAGE".equals(c.modality()) ? lexicalTokenizer.tokenizeForIndex(c.content()) : "";
                    String vecLiteral = toPgVectorLiteral(embeddings.get(i));
                    Map<String, Object> metaMap = new LinkedHashMap<>();
                    metaMap.put("modality", c.modality());
                    if (c.pageNo() != null) metaMap.put("pageNo", c.pageNo());
                    if (!c.headingPath().isEmpty()) metaMap.put("headingPath", c.headingPath());
                    if (linkedAssetId != null) metaMap.put("assetId", String.valueOf(linkedAssetId));

                    long chunkId = nextId();
                    jdbc.update(
                            "INSERT INTO yaoguang_knowledge_chunk ("
                                    + "id, tenant_id, org_id, dept_id, create_user_id, create_time, update_user_id, update_time, version, "
                                    + "kb_id, revision_id, chunk_index, content, metadata, content_hash, embedding_space_id, dimensions, "
                                    + "embedding, folder_id, category_id, modality, asset_id, page_no, heading_path, revision) "
                                    + "VALUES (?, ?, ?, ?, 'multimodal-worker', ?, 'multimodal-worker', ?, 0, "
                                    + "?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1)",
                            chunkId, tenantId, safeOrg(orgId), safeOrg(deptId), commitAt, commitAt,
                            kbId, revisionId, c.chunkIndex(), c.content(), toJson(metaMap), c.contentHash(),
                            embeddingSpaceId, dimensions, vecLiteral, folderId, categoryId,
                            c.modality(), linkedAssetId, c.pageNo(), c.headingPath());
                    jdbc.update(
                            "UPDATE yaoguang_knowledge_chunk SET search_tsv = "
                                    + "tsvector_concat(tsvector_concat(tsvector_concat("
                                    + "setweight(to_tsvector('simple', ?), 'A'), "
                                    + "setweight(to_tsvector('simple', ?), 'B')), "
                                    + "setweight(to_tsvector('simple', ?), 'C')), "
                                    + "setweight(to_tsvector('simple', ?), 'D')) "
                                    + "WHERE tenant_id = ? AND kb_id = ? AND id = ? AND deleted_at IS NULL",
                            tsvWeightA, tsvWeightB, tsvWeightC, tsvWeightD,
                            tenantId, kbId, chunkId);
                }

                jdbc.update(
                        "UPDATE yaoguang_knowledge_revision SET status = 'READY', extracted_text = ?, chunk_count = ?, "
                                + "update_time = ?, revision = revision + 1, version = version + 1 "
                                + "WHERE tenant_id = ? AND kb_id = ? AND id = ? AND deleted_at IS NULL",
                        fullPreviewText, chunks.size(), commitAt, tenantId, kbId, revisionId);

                int totalDocAssets = stagedAssets.size() + inlinePastedAssetIds.size();
                jdbc.update(
                        "UPDATE yaoguang_knowledge_document SET active_revision_id = ?, asset_count = ?, "
                                + "revision = revision + 1, update_time = ?, version = version + 1 "
                                + "WHERE tenant_id = ? AND kb_id = ? AND id = ? AND deleted_at IS NULL",
                        revisionId, totalDocAssets, commitAt, tenantId, kbId, docId);

                Map<String, Object> resultJson = Map.of(
                        "documentId", String.valueOf(docId),
                        "revisionId", String.valueOf(revisionId),
                        "chunkCount", chunks.size(),
                        "assetCount", totalDocAssets);

                jdbc.update(
                        "UPDATE yaoguang_knowledge_job SET status = 'SUCCEEDED', stage = 'DONE', attempt = ?, "
                                + "error_code = NULL, result = ?, update_time = ?, revision = revision + 1, version = version + 1 "
                                + "WHERE tenant_id = ? AND id = ? AND deleted_at IS NULL",
                        Math.min(3, prevAttempt + 1), toJson(resultJson), commitAt, tenantId, jobId);
            });

            log.info("Multimodal ingestion succeeded tenant={} kb={} doc={} rev={} chunks={} assets={}",
                    tenantId, kbId, docId, revisionId, chunks.size(), stagedAssets.size());
        } catch (CommonException ce) {
            boolean retryable = ce.getCode() >= 500 || "KNOWLEDGE_MODEL_UNAVAILABLE".equals(ce.getStatus());
            log.warn("Multimodal ingestion failed tenant={} kb={} job={} code={} retryable={}",
                    tenantId, kbId, jobId, ce.getStatus(), retryable);
            markJobFailed(jdbc, tenantId, jobId, revisionId, prevAttempt + 1, "EMBED", ce.getStatus(), retryable);
        } catch (Exception ex) {
            log.warn("Multimodal ingestion unexpected error tenant={} kb={} job={}: {}",
                    tenantId, kbId, jobId, ex.getMessage());
            markJobFailed(jdbc, tenantId, jobId, revisionId, prevAttempt + 1, "PARSE", "YUHENG_DEPENDENCY_UNAVAILABLE", false);
        }
    }

    private void discoverActiveTenantsBestEffort() {
        try {
            List<Long> discovered = jdbc().queryForList(
                    "SELECT DISTINCT tenant_id FROM yaoguang_knowledge_job WHERE deleted_at IS NULL AND status IN ('QUEUED', 'RETRY_WAIT')",
                    Long.class);
            for (Long tid : discovered) {
                if (tid != null && tid > 0L) {
                    activeTenants.add(tid);
                }
            }
        } catch (Exception ignored) {
            // Sharding broadcast without tenant_id predicate may be restricted in some configurations; registered tenants cover active traffic.
        }
    }

    private static void updateJobStage(JdbcTemplate jdbc, long tenantId, long jobId, String stage) {
        Timestamp now = Timestamp.from(Instant.now());
        Timestamp leaseUntil = Timestamp.from(Instant.now().plusSeconds(180));
        jdbc.update(
                "UPDATE yaoguang_knowledge_job SET stage = ?, lease_expires_at = ?, update_time = ?, version = version + 1 "
                        + "WHERE tenant_id = ? AND id = ? AND deleted_at IS NULL",
                stage, leaseUntil, now, tenantId, jobId);
    }

    private static void markJobFailed(
            JdbcTemplate jdbc, long tenantId, long jobId, long revisionId,
            int attempt, String stage, String errorCode, boolean retryable) {
        int clampedAttempt = Math.min(3, Math.max(1, attempt));
        Timestamp now = Timestamp.from(Instant.now());
        if (retryable && clampedAttempt < 3) {
            Timestamp nextTry = Timestamp.from(Instant.now().plusSeconds(clampedAttempt == 1 ? 5 : 20));
            jdbc.update(
                    "UPDATE yaoguang_knowledge_job SET status = 'RETRY_WAIT', stage = ?, attempt = ?, error_code = ?, "
                            + "next_attempt_at = ?, update_time = ?, revision = revision + 1, version = version + 1 "
                            + "WHERE tenant_id = ? AND id = ? AND deleted_at IS NULL",
                    stage, clampedAttempt, errorCode, nextTry, now, tenantId, jobId);
        } else {
            jdbc.update(
                    "UPDATE yaoguang_knowledge_revision SET status = 'FAILED', update_time = ?, version = version + 1 "
                            + "WHERE tenant_id = ? AND id = ? AND deleted_at IS NULL AND status = 'STAGING'",
                    now, tenantId, revisionId);
            jdbc.update(
                    "UPDATE yaoguang_knowledge_job SET status = 'FAILED', stage = ?, attempt = ?, error_code = ?, "
                            + "update_time = ?, revision = revision + 1, version = version + 1 "
                            + "WHERE tenant_id = ? AND id = ? AND deleted_at IS NULL",
                    stage, clampedAttempt, errorCode, now, tenantId, jobId);
        }
    }

    private static String buildPreviewExtractedText(String textPart, List<?> stagedAssets) {
        if (textPart != null && !textPart.isBlank()) {
            return textPart.length() > 200_000 ? textPart.substring(0, 200_000) : textPart;
        }
        return "[多模态图片文档，共拆解 " + stagedAssets.size() + " 项视觉资产]";
    }

    private static Set<Long> detectInlinePastedAssetIds(String text) {
        if (text == null || text.isBlank()) {
            return Set.of();
        }
        Set<Long> ids = new LinkedHashSet<>();
        Matcher m = INLINE_ASSET_LINK.matcher(text);
        while (m.find()) {
            String raw = m.group(1) != null ? m.group(1) : m.group(2);
            try {
                ids.add(Long.parseLong(raw));
            } catch (NumberFormatException ignored) {
            }
        }
        return ids;
    }

    private static String resolveFolderPathName(JdbcTemplate jdbc, long tenantId, long kbId, Long folderId) {
        if (folderId == null || folderId <= 0L) {
            return "根目录";
        }
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, name, tree_path FROM yaoguang_knowledge_folder WHERE tenant_id = ? AND kb_id = ? AND deleted_at IS NULL",
                tenantId, kbId);
        Map<Long, String> nameById = new HashMap<>();
        String targetTreePath = "";
        for (Map<String, Object> r : rows) {
            long id = toLong(r.get("id"));
            nameById.put(id, str(r.get("name")));
            if (id == folderId) {
                targetTreePath = str(r.get("tree_path"));
            }
        }
        if (targetTreePath.isEmpty()) {
            return nameById.getOrDefault(folderId, "根目录");
        }
        List<String> parts = new ArrayList<>();
        for (String seg : targetTreePath.split("/")) {
            if (seg.isBlank()) continue;
            try {
                String n = nameById.get(Long.parseLong(seg));
                if (n != null && !n.isEmpty()) parts.add(n);
            } catch (NumberFormatException ignored) {
            }
        }
        return parts.isEmpty() ? "根目录" : String.join(" / ", parts);
    }

    private static String resolveCategoryName(JdbcTemplate jdbc, long tenantId, Long categoryId) {
        if (categoryId == null || categoryId <= 0L) {
            return "";
        }
        List<String> names = jdbc.queryForList(
                "SELECT name FROM yaoguang_knowledge_category WHERE tenant_id = ? AND id = ? AND deleted_at IS NULL",
                String.class, tenantId, categoryId);
        return names.isEmpty() ? "" : str(names.getFirst());
    }

    private static Map<String, Object> requireRow(JdbcTemplate jdbc, String sql, Object p1, Object p2, String code) {
        List<Map<String, Object>> rows = jdbc.queryForList(sql, p1, p2);
        if (rows.isEmpty()) throw new CommonException(404, code, "目标记录不存在");
        return rows.getFirst();
    }

    private static Map<String, Object> requireRow(JdbcTemplate jdbc, String sql, Object p1, Object p2, Object p3, String code) {
        List<Map<String, Object>> rows = jdbc.queryForList(sql, p1, p2, p3);
        if (rows.isEmpty()) throw new CommonException(404, code, "目标记录不存在");
        return rows.getFirst();
    }

    private Map<String, Object> parseMap(String json) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception ex) {
            return Map.of();
        }
    }

    private List<String> parseStringList(Object raw) {
        if (raw == null) return List.of();
        try {
            List<String> list = objectMapper.readValue(String.valueOf(raw), new TypeReference<>() {});
            return list == null ? List.of() : list;
        } catch (Exception ex) {
            return List.of();
        }
    }

    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception ex) {
            return "{}";
        }
    }

    private static String normalizeIdemKey(String raw) {
        if (raw == null || raw.isBlank()) {
            return "mm-" + UUID.randomUUID();
        }
        String clean = raw.trim();
        return clean.length() > 64 ? MultimodalDocumentParser.sha256Hex(clean.getBytes(StandardCharsets.UTF_8)) : clean;
    }

    private static String toPgVectorLiteral(float[] vec) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < vec.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(vec[i]);
        }
        return sb.append(']').toString();
    }

    private static long nextId() {
        return Long.parseLong(SnowflakeIdGenerator.nextId());
    }

    private static long safeOrg(Long v) { return v == null ? 0L : v; }
    private static String str(Object v) { return v == null ? "" : String.valueOf(v).trim(); }
    private static String strOrDefault(Object v, String d) { String s = str(v); return s.isEmpty() ? d : s; }
    private static long toLong(Object v) { Long n = toLongNullable(v); return n == null ? 0L : n; }
    private static Long toLongNullable(Object v) {
        if (v instanceof Number n) return n.longValue();
        if (v != null && !String.valueOf(v).isBlank()) {
            try { return Long.parseLong(String.valueOf(v).trim()); } catch (NumberFormatException ignored) { return null; }
        }
        return null;
    }
    private static int toInt(Object v, int def) {
        if (v instanceof Number n) return n.intValue();
        if (v != null && !String.valueOf(v).isBlank()) {
            try { return Integer.parseInt(String.valueOf(v).trim()); } catch (NumberFormatException ignored) { return def; }
        }
        return def;
    }
}
