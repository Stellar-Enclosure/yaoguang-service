package top.egon.cola.component.yaoguang.workspace;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import top.egon.cola.component.yaoguang.admin.shared.domain.AdminActor;
import top.egon.cola.component.yaoguang.workspace.YaoguangWorkspaceService.AssetStreamContent;
import top.egon.cola.component.yuheng.openapi.annotation.EgonApiCatalog;
import top.egon.cola.component.yuheng.openapi.annotation.EgonGatewayPolicy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * REST facade for Yaoguang's multi-tenant, hybrid-search, and multimodal knowledge workspace:
 * - Multi-tenant private KBs + official control-maintained PLATFORM_PUBLIC shared vector bases
 * - Hierarchical categories & KB folder trees with 3-level data-permission ACLs
 * - Multimodal file/image/PDF/Office upload + online Markdown/QA authoring + inline pasted image assets
 * - True Hybrid Search (HNSW vector + GIN tsvector FTS + RRF + Rerank), Image-to-Knowledge search, and Multimodal VQA
 */
@RestController("yaoguangWorkspaceController")
@RequestMapping("/api/v1/yuheng/admin/workspace")
@PreAuthorize("hasAuthority('SCOPE_yuheng:knowledge:read') and hasAnyAuthority('CAP_yuheng:knowledge:read')")
@Tag(name = "yaoguang-admin")
@EgonApiCatalog(
        businessDomainCode = "xingyuan",
        businessDomainName = "平台治理域",
        entityDomainCode = "yaoguang-admin",
        entityDomainName = "Yaoguang 知识管理实体域",
        interfaceGroupCode = "yaoguang-admin")
@RequiredArgsConstructor
public class YaoguangWorkspaceController {

    private final YaoguangWorkspaceService workspaceService;
    private final ObjectMapper objectMapper = new ObjectMapper();

    // ---- Data Scope, Principals, Models ----

    @Operation(operationId = "yaoguang.workspace.myDataScope", summary = "Get current actor knowledge workspace data scope")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @GetMapping("/my-data-scope")
    public Map<String, Object> myDataScope(@Parameter(hidden = true) AdminActor actor) {
        return workspaceService.getMyDataScope(actor);
    }

    @Operation(operationId = "yaoguang.workspace.aclPrincipals", summary = "List ACL candidate principals")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @GetMapping("/acl-principals")
    public Map<String, Object> aclPrincipals() {
        return workspaceService.getAclPrincipals();
    }

    @Operation(operationId = "yaoguang.workspace.models", summary = "List available embedding, vision, and chat models")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @GetMapping("/models")
    public Map<String, Object> models() {
        return Map.of("items", workspaceService.listAvailableModels());
    }

    // ---- Knowledge Bases (Multi-Tenant Private + Official Platform Public) ----

    @Operation(operationId = "yaoguang.workspace.listKnowledgeBases", summary = "List tenant private and official public knowledge bases")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @GetMapping("/knowledge-bases")
    public Map<String, Object> listKnowledgeBases(
            @Parameter(hidden = true) AdminActor actor,
            @RequestParam(required = false) String search,
            @RequestParam(required = false) String kbScope) {
        List<Map<String, Object>> items = workspaceService.listKnowledgeBases(actor, search, kbScope);
        return Map.of("items", items, "total", items.size());
    }

    @Operation(operationId = "yaoguang.workspace.createKnowledgeBase", summary = "Create tenant private or official control public knowledge base")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PostMapping("/knowledge-bases")
    @PreAuthorize("hasAuthority('SCOPE_yuheng:knowledge:write') and hasAnyAuthority('CAP_yuheng:knowledge:write')")
    public ResponseEntity<Map<String, Object>> createKnowledgeBase(
            @Parameter(hidden = true) AdminActor actor,
            @RequestBody Map<String, Object> body,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(workspaceService.createKnowledgeBase(actor, body, idempotencyKey));
    }

    @Operation(operationId = "yaoguang.workspace.getKnowledgeBase", summary = "Get single tenant private or official public knowledge base detail")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @GetMapping("/knowledge-bases/{kbId}")
    public Map<String, Object> getKnowledgeBase(
            @Parameter(hidden = true) AdminActor actor,
            @PathVariable long kbId) {
        return workspaceService.getKnowledgeBase(actor, kbId);
    }

