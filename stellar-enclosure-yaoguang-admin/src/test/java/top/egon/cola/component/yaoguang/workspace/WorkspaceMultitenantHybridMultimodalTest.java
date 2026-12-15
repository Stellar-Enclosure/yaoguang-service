package top.egon.cola.component.yaoguang.workspace;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.apache.poi.xslf.usermodel.XSLFTextBox;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import top.egon.cola.component.common.core.exception.CommonException;
import top.egon.cola.component.common.mybatis.autoconfigure.EgonColaMybatisPlusProperties;
import top.egon.cola.component.yaoguang.admin.auth.tianquan.YaoguangTianquanActor;
import top.egon.cola.component.yaoguang.admin.auth.tianquan.YaoguangTianquanActorHolder;
import top.egon.cola.component.yaoguang.admin.auth.tianquan.YaoguangTianquanSessionBridgeFilter;
import top.egon.cola.component.yaoguang.admin.config.GatewayPersistenceContextComponent;
import top.egon.cola.component.yaoguang.admin.config.GatewayPersistenceProperties;
import top.egon.cola.component.yaoguang.workspace.chunk.SmartFormatChunker;
import top.egon.cola.component.yaoguang.workspace.chunk.SmartFormatChunker.ChunkingOptions;
import top.egon.cola.component.yaoguang.workspace.chunk.SmartFormatChunker.ContextMeta;
import top.egon.cola.component.yaoguang.workspace.chunk.SmartFormatChunker.InputSegment;
import top.egon.cola.component.yaoguang.workspace.chunk.SmartFormatChunker.ProducedChunk;
import top.egon.cola.component.yaoguang.workspace.multimodal.MultimodalDocumentParser;
import top.egon.cola.component.yaoguang.workspace.multimodal.MultimodalDocumentParser.ParseOutcome;
import top.egon.cola.component.yaoguang.workspace.search.KnowledgeLexicalTokenizer;
import top.egon.cola.component.yaoguang.workspace.storage.WorkspaceKnowledgeProperties;
import top.egon.cola.component.yaoguang.workspace.storage.WorkspaceStorageConfiguration.InlineKnowledgeObjectStorage;
import top.egon.cola.component.yaoguang.workspace.storage.WorkspaceStorageConfiguration.S3KnowledgeObjectStorage;
import top.egon.cola.platform.tianquan.jianshen.starter.security.Rbac3UserDetails;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WorkspaceMultitenantHybridMultimodalTest {

    private static final long CONTROL_TENANT_ID = 119667689788309504L;
    private static final long TEST1_TENANT_ID = 229667689788309501L;
    private static final long TEST2_TENANT_ID = 339667689788309502L;

    @AfterEach
    void cleanup() {
        YaoguangTianquanActorHolder.clear();
        SecurityContextHolder.clearContext();
        MDC.clear();
    }

    @Test
    void multiTenantRoutingPreservesNonControlTenantShardAndEnforcesControlOnlyPublicKbWrites() throws Exception {
        GatewayPersistenceProperties persistenceProps = new GatewayPersistenceProperties()
                .setTenantId(CONTROL_TENANT_ID)
                .setIdentityTenantId(CONTROL_TENANT_ID)
                .setServiceUserId("yaoguang-svc")
                .setExpectedSchemaVersion("20261215_001")
                .setExpectedSchemaSha256("b4d755c16240d90031f91dffb53d7ce6927d5e41980bcff6abbeecc7dd2dbe27")
                .setManagedDdlEnabled(false);
        WorkspaceKnowledgeProperties wsProps = new WorkspaceKnowledgeProperties()
                .setControlTenantCode("control")
                .setControlTenantId(CONTROL_TENANT_ID);

        WorkspaceTenantResolver resolver = new WorkspaceTenantResolver(persistenceProps, wsProps);
        YaoguangTianquanActor controlAdmin = new YaoguangTianquanActor(
                CONTROL_TENANT_ID, "control", true, 100L, "ctrl-admin", Set.of("yaoguang"));
        YaoguangTianquanActor test1Admin = new YaoguangTianquanActor(
                TEST1_TENANT_ID, "test1", true, 200L, "test1-admin", Set.of("yaoguang"));
        YaoguangTianquanActor test2User = new YaoguangTianquanActor(
                TEST2_TENANT_ID, "test2", false, 300L, "test2-user", Set.of("yaoguang"));

        // control admin can create and mutate PLATFORM_PUBLIC KBs
        assertThat(resolver.canMaintainPlatformPublic(controlAdmin)).isTrue();
        resolver.assertCanCreateScope(controlAdmin, WorkspaceTenantResolver.SCOPE_PLATFORM_PUBLIC);
        resolver.assertCanMutateKb(controlAdmin, CONTROL_TENANT_ID, WorkspaceTenantResolver.SCOPE_PLATFORM_PUBLIC);

        // test1 superAdmin CANNOT create or mutate PLATFORM_PUBLIC KBs (403 FORBIDDEN)
        assertThat(resolver.canMaintainPlatformPublic(test1Admin)).isFalse();
        assertThatThrownBy(() -> resolver.assertCanCreateScope(test1Admin, WorkspaceTenantResolver.SCOPE_PLATFORM_PUBLIC))
                .isInstanceOfSatisfying(CommonException.class, ex -> assertThat(ex.getCode()).isEqualTo(403));
        assertThatThrownBy(() -> resolver.assertCanMutateKb(test1Admin, CONTROL_TENANT_ID, WorkspaceTenantResolver.SCOPE_PLATFORM_PUBLIC))
                .isInstanceOfSatisfying(CommonException.class, ex -> assertThat(ex.getCode()).isEqualTo(403));

        // Cross-tenant private KB access returns 404 (never leaks existence)
        assertThatThrownBy(() -> resolver.assertCanMutateKb(test2User, TEST1_TENANT_ID, WorkspaceTenantResolver.SCOPE_TENANT_PRIVATE))
                .isInstanceOfSatisfying(CommonException.class, ex -> assertThat(ex.getCode()).isEqualTo(404));

        // SessionBridgeFilter + GatewayPersistenceContextComponent bind test1's REAL tenantId into MDC
        YaoguangTianquanSessionBridgeFilter filter = new YaoguangTianquanSessionBridgeFilter(
                req -> test1Admin, null, persistenceProps);
        EgonColaMybatisPlusProperties mpProps = new EgonColaMybatisPlusProperties();
        GatewayPersistenceContextComponent persistenceCtx =
                new GatewayPersistenceContextComponent(persistenceProps, mpProps);

        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/yuheng/admin/workspace/knowledge-bases");
        req.addHeader(HttpHeaders.AUTHORIZATION, "Bearer tq_test1_session");
        MockHttpServletResponse res = new MockHttpServletResponse();
        AtomicReference<String> observedMdcTenant = new AtomicReference<>();
        AtomicReference<String> observedPrincipalTenant = new AtomicReference<>();

        filter.doFilter(req, res, (sReq, sRes) -> {
            Rbac3UserDetails principal = (Rbac3UserDetails) SecurityContextHolder.getContext().getAuthentication().getPrincipal();
            observedPrincipalTenant.set(principal.tenantId());
            try {
                persistenceCtx.call(principal.tenantId(), () -> {
                    observedMdcTenant.set(MDC.get(mpProps.getTenantId().getMdcKey()));
                    return null;
                });
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });

        assertThat(observedPrincipalTenant.get()).isEqualTo(String.valueOf(TEST1_TENANT_ID));
        assertThat(observedMdcTenant.get()).isEqualTo(String.valueOf(TEST1_TENANT_ID));
    }

    @Test
    void lexicalTokenizerHandlesChineseBigramsCodeIdentifiersAndDynamicHybridWeights() {
        KnowledgeLexicalTokenizer tokenizer = new KnowledgeLexicalTokenizer();

        String indexed = tokenizer.tokenizeForIndex("动态线程池拒绝策略 ThreadPoolRejected_ERR4029 /v1/chat/completions");
        assertThat(indexed)
                .contains("动态线程池")
                .contains("拒绝策略")
                .contains("thread")
                .contains("pool")
                .contains("rejected")
                .contains("err4029")
                .contains("completions");

        String tsQuery = tokenizer.buildTsQuery("如何排查 ThreadPoolRejected 线程池报错？");
        assertThat(tsQuery).contains("threadpoolrejected").contains("线程池");
        assertThat(tokenizer.computeWeights("ThreadPoolRejected_ERR4029").lexicalWeight()).isGreaterThan(0.50);
        assertThat(tokenizer.computeWeights("企业知识库如何做树状分组管理").vectorWeight()).isEqualTo(0.60);
    }

    @Test
    void smartChunkerPreservesTableHeadersQaAtomicityHeadingPathsAndContextualHeaders() {
        SmartFormatChunker chunker = new SmartFormatChunker();
        ContextMeta meta = new ContextMeta(
                "星垣官方公共库", "架构规范 / 稳定性", "技术标准", "线程池治理指南", "FILE", "guide.xlsx", List.of("DTP", "治理"));

        StringBuilder bigTable = new StringBuilder("# 工作表: 核心参数\n| 参数名 | 默认值 | 说明 |\n| --- | --- | --- |\n");
        for (int i = 1; i <= 45; i++) {
            bigTable.append("| param_").append(i).append(" | ").append(i * 10).append(" | 核心线程池第 ").append(i).append(" 项容量与队列水位治理说明 |\n");
        }
        List<ProducedChunk> tableChunks = chunker.chunkDocument(
                List.of(new InputSegment("TABLE", bigTable.toString(), 1, "核心参数", null)),
                ChunkingOptions.normalized("AUTO", 500, 80),
                meta);
        assertThat(tableChunks).hasSizeGreaterThanOrEqualTo(2);
        for (ProducedChunk c : tableChunks) {
            assertThat(c.modality()).isEqualTo("TABLE");
            assertThat(c.content()).contains("| 参数名 | 默认值 | 说明 |");
            assertThat(c.contextualText()).contains("知识库: 星垣官方公共库").contains("文档: 线程池治理指南");
        }

        ContextMeta qaMeta = new ContextMeta("FAQ", "根目录", "", "超时处理", "QA_PAIR", "qa.md", List.of());
        String qaText = "# 标准问题\n接口 504 怎么办\n\n## 相似问法\n- 网关超时排查\n\n## 标准答案\n检查下游线程池与连接池配置。";
        List<ProducedChunk> qaChunks = chunker.chunkDocument(
                List.of(new InputSegment("TEXT", qaText, null, "", null)),
                ChunkingOptions.normalized("AUTO", 300, 40),
                qaMeta);
        assertThat(qaChunks).hasSize(1);
        assertThat(qaChunks.getFirst().content()).contains("标准问题").contains("标准答案");
    }

    @Test
    void multimodalParserExtractsPdfImagesRendersScannedPagesAndParsesDocxPptxXlsx() throws Exception {
        WorkspaceKnowledgeProperties props = new WorkspaceKnowledgeProperties()
                .setMinEmbeddedImagePx(64)
                .setMaxPdfRenderedPages(5);
        MultimodalDocumentParser parser = new MultimodalDocumentParser(props);

        // 1. Standalone PNG image
        byte[] diagramPng = createSamplePng(180, 120, Color.BLUE);
        ParseOutcome imgOut = parser.parse("arch-diagram.png", "image/png", diagramPng);
        assertThat(imgOut.assets()).hasSize(1);
        assertThat(imgOut.assets().getFirst().assetKind()).isEqualTo("STANDALONE_IMAGE");
        assertThat(imgOut.assets().getFirst().width()).isEqualTo(180);

        // 2. Multi-page PDF: Page 1 has text + 180x120 embedded diagram + 16x16 tiny icon (filtered); Page 2 has no text (scanned/diagram page -> 150 DPI rendered!)
        byte[] pdfBytes;
        try (PDDocument pdf = new PDDocument()) {
            PDPage p1 = new PDPage();
            pdf.addPage(p1);
            BufferedImage bigImg = ImageIO.read(new java.io.ByteArrayInputStream(diagramPng));
            PDImageXObject pdBig = LosslessFactory.createFromImage(pdf, bigImg);
            BufferedImage tinyIcon = new BufferedImage(16, 16, BufferedImage.TYPE_INT_RGB);
            PDImageXObject pdTiny = LosslessFactory.createFromImage(pdf, tinyIcon);
            try (PDPageContentStream cs = new PDPageContentStream(pdf, p1)) {
                cs.beginText();
                cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                cs.newLineAtOffset(50, 700);
                cs.showText("Stellar Enclosure Architecture Specification Page One With Embedded Diagram");
                cs.endText();
                cs.drawImage(pdBig, 50, 500, 180, 120);
                cs.drawImage(pdTiny, 50, 450, 16, 16);
            }
            PDPage p2 = new PDPage();
            pdf.addPage(p2);
            try (PDPageContentStream cs2 = new PDPageContentStream(pdf, p2)) {
                cs2.setStrokingColor(Color.DARK_GRAY);
                cs2.addRect(60, 400, 300, 200);
                cs2.stroke();
            }
            ByteArrayOutputStream pdfOut = new ByteArrayOutputStream();
            pdf.save(pdfOut);
            pdfBytes = pdfOut.toByteArray();
        }

        ParseOutcome pdfParsed = parser.parse("spec.pdf", "application/pdf", pdfBytes);
        assertThat(pdfParsed.textBlocks()).hasSize(1);
        assertThat(pdfParsed.textBlocks().getFirst().pageNo()).isEqualTo(1);
        assertThat(pdfParsed.assets()).hasSize(2);
        assertThat(pdfParsed.assets()).extracting(MultimodalDocumentParser.ExtractedAsset::assetKind)
                .containsExactly("PDF_EMBEDDED", "PDF_PAGE_RENDER");
        assertThat(pdfParsed.assets().get(1).pageNo()).isEqualTo(2);

        // 3. DOCX with heading + table
        byte[] docxBytes;
        try (XWPFDocument docx = new XWPFDocument()) {
            XWPFParagraph p = docx.createParagraph();
            p.createRun().setText("瑶光多模态设计说明");
            XWPFTable t = docx.createTable(2, 2);
            t.getRow(0).getCell(0).setText("模块");
            t.getRow(0).getCell(1).setText("能力");
            t.getRow(1).getCell(0).setText("检索");
            t.getRow(1).getCell(1).setText("HNSW + GIN RRF");
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            docx.write(out);
            docxBytes = out.toByteArray();
        }
        ParseOutcome docxParsed = parser.parse("design.docx", null, docxBytes);
        assertThat(docxParsed.textBlocks()).extracting(MultimodalDocumentParser.ExtractedTextBlock::modality)
                .contains("TEXT", "TABLE");

        // 4. PPTX slide
        byte[] pptxBytes;
        try (XMLSlideShow ppt = new XMLSlideShow()) {
            XSLFSlide slide = ppt.createSlide();
            XSLFTextBox box = slide.createTextBox();
            box.setText("多租户公共向量库架构汇报");
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ppt.write(out);
            pptxBytes = out.toByteArray();
        }
        ParseOutcome pptxParsed = parser.parse("deck.pptx", null, pptxBytes);
        assertThat(pptxParsed.fullExtractedText()).contains("多租户公共向量库架构汇报");

        // 5. XLSX spreadsheet
        byte[] xlsxBytes;
        try (XSSFWorkbook wb = new XSSFWorkbook()) {
            Sheet sheet = wb.createSheet("指标清单");
            Row h = sheet.createRow(0);
            h.createCell(0).setCellValue("指标");
            h.createCell(1).setCellValue("阈值");
            Row r1 = sheet.createRow(1);
            r1.createCell(0).setCellValue("P99延迟");
            r1.createCell(1).setCellValue("120ms");
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            wb.write(out);
            xlsxBytes = out.toByteArray();
        }
        ParseOutcome xlsxParsed = parser.parse("metrics.xlsx", null, xlsxBytes);
        assertThat(xlsxParsed.fullExtractedText()).contains("| 指标 | 阈值 |").contains("120ms");
    }

    @Test
    void s3AndInlineObjectStorageIsolateKeysByTenantAndPreserveInlineFallback() {
        InlineKnowledgeObjectStorage inline = new InlineKnowledgeObjectStorage();
        byte[] sample = "hello-multimodal".getBytes(StandardCharsets.UTF_8);
        var inlineStored = inline.putRevision(TEST1_TENANT_ID, 10L, 20L, "a.md", "text/markdown", "abc", sample);
        assertThat(inlineStored.storageType()).isEqualTo("INLINE");
        assertThat(inline.readBytes("INLINE", null, inlineStored.inlineBytes())).isEqualTo(sample);

        S3Client s3 = mock(S3Client.class);
        when(s3.getObjectAsBytes(any(GetObjectRequest.class))).thenReturn(
                ResponseBytes.fromByteArray(GetObjectResponse.builder().build(), sample));
        S3KnowledgeObjectStorage s3Storage = new S3KnowledgeObjectStorage(s3, "business-files");
        var s3Stored = s3Storage.putAsset(TEST1_TENANT_ID, 10L, 20L, 30L, "png", "image/png", sample);
        assertThat(s3Stored.storageType()).isEqualTo("S3");
        assertThat(s3Stored.storageKey()).isEqualTo("yaoguang/tenants/" + TEST1_TENANT_ID + "/kb/10/revisions/20/assets/30.png");
        assertThat(s3Stored.inlineBytes()).isNull();
        verify(s3).putObject(any(PutObjectRequest.class), any(RequestBody.class));
        assertThat(s3Storage.readBytes("S3", s3Stored.storageKey(), null)).isEqualTo(sample);
        // Historical INLINE rows still read cleanly even when S3 mode is active
        assertThat(s3Storage.readBytes("INLINE", null, sample)).isEqualTo(sample);
    }

    @Test
    void shardingSpherePostgreSqlParserAcceptsAllWorkspaceHybridAndMultimodalQueries() throws Exception {
        java.nio.file.Path wsRoot = java.nio.file.Path.of("src/main/java/top/egon/cola/component/yaoguang/workspace");
        String serviceSrc = java.nio.file.Files.readString(wsRoot.resolve("YaoguangWorkspaceService.java"), StandardCharsets.UTF_8);
        String workerSrc = java.nio.file.Files.readString(wsRoot.resolve("worker/WorkspaceMultimodalIngestionService.java"), StandardCharsets.UTF_8);
        assertThat(serviceSrc).doesNotContain("CAST(?").doesNotContain("<=>").doesNotContain("ORDER BY cosine_distance");
        assertThat(workerSrc).doesNotContain("CAST(?").doesNotContain("<=>");

        var parser = new org.apache.shardingsphere.sql.parser.engine.api.SQLParserEngine(
                "PostgreSQL", new org.apache.shardingsphere.sql.parser.engine.api.CacheOption(128, 1024));
        var visitor = new org.apache.shardingsphere.sql.parser.engine.api.SQLStatementVisitorEngine("PostgreSQL");
        List<String> representativeQueries = List.of(
                "INSERT INTO yaoguang_knowledge_base (id, tenant_id, org_id, dept_id, create_user_id, create_time, update_user_id, update_time, version, "
                        + "name, description, owner_actor_id, members, egress_policy, chat_model, vision_model, embedding_model, embedding_space_id, dimensions, "
                        + "kb_scope, chunk_strategy, chunk_size, chunk_overlap, visibility, revision) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1)",
                "INSERT INTO yaoguang_knowledge_chunk (id, tenant_id, org_id, dept_id, create_user_id, create_time, update_user_id, update_time, version, "
                        + "kb_id, revision_id, chunk_index, content, metadata, content_hash, embedding_space_id, dimensions, embedding, folder_id, category_id, "
                        + "modality, asset_id, page_no, heading_path, revision) "
                        + "VALUES (?, ?, ?, ?, 'multimodal-worker', ?, 'multimodal-worker', ?, 0, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1)",
                "UPDATE yaoguang_knowledge_chunk SET search_tsv = tsvector_concat(tsvector_concat(tsvector_concat("
                        + "setweight(to_tsvector('simple', ?), 'A'), setweight(to_tsvector('simple', ?), 'B')), "
                        + "setweight(to_tsvector('simple', ?), 'C')), setweight(to_tsvector('simple', ?), 'D')) "
                        + "WHERE tenant_id = ? AND kb_id = ? AND id = ? AND deleted_at IS NULL",
                "SELECT c.id AS chunk_id, c.chunk_index, c.modality, c.asset_id, c.page_no, c.heading_path, "
                        + "r.document_id, r.id AS rev_id, r.content_hash, left(c.content, 1200) AS excerpt, a.ocr_text, a.visual_summary, "
                        + "1 - cosine_distance(c.embedding, ?) AS vec_score "
                        + "FROM yaoguang_knowledge_chunk c "
                        + "JOIN yaoguang_knowledge_revision r ON r.id = c.revision_id AND r.kb_id = c.kb_id AND r.tenant_id = c.tenant_id AND r.deleted_at IS NULL "
                        + "JOIN yaoguang_knowledge_document d ON d.id = r.document_id AND d.kb_id = r.kb_id AND d.tenant_id = r.tenant_id AND d.deleted_at IS NULL AND d.active_revision_id = r.id "
                        + "LEFT JOIN yaoguang_knowledge_asset a ON a.id = c.asset_id AND a.kb_id = c.kb_id AND a.tenant_id = c.tenant_id AND a.deleted_at IS NULL "
                        + "WHERE c.tenant_id = ? AND c.kb_id = ? AND c.deleted_at IS NULL AND c.embedding_space_id = ? AND c.dimensions = ? "
                        + "AND (? = 'ALL' OR c.modality = ?) AND d.id IN (101,102) "
                        + "ORDER BY vec_score DESC, c.id ASC LIMIT ?",
                "SELECT c.id AS chunk_id, ts_rank_cd(c.search_tsv, to_tsquery('simple', ?), 32) AS fts_score "
                        + "FROM yaoguang_knowledge_chunk c WHERE c.tenant_id = ? AND c.kb_id = ? AND c.deleted_at IS NULL "
                        + "AND c.search_tsv @@ to_tsquery('simple', ?) ORDER BY fts_score DESC, c.id ASC LIMIT ?"
        );
        for (String sql : representativeQueries) {
            org.apache.shardingsphere.sql.parser.statement.core.statement.SQLStatement stmt = visitor.visit(parser.parse(sql, false));
            assertThat(stmt).isNotNull();
        }
    }

    @Test
    void jwtVerifiedTenantAdminIsEnrichedWithTianquanRoleAndCanCreatePrivateKbWhileStillBlockedFromPlatformPublic() {
        GatewayPersistenceProperties persistence = new GatewayPersistenceProperties();
        persistence.setTenantId(119667689788309504L);
        WorkspaceKnowledgeProperties wsProps = new WorkspaceKnowledgeProperties();
        wsProps.setControlTenantCode("control");
        wsProps.setControlTenantId(119667689788309504L);

        top.egon.cola.component.yaoguang.admin.auth.tianquan.YaoguangTianquanActorResolver mockResolver =
                new top.egon.cola.component.yaoguang.admin.auth.tianquan.YaoguangTianquanActorResolver() {
                    @Override
                    public YaoguangTianquanActor requireActor(jakarta.servlet.http.HttpServletRequest request) {
                        throw new UnsupportedOperationException();
                    }

                    @Override
                    public YaoguangTianquanActor resolveByToken(String rawBearerToken) {
                        return new YaoguangTianquanActor(
                                2L, "test1", false, 1002L, 1002L, "tenant-admin", "test1 管理员",
                                201L, 201L, List.of(), List.of(201L), List.of(201L),
                                Set.of("TENANT_ADMIN"), Set.of("tianquan", "yaoguang"),
                                Set.of(), Set.of(), java.util.Map.of(), java.util.Map.of());
                    }
                };

        org.springframework.beans.factory.support.StaticListableBeanFactory bf =
                new org.springframework.beans.factory.support.StaticListableBeanFactory();
        bf.addBean("yaoguangTianquanActorResolver", mockResolver);
        WorkspaceTenantResolver resolver = new WorkspaceTenantResolver(
                persistence, wsProps, bf.getBeanProvider(top.egon.cola.component.yaoguang.admin.auth.tianquan.YaoguangTianquanActorResolver.class));

        // Minimal JWT-verified actor placed by YaoguangTianquanSessionBridgeFilter
        YaoguangTianquanActor minimalJwtActor = new YaoguangTianquanActor(
                2L, "test1", false, 1002L, "tenant-admin", Set.of("yaoguang"));
        top.egon.cola.component.yaoguang.admin.auth.tianquan.YaoguangTianquanActorHolder.set(minimalJwtActor, "jwt-token-test1");
        try {
            YaoguangTianquanActor enriched = resolver.resolveActor(null);
            assertThat(enriched.tenantAdmin()).isTrue();
            assertThat(enriched.orgId()).isEqualTo(201L);
            assertThat(enriched.hasAction("yaoguang:kb:create")).isTrue();
            resolver.assertCanCreateScope(enriched, WorkspaceTenantResolver.SCOPE_TENANT_PRIVATE);
            assertThatThrownBy(() -> resolver.assertCanCreateScope(enriched, WorkspaceTenantResolver.SCOPE_PLATFORM_PUBLIC))
                    .isInstanceOf(CommonException.class)
                    .extracting(ex -> ((CommonException) ex).getCode())
                    .isEqualTo(403);

            KnowledgeDataPermissionEvaluator evaluator = new KnowledgeDataPermissionEvaluator();
            KnowledgeDataPermissionEvaluator.KbRow ownKb = new KnowledgeDataPermissionEvaluator.KbRow(
                    9001L, "other-member", "other-member", 202L, 202L, "PRIVATE", "[]");
            assertThat(evaluator.evaluateKb(enriched, ownKb, List.of(), "yaoguang.page.knowledge", "yaoguang:kb:manage"))
                    .isEqualTo(KnowledgeDataPermissionEvaluator.AccessLevel.MANAGER);
        } finally {
            top.egon.cola.component.yaoguang.admin.auth.tianquan.YaoguangTianquanActorHolder.clear();
        }
    }

    private static byte[] createSamplePng(int w, int h, Color color) throws Exception {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        try {
            g.setColor(color);
            g.fillRect(0, 0, w, h);
        } finally {
            g.dispose();
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }
}
