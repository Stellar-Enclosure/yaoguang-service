package top.egon.cola.component.yaoguang.workspace;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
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
import top.egon.cola.component.yuheng.openapi.annotation.EgonApiCatalog;
import top.egon.cola.component.yuheng.openapi.annotation.EgonGatewayPolicy;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * REST facade for Yaoguang's structured knowledge workspace:
 * hierarchical categories, KB folder trees, dual-mode file/text/QA authoring,
 * chunk inspection, 3-level data-permission ACLs, manual Wiki authoring,
 * cross-KB job monitoring, and SQL-pushed permission-scoped Retrieval & RAG.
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

    @Operation(operationId = "yaoguang.workspace.models", summary = "List available embedding and chat models")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @GetMapping("/models")
    public Map<String, Object> models() {
        return Map.of("items", workspaceService.listAvailableModels());
    }

    // ---- Knowledge Bases (Data-Permission Scoped) ----

    @Operation(operationId = "yaoguang.workspace.listKnowledgeBases", summary = "List data-permission-scoped knowledge bases")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @GetMapping("/knowledge-bases")
    public Map<String, Object> listKnowledgeBases(
            @Parameter(hidden = true) AdminActor actor,
            @RequestParam(required = false) String search) {
        List<Map<String, Object>> items = workspaceService.listKnowledgeBases(actor, search);
        return Map.of("items", items, "total", items.size());
    }

    @Operation(operationId = "yaoguang.workspace.createKnowledgeBase", summary = "Create knowledge base in workspace")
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

    // ---- Dual-Mode Documents (File Upload + Online Text / QA_PAIR + Chunks) ----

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

    @Operation(operationId = "yaoguang.workspace.uploadFileDocument", summary = "Upload file document to workspace")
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
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) throws Exception {
        List<String> tagList = (tags == null || tags.isBlank())
                ? List.of()
                : Arrays.stream(tags.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .body(workspaceService.uploadFileDocument(actor, kbId, file, folderId, categoryId, title, tagList,
                        ragEnabled, accessMode, documentId, expectedRevision, idempotencyKey));
    }

    @Operation(operationId = "yaoguang.workspace.getDocumentDetail", summary = "Get workspace document detail")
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

    // ---- Permission-Scoped Retrieval Lab & Fixed Enterprise RAG ----

    @Operation(operationId = "yaoguang.workspace.retrieve", summary = "Execute permission-scoped knowledge retrieval")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PostMapping("/retrieve")
    public Map<String, Object> retrieve(@Parameter(hidden = true) AdminActor actor, @RequestBody Map<String, Object> body) {
        return workspaceService.retrieve(actor, body);
    }

    @Operation(operationId = "yaoguang.workspace.answer", summary = "Execute permission-scoped RAG answer")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PostMapping("/answer")
    public Map<String, Object> answer(@Parameter(hidden = true) AdminActor actor, @RequestBody Map<String, Object> body) {
        return workspaceService.answer(actor, body);
    }

    // ---- Manual Wiki Creation & Cross-KB Jobs ----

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

    @Operation(operationId = "yaoguang.workspace.listGlobalJobs", summary = "List global knowledge ingestion jobs")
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
}