    @Operation(operationId = "yaoguang.workspace.updateKnowledgeBase", summary = "Update knowledge base configuration")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PutMapping("/knowledge-bases/{kbId}")
    @PreAuthorize("hasAuthority('SCOPE_yuheng:knowledge:write') and hasAnyAuthority('CAP_yuheng:knowledge:write')")
    public Map<String, Object> updateKnowledgeBase(
            @Parameter(hidden = true) AdminActor actor,
            @PathVariable long kbId,
            @RequestBody Map<String, Object> body) {
        return workspaceService.updateKnowledgeBase(actor, kbId, body);
    }

    @Operation(operationId = "yaoguang.workspace.deleteKnowledgeBase", summary = "Delete knowledge base")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @DeleteMapping("/knowledge-bases/{kbId}")
    @PreAuthorize("hasAuthority('SCOPE_yuheng:knowledge:write') and hasAnyAuthority('CAP_yuheng:knowledge:write')")
    public ResponseEntity<Void> deleteKnowledgeBase(
            @Parameter(hidden = true) AdminActor actor,
            @PathVariable long kbId) {
        workspaceService.deleteKnowledgeBase(actor, kbId);
        return ResponseEntity.noContent().build();
    }

    // ---- Hierarchical Categories ----

    @Operation(operationId = "yaoguang.workspace.listCategories", summary = "List knowledge categories")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @GetMapping("/categories")
    public Map<String, Object> listCategories(@Parameter(hidden = true) AdminActor actor) {
        List<Map<String, Object>> items = workspaceService.listCategories(actor);
        return Map.of("items", items, "total", items.size());
    }

    @Operation(operationId = "yaoguang.workspace.createCategory", summary = "Create knowledge category")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PostMapping("/categories")
    @PreAuthorize("hasAuthority('SCOPE_yuheng:knowledge:write') and hasAnyAuthority('CAP_yuheng:knowledge:write')")
    public ResponseEntity<Map<String, Object>> createCategory(
            @Parameter(hidden = true) AdminActor actor,
            @RequestBody Map<String, Object> body) {
        return ResponseEntity.status(HttpStatus.CREATED).body(workspaceService.createCategory(actor, body));
    }

    @Operation(operationId = "yaoguang.workspace.updateCategory", summary = "Update knowledge category")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PutMapping("/categories/{categoryId}")
    @PreAuthorize("hasAuthority('SCOPE_yuheng:knowledge:write') and hasAnyAuthority('CAP_yuheng:knowledge:write')")
    public Map<String, Object> updateCategory(
            @Parameter(hidden = true) AdminActor actor,
            @PathVariable long categoryId,
            @RequestBody Map<String, Object> body) {
        return workspaceService.updateCategory(actor, categoryId, body);
    }

    @Operation(operationId = "yaoguang.workspace.deleteCategory", summary = "Delete knowledge category")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @DeleteMapping("/categories/{categoryId}")
    @PreAuthorize("hasAuthority('SCOPE_yuheng:knowledge:write') and hasAnyAuthority('CAP_yuheng:knowledge:write')")
    public ResponseEntity<Void> deleteCategory(@Parameter(hidden = true) AdminActor actor, @PathVariable long categoryId) {
        workspaceService.deleteCategory(actor, categoryId);
        return ResponseEntity.noContent().build();
    }

    // ---- Hierarchical Folder Trees ----

    @Operation(operationId = "yaoguang.workspace.listFolders", summary = "List knowledge base folders")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @GetMapping("/knowledge-bases/{kbId}/folders")
    public Map<String, Object> listFolders(@Parameter(hidden = true) AdminActor actor, @PathVariable long kbId) {
        List<Map<String, Object>> items = workspaceService.listFolders(actor, kbId);
        return Map.of("items", items, "total", items.size());
    }

    @Operation(operationId = "yaoguang.workspace.createFolder", summary = "Create knowledge base folder")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PostMapping("/knowledge-bases/{kbId}/folders")
    @PreAuthorize("hasAuthority('SCOPE_yuheng:knowledge:write') and hasAnyAuthority('CAP_yuheng:knowledge:write')")
    public ResponseEntity<Map<String, Object>> createFolder(
            @Parameter(hidden = true) AdminActor actor,
            @PathVariable long kbId,
            @RequestBody Map<String, Object> body) {
        return ResponseEntity.status(HttpStatus.CREATED).body(workspaceService.createFolder(actor, kbId, body));
    }

