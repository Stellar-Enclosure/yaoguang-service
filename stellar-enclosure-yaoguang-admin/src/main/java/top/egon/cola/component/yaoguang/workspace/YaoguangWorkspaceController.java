package top.egon.cola.component.yaoguang.workspace;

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
@RequiredArgsConstructor
public class YaoguangWorkspaceController {

    private final YaoguangWorkspaceService workspaceService;

    // ---- Data Scope, Principals, Models ----

    @GetMapping("/my-data-scope")
    public Map<String, Object> myDataScope(AdminActor actor) {
        return workspaceService.getMyDataScope(actor);
    }

    @GetMapping("/acl-principals")
    public Map<String, Object> aclPrincipals() {
        return workspaceService.getAclPrincipals();
    }

    @GetMapping("/models")
    public Map<String, Object> models() {
        return Map.of("items", workspaceService.listAvailableModels());
    }

    // ---- Knowledge Bases (Data-Permission Scoped) ----

    @GetMapping("/knowledge-bases")
    public Map<String, Object> listKnowledgeBases(
            AdminActor actor,
            @RequestParam(required = false) String search) {
        List<Map<String, Object>> items = workspaceService.listKnowledgeBases(actor, search);
        return Map.of("items", items, "total", items.size());
    }

    @PostMapping("/knowledge-bases")
    @PreAuthorize("hasAuthority('SCOPE_yuheng:knowledge:write') and hasAnyAuthority('CAP_yuheng:knowledge:write')")
    public ResponseEntity<Map<String, Object>> createKnowledgeBase(
            AdminActor actor,
            @RequestBody Map<String, Object> body,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(workspaceService.createKnowledgeBase(actor, body, idempotencyKey));
    }

    // ---- Hierarchical Categories ----

    @GetMapping("/categories")
    public Map<String, Object> listCategories(AdminActor actor) {
        List<Map<String, Object>> items = workspaceService.listCategories(actor);
        return Map.of("items", items, "total", items.size());
    }

    @PostMapping("/categories")
    @PreAuthorize("hasAuthority('SCOPE_yuheng:knowledge:write') and hasAnyAuthority('CAP_yuheng:knowledge:write')")
    public ResponseEntity<Map<String, Object>> createCategory(
            AdminActor actor,
            @RequestBody Map<String, Object> body) {
        return ResponseEntity.status(HttpStatus.CREATED).body(workspaceService.createCategory(actor, body));
    }

    @PutMapping("/categories/{categoryId}")
    @PreAuthorize("hasAuthority('SCOPE_yuheng:knowledge:write') and hasAnyAuthority('CAP_yuheng:knowledge:write')")
    public Map<String, Object> updateCategory(
            AdminActor actor,
            @PathVariable long categoryId,
            @RequestBody Map<String, Object> body) {
        return workspaceService.updateCategory(actor, categoryId, body);
    }

    @DeleteMapping("/categories/{categoryId}")
    @PreAuthorize("hasAuthority('SCOPE_yuheng:knowledge:write') and hasAnyAuthority('CAP_yuheng:knowledge:write')")
    public ResponseEntity<Void> deleteCategory(AdminActor actor, @PathVariable long categoryId) {
        workspaceService.deleteCategory(actor, categoryId);
        return ResponseEntity.noContent().build();
    }

    // ---- Hierarchical Folder Trees ----

    @GetMapping("/knowledge-bases/{kbId}/folders")
    public Map<String, Object> listFolders(AdminActor actor, @PathVariable long kbId) {
        List<Map<String, Object>> items = workspaceService.listFolders(actor, kbId);
        return Map.of("items", items, "total", items.size());
    }

    @PostMapping("/knowledge-bases/{kbId}/folders")
    @PreAuthorize("hasAuthority('SCOPE_yuheng:knowledge:write') and hasAnyAuthority('CAP_yuheng:knowledge:write')")
    public ResponseEntity<Map<String, Object>> createFolder(
            AdminActor actor,
            @PathVariable long kbId,
            @RequestBody Map<String, Object> body) {
        return ResponseEntity.status(HttpStatus.CREATED).body(workspaceService.createFolder(actor, kbId, body));
    }

    @PutMapping("/knowledge-bases/{kbId}/folders/{folderId}")
    @PreAuthorize("hasAuthority('SCOPE_yuheng:knowledge:write') and hasAnyAuthority('CAP_yuheng:knowledge:write')")
    public Map<String, Object> updateFolder(
            AdminActor actor,
            @PathVariable long kbId,
            @PathVariable long folderId,
            @RequestBody Map<String, Object> body) {
        return workspaceService.updateFolder(actor, kbId, folderId, body);
    }

