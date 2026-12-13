package top.egon.cola.component.yaoguang.workspace;

import org.junit.jupiter.api.Test;
import top.egon.cola.component.yaoguang.admin.auth.tianquan.YaoguangTianquanActor;
import top.egon.cola.component.yaoguang.admin.auth.tianquan.YaoguangTianquanActor.CompiledDataScope;
import top.egon.cola.component.yaoguang.workspace.KnowledgeDataPermissionEvaluator.AccessLevel;
import top.egon.cola.component.yaoguang.workspace.KnowledgeDataPermissionEvaluator.AclEntry;
import top.egon.cola.component.yaoguang.workspace.KnowledgeDataPermissionEvaluator.DocScopeRow;
import top.egon.cola.component.yaoguang.workspace.KnowledgeDataPermissionEvaluator.FolderRow;
import top.egon.cola.component.yaoguang.workspace.KnowledgeDataPermissionEvaluator.KbRow;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class KnowledgeDataPermissionEvaluatorTest {

    private final KnowledgeDataPermissionEvaluator evaluator = new KnowledgeDataPermissionEvaluator();

    @Test
    void enforcesRbac3DataScopeAndHierarchicalAclAndRestrictedBreak() {
        // Department 201 employee in Org 100, with DEPT data scope (orgIds=[], deptIds=[201])
        YaoguangTianquanActor deptEmployee = new YaoguangTianquanActor(
                1L, "control", false, 10L, 100L, "alice", "Alice",
                100L, 201L, List.of(), List.of(100L, 1L), List.of(201L, 200L),
                Set.of("RD_ENGINEER"), Set.of("yaoguang"),
                Set.of("yaoguang.page.knowledge", "yaoguang.page.categories"),
                Set.of("yaoguang:doc:write_text"),
                Map.of("yaoguang.page.knowledge", new CompiledDataScope("DEPT", false, false, List.of(), List.of(201L))),
                Map.of("yaoguang:doc:write_text", new CompiledDataScope("DEPT", false, false, List.of(), List.of(201L))));

        // Another employee in Dept 301 (Org 100)
        YaoguangTianquanActor otherDeptUser = new YaoguangTianquanActor(
                1L, "control", false, 11L, 101L, "bob", "Bob",
                100L, 301L, List.of(), List.of(100L, 1L), List.of(301L),
                Set.of("SALES"), Set.of("yaoguang"),
                Set.of("yaoguang.page.knowledge"), Set.of(),
                Map.of("yaoguang.page.knowledge", new CompiledDataScope("DEPT", false, false, List.of(), List.of(301L))),
                Map.of());

        KbRow rdKb = new KbRow(1000L, "owner-rd", "owner-rd", 100L, 201L, "PRIVATE", "[]");

        // 1. Alice (dept 201) can read & edit KB via RBAC3 DEPT scope; Bob (dept 301) cannot!
        AccessLevel aliceKb = evaluator.evaluateKb(deptEmployee, rdKb, List.of(), "yaoguang.page.knowledge", "yaoguang:doc:write_text");
        AccessLevel bobKb = evaluator.evaluateKb(otherDeptUser, rdKb, List.of(), "yaoguang.page.knowledge", "yaoguang:doc:write_text");
        assertThat(aliceKb).isEqualTo(AccessLevel.EDITOR);
        assertThat(bobKb).isEqualTo(AccessLevel.NONE);

        // 2. Public shared folder inside RD KB lets Bob read via PUBLIC_TENANT, while confidential subfolder blocks BOTH Alice & Bob unless explicitly granted!
        FolderRow rootPublic = new FolderRow(10L, 1000L, null, "/10/", "对外手册", 1, "PUBLIC_TENANT", 100L, 201L, "owner-rd");
        FolderRow secretSub = new FolderRow(11L, 1000L, 10L, "/10/11/", "机密薪资", 2, "RESTRICTED", 100L, 201L, "owner-rd");
        Map<Long, FolderRow> folderMap = Map.of(10L, rootPublic, 11L, secretSub);

        assertThat(evaluator.evaluateFolder(otherDeptUser, rdKb, bobKb, rootPublic, folderMap, Map.of()))
                .isEqualTo(AccessLevel.READER);
        // RESTRICTED breaks inheritance & RBAC3 bypass even for same-dept Alice!
        assertThat(evaluator.evaluateFolder(deptEmployee, rdKb, aliceKb, secretSub, folderMap, Map.of()))
                .isEqualTo(AccessLevel.NONE);

        // 3. Granting DEPT_AND_SUB=200 (parent dept of 201) on secretSub restores Alice's READER access, still denies Bob!
        Map<Long, List<AclEntry>> secretAcl = Map.of(11L, List.of(
                new AclEntry("FOLDER", 11L, "DEPT_AND_SUB", "200", "研发中心", "READER")));
        assertThat(evaluator.evaluateFolder(deptEmployee, rdKb, aliceKb, secretSub, folderMap, secretAcl))
                .isEqualTo(AccessLevel.READER);
        assertThat(evaluator.evaluateFolder(otherDeptUser, rdKb, bobKb, secretSub, folderMap, secretAcl))
                .isEqualTo(AccessLevel.NONE);

        // 4. Document inside restricted subfolder inherits restricted evaluation (no RBAC3 bypass for same-dept Alice without ACL!)
        DocScopeRow secretDoc = new DocScopeRow(500L, 1000L, 11L, null, "INHERIT", 100L, 201L, "owner-rd");
        assertThat(evaluator.evaluateDocument(deptEmployee, rdKb, aliceKb, secretDoc, folderMap, Map.of(), List.of()))
                .isEqualTo(AccessLevel.NONE);
        assertThat(evaluator.evaluateDocument(deptEmployee, rdKb, aliceKb, secretDoc, folderMap, secretAcl, List.of()))
                .isEqualTo(AccessLevel.READER);
        assertThat(evaluator.evaluateDocument(otherDeptUser, rdKb, bobKb, secretDoc, folderMap, secretAcl, List.of()))
                .isEqualTo(AccessLevel.NONE);
        // Explicit RESTRICTED document blocks Alice even in public folder unless granted:
        DocScopeRow topSecretDoc = new DocScopeRow(501L, 1000L, 10L, null, "RESTRICTED", 100L, 201L, "owner-rd");
        assertThat(evaluator.evaluateDocument(deptEmployee, rdKb, aliceKb, topSecretDoc, folderMap, Map.of(), List.of()))
                .isEqualTo(AccessLevel.NONE);
    }
}