    @Operation(operationId = "yaoguang.workspace.updateFolder", summary = "Update knowledge base folder")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PutMapping("/knowledge-bases/{kbId}/folders/{folderId}")
    @PreAuthorize("hasAuthority('SCOPE_yuheng:knowledge:write') and hasAnyAuthority('CAP_yuheng:knowledge:write')")
    public Map<String, Object> updateFolder(
            @Parameter(hidden = true) AdminActor actor,
            @PathVariable long kbId,
            @PathVariable long folderId,
            @RequestBody Map<String, Object> body) {
        return workspaceService.updateFolder(actor, kbId, folderId, body);
    }

    @Operation(operationId = "yaoguang.workspace.deleteFolder", summary = "Delete knowledge base folder")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @DeleteMapping("/knowledge-bases/{kbId}/folders/{folderId}")
    @PreAuthorize("hasAuthority('SCOPE_yuheng:knowledge:write') and hasAnyAuthority('CAP_yuheng:knowledge:write')")
    public ResponseEntity<Void> deleteFolder(
            @Parameter(hidden = true) AdminActor actor,
            @PathVariable long kbId,
            @PathVariable long folderId) {
        workspaceService.deleteFolder(actor, kbId, folderId);
        return ResponseEntity.noContent().build();
    }

    // ---- Multimodal Documents, Inline Assets & Chunks ----

    @Operation(operationId = "yaoguang.workspace.listDocuments", summary = "List workspace documents")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @GetMapping("/knowledge-bases/{kbId}/documents")
    public Map<String, Object> listDocuments(
            @Parameter(hidden = true) AdminActor actor,
            @PathVariable long kbId,
            @RequestParam(required = false) Long folderId,
            @RequestParam(defaultValue = "true") boolean includeSubfolders,
            @RequestParam(required = false) Long categoryId,
            @RequestParam(required = false) String sourceType,
            @RequestParam(required = false) String search,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        return workspaceService.listDocuments(actor, kbId, folderId, includeSubfolders, categoryId, sourceType, search, page, size);
    }

    @Operation(operationId = "yaoguang.workspace.createTextDocument", summary = "Create online text or QA document")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PostMapping("/knowledge-bases/{kbId}/documents/text")
    @PreAuthorize("hasAuthority('SCOPE_yuheng:knowledge:write') and hasAnyAuthority('CAP_yuheng:knowledge:write')")
    public ResponseEntity<Map<String, Object>> createTextDocument(
            @Parameter(hidden = true) AdminActor actor,
            @PathVariable long kbId,
            @RequestBody Map<String, Object> body,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .body(workspaceService.createTextDocument(actor, kbId, body, idempotencyKey));
    }

    @Operation(operationId = "yaoguang.workspace.updateTextDocument", summary = "Update online text or QA document")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PutMapping("/knowledge-bases/{kbId}/documents/{docId}/text")
    @PreAuthorize("hasAuthority('SCOPE_yuheng:knowledge:write') and hasAnyAuthority('CAP_yuheng:knowledge:write')")
    public Map<String, Object> updateTextDocument(
            @Parameter(hidden = true) AdminActor actor,
            @PathVariable long kbId,
            @PathVariable long docId,
            @RequestBody Map<String, Object> body,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        return workspaceService.updateTextDocument(actor, kbId, docId, body, idempotencyKey);
    }