    @DeleteMapping("/knowledge-bases/{kbId}/folders/{folderId}")
    @PreAuthorize("hasAuthority('SCOPE_yuheng:knowledge:write') and hasAnyAuthority('CAP_yuheng:knowledge:write')")
    public ResponseEntity<Void> deleteFolder(
            AdminActor actor,
            @PathVariable long kbId,
            @PathVariable long folderId) {
        workspaceService.deleteFolder(actor, kbId, folderId);
        return ResponseEntity.noContent().build();
    }

    // ---- Dual-Mode Documents (File Upload + Online Text / QA_PAIR + Chunks) ----

    @GetMapping("/knowledge-bases/{kbId}/documents")
    public Map<String, Object> listDocuments(
            AdminActor actor,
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

    @PostMapping("/knowledge-bases/{kbId}/documents/text")
    @PreAuthorize("hasAuthority('SCOPE_yuheng:knowledge:write') and hasAnyAuthority('CAP_yuheng:knowledge:write')")
    public ResponseEntity<Map<String, Object>> createTextDocument(
            AdminActor actor,
            @PathVariable long kbId,
            @RequestBody Map<String, Object> body,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .body(workspaceService.createTextDocument(actor, kbId, body, idempotencyKey));
    }

    @PutMapping("/knowledge-bases/{kbId}/documents/{docId}/text")
    @PreAuthorize("hasAuthority('SCOPE_yuheng:knowledge:write') and hasAnyAuthority('CAP_yuheng:knowledge:write')")
    public Map<String, Object> updateTextDocument(
            AdminActor actor,
            @PathVariable long kbId,
            @PathVariable long docId,
            @RequestBody Map<String, Object> body,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        return workspaceService.updateTextDocument(actor, kbId, docId, body, idempotencyKey);
    }

    @PostMapping(value = "/knowledge-bases/{kbId}/documents/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize("hasAuthority('SCOPE_yuheng:knowledge:write') and hasAnyAuthority('CAP_yuheng:knowledge:write')")
    public ResponseEntity<Map<String, Object>> uploadFileDocument(
            AdminActor actor,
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

    @GetMapping("/knowledge-bases/{kbId}/documents/{docId}/detail")
    public Map<String, Object> getDocumentDetail(
            AdminActor actor,
            @PathVariable long kbId,
            @PathVariable long docId) {
        return workspaceService.getDocumentDetail(actor, kbId, docId);
    }

    @GetMapping("/knowledge-bases/{kbId}/documents/{docId}/chunks")
    public Map<String, Object> listDocumentChunks(
            AdminActor actor,
            @PathVariable long kbId,
            @PathVariable long docId,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "50") int size) {
        return workspaceService.listDocumentChunks(actor, kbId, docId, page, size);
    }

    // ---- 3-Level Data Permission ACLs ----

    @GetMapping("/knowledge-bases/{kbId}/acl")
    public Map<String, Object> getAcl(
            AdminActor actor,
            @PathVariable long kbId,
            @RequestParam String resourceType,
            @RequestParam long resourceId) {
        return workspaceService.getAcl(actor, kbId, resourceType, resourceId);
    }

    @PutMapping("/knowledge-bases/{kbId}/acl")
    @PreAuthorize("hasAuthority('SCOPE_yuheng:knowledge:write') and hasAnyAuthority('CAP_yuheng:knowledge:write')")
    public Map<String, Object> replaceAcl(
            AdminActor actor,
            @PathVariable long kbId,
            @RequestBody Map<String, Object> body) {
        return workspaceService.replaceAcl(actor, kbId, body);
    }

    // ---- Permission-Scoped Retrieval Lab & Fixed Enterprise RAG ----

    @PostMapping("/retrieve")
    public Map<String, Object> retrieve(AdminActor actor, @RequestBody Map<String, Object> body) {
        return workspaceService.retrieve(actor, body);
    }

    @PostMapping("/answer")
    public Map<String, Object> answer(AdminActor actor, @RequestBody Map<String, Object> body) {
        return workspaceService.answer(actor, body);
    }

    // ---- Manual Wiki Creation & Cross-KB Jobs ----

    @PostMapping("/knowledge-bases/{kbId}/wiki/pages")
    @PreAuthorize("hasAuthority('SCOPE_yuheng:knowledge:write') and hasAnyAuthority('CAP_yuheng:knowledge:write')")
    public ResponseEntity<Map<String, Object>> createManualWikiPage(
            AdminActor actor,
            @PathVariable long kbId,
            @RequestBody Map<String, Object> body) {
        return ResponseEntity.status(HttpStatus.CREATED).body(workspaceService.createManualWikiPage(actor, kbId, body));
    }

    @GetMapping("/jobs")
    public Map<String, Object> listGlobalJobs(
            AdminActor actor,
            @RequestParam(required = false) Long kbId,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        return workspaceService.listGlobalJobs(actor, kbId, status, page, size);
    }
}