    @Operation(operationId = "yaoguang.workspace.uploadFileDocument", summary = "Upload multimodal file or image document to workspace")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PostMapping(value = "/knowledge-bases/{kbId}/documents/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize("hasAuthority('SCOPE_yuheng:knowledge:write') and hasAnyAuthority('CAP_yuheng:knowledge:write')")
    public ResponseEntity<Map<String, Object>> uploadFileDocument(
            @Parameter(hidden = true) AdminActor actor,
            @PathVariable long kbId,
            @RequestPart("file") MultipartFile file,
            @RequestParam(required = false) Long folderId,
            @RequestParam(required = false) Long categoryId,
            @RequestParam(required = false) String title,
            @RequestParam(required = false) String tags,
            @RequestParam(defaultValue = "true") boolean ragEnabled,
            @RequestParam(defaultValue = "INHERIT") String accessMode,
            @RequestParam(required = false) String documentId,
            @RequestParam(required = false) Long expectedRevision,
            @RequestParam(required = false) String chunkStrategy,
            @RequestParam(required = false) Integer chunkSize,
            @RequestParam(required = false) Integer chunkOverlap,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) throws Exception {
        List<String> tagList = (tags == null || tags.isBlank())
                ? List.of()
                : Arrays.stream(tags.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .body(workspaceService.uploadFileDocument(actor, kbId, file, folderId, categoryId, title, tagList,
                        ragEnabled, accessMode, documentId, expectedRevision, chunkStrategy, chunkSize, chunkOverlap, idempotencyKey));
    }

    @Operation(operationId = "yaoguang.workspace.deleteDocument", summary = "Delete workspace document")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @DeleteMapping("/knowledge-bases/{kbId}/documents/{docId}")
    @PreAuthorize("hasAuthority('SCOPE_yuheng:knowledge:write') and hasAnyAuthority('CAP_yuheng:knowledge:write')")
    public ResponseEntity<Void> deleteDocument(
            @Parameter(hidden = true) AdminActor actor,
            @PathVariable long kbId,
            @PathVariable long docId) {
        workspaceService.deleteDocument(actor, kbId, docId);
        return ResponseEntity.noContent().build();
    }

    @Operation(operationId = "yaoguang.workspace.getDocumentDetail", summary = "Get workspace document detail and multimodal assets")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @GetMapping("/knowledge-bases/{kbId}/documents/{docId}/detail")
    public Map<String, Object> getDocumentDetail(
            @Parameter(hidden = true) AdminActor actor,
            @PathVariable long kbId,
            @PathVariable long docId) {
        return workspaceService.getDocumentDetail(actor, kbId, docId);
    }

    @Operation(operationId = "yaoguang.workspace.listDocumentChunks", summary = "List workspace document chunks")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @GetMapping("/knowledge-bases/{kbId}/documents/{docId}/chunks")
    public Map<String, Object> listDocumentChunks(
            @Parameter(hidden = true) AdminActor actor,
            @PathVariable long kbId,
            @PathVariable long docId,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "50") int size) {
        return workspaceService.listDocumentChunks(actor, kbId, docId, page, size);
    }

    @Operation(operationId = "yaoguang.workspace.uploadInlineAsset", summary = "Upload inline pasted image asset for online Markdown/Wiki editor")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PostMapping(value = "/knowledge-bases/{kbId}/assets/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize("hasAuthority('SCOPE_yuheng:knowledge:write') and hasAnyAuthority('CAP_yuheng:knowledge:write')")
    public ResponseEntity<Map<String, Object>> uploadInlineAsset(
            @Parameter(hidden = true) AdminActor actor,
            @PathVariable long kbId,
            @RequestPart("file") MultipartFile file) throws Exception {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(workspaceService.uploadInlineAsset(actor, kbId, file));
    }

    @Operation(operationId = "yaoguang.workspace.getAssetContent", summary = "Stream permission-checked multimodal image asset bytes")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @GetMapping("/assets/{assetId}/content")
    public ResponseEntity<byte[]> getAssetContent(
            @Parameter(hidden = true) AdminActor actor,
            @PathVariable long assetId,
            @RequestParam long kbId) {
        AssetStreamContent content = workspaceService.getAssetContent(actor, kbId, assetId);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(content.mimeType()))
                .cacheControl(CacheControl.maxAge(Duration.ofHours(1)).cachePrivate())
                .header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename=\"" + content.fileName().replace("\"", "") + "\"")
                .header("X-Content-Type-Options", "nosniff")
                .body(content.bytes());
    }

    // ---- 3-Level Data Permission ACLs ----

    @Operation(operationId = "yaoguang.workspace.getAcl", summary = "Get resource ACL rules")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @GetMapping("/knowledge-bases/{kbId}/acl")
    public Map<String, Object> getAcl(
            @Parameter(hidden = true) AdminActor actor,
            @PathVariable long kbId,
            @RequestParam String resourceType,
            @RequestParam long resourceId) {
        return workspaceService.getAcl(actor, kbId, resourceType, resourceId);
    }

    @Operation(operationId = "yaoguang.workspace.replaceAcl", summary = "Replace resource ACL rules")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PutMapping("/knowledge-bases/{kbId}/acl")
    @PreAuthorize("hasAuthority('SCOPE_yuheng:knowledge:write') and hasAnyAuthority('CAP_yuheng:knowledge:write')")
    public Map<String, Object> replaceAcl(
            @Parameter(hidden = true) AdminActor actor,
            @PathVariable long kbId,
            @RequestBody Map<String, Object> body) {
        return workspaceService.replaceAcl(actor, kbId, body);
    }

    // ---- Multi-Tenant Cross-KB Hybrid Search, Image Search & Multimodal VQA ----

    @Operation(operationId = "yaoguang.workspace.retrieve", summary = "Execute permission-scoped hybrid search across tenant private and official public KBs")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PostMapping("/retrieve")
    public Map<String, Object> retrieve(@Parameter(hidden = true) AdminActor actor, @RequestBody Map<String, Object> body) {
        return workspaceService.retrieve(actor, body);
    }

    @Operation(operationId = "yaoguang.workspace.retrieveByImage", summary = "Execute Image-to-Image and Image-to-Knowledge hybrid retrieval")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PostMapping(value = "/retrieve/by-image", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Map<String, Object> retrieveByImage(
            @Parameter(hidden = true) AdminActor actor,
            @RequestPart("image") MultipartFile image,
            @RequestParam("kbIds") String kbIdsRaw,
            @RequestParam(required = false) String query,
            @RequestParam(defaultValue = "HYBRID") String searchMode,
            @RequestParam(defaultValue = "ALL") String modalityFilter,
            @RequestParam(defaultValue = "8") int topK) throws Exception {
        List<Long> kbIds = parseCommaOrJsonKbIds(kbIdsRaw);
        return workspaceService.retrieveByImage(actor, image, query, kbIds, searchMode, modalityFilter, topK);
    }

    @Operation(operationId = "yaoguang.workspace.answer", summary = "Execute permission-scoped multimodal RAG answer")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PostMapping("/answer")
    public Map<String, Object> answer(@Parameter(hidden = true) AdminActor actor, @RequestBody Map<String, Object> body) {
        return workspaceService.answer(actor, body);
    }

    @Operation(operationId = "yaoguang.workspace.answerMultimodal", summary = "Execute multimodal RAG answer with an attached user question image")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PostMapping(value = "/answer/multimodal", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Map<String, Object> answerMultimodal(
            @Parameter(hidden = true) AdminActor actor,
            @RequestPart(value = "image", required = false) MultipartFile image,
            @RequestParam("question") String question,
            @RequestParam("kbIds") String kbIdsRaw,
            @RequestParam(defaultValue = "HYBRID") String searchMode,
            @RequestParam(defaultValue = "ALL") String modalityFilter,
            @RequestParam(defaultValue = "8") int topK,
            @RequestParam(required = false) String historyJson) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("question", question);
        body.put("kbIds", parseCommaOrJsonKbIds(kbIdsRaw).stream().map(String::valueOf).toList());
        body.put("searchMode", searchMode);
        body.put("modalityFilter", modalityFilter);
        body.put("topK", topK);
        if (historyJson != null && !historyJson.isBlank()) {
            try {
                List<Map<String, String>> hist = objectMapper.readValue(historyJson, new TypeReference<>() {});
                body.put("history", hist);
            } catch (Exception ignored) {
            }
        }
        return workspaceService.answerMultimodal(actor, image, body);
    }

    // ---- Manual Wiki Creation & Tenant-Scoped Global Jobs ----

    @Operation(operationId = "yaoguang.workspace.createManualWikiPage", summary = "Create manual Wiki page")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PostMapping("/knowledge-bases/{kbId}/wiki/pages")
    @PreAuthorize("hasAuthority('SCOPE_yuheng:knowledge:write') and hasAnyAuthority('CAP_yuheng:knowledge:write')")
    public ResponseEntity<Map<String, Object>> createManualWikiPage(
            @Parameter(hidden = true) AdminActor actor,
            @PathVariable long kbId,
            @RequestBody Map<String, Object> body) {
        return ResponseEntity.status(HttpStatus.CREATED).body(workspaceService.createManualWikiPage(actor, kbId, body));
    }

    @Operation(operationId = "yaoguang.workspace.listGlobalJobs", summary = "List tenant knowledge ingestion jobs")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @GetMapping("/jobs")
    public Map<String, Object> listGlobalJobs(
            @Parameter(hidden = true) AdminActor actor,
            @RequestParam(required = false) Long kbId,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        return workspaceService.listGlobalJobs(actor, kbId, status, page, size);
    }

    private List<Long> parseCommaOrJsonKbIds(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        String trimmed = raw.trim();
        List<Long> out = new ArrayList<>();
        if (trimmed.startsWith("[")) {
            try {
                List<String> parsed = objectMapper.readValue(trimmed, new TypeReference<>() {});
                for (String s : parsed) {
                    if (s != null && !s.isBlank()) out.add(Long.parseLong(s.trim()));
                }
                return out;
            } catch (Exception ignored) {
            }
        }
        for (String part : trimmed.split(",")) {
            if (!part.isBlank()) {
                out.add(Long.parseLong(part.trim()));
            }
        }
        return out;
    }
}
