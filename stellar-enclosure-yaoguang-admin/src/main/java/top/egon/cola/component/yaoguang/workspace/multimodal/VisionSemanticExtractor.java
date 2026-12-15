package top.egon.cola.component.yaoguang.workspace.multimodal;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;
import top.egon.cola.component.yaoguang.workspace.WorkspaceModelGatewayClient;
import top.egon.cola.component.yaoguang.workspace.WorkspaceModelGatewayClient.VisionImagePart;

import java.util.List;

/**
 * Extracts structured visual semantics and OCR text from images via Yuheng's OpenAI-compatible Vision model
 * (or configured internal CPU OCR sidecar), with safe non-blocking fallback to surrounding document captions
 * when running strictly offline or against a text-only chat model.
 */
@Slf4j
@Component("visionSemanticExtractor")
@RequiredArgsConstructor
public class VisionSemanticExtractor {

    private final WorkspaceModelGatewayClient modelGatewayClient;

    public record VisionSemantics(
            String ocrText,
            String visualSummary,
            String searchableChunkText
    ) {}

    public VisionSemantics extractAssetSemantics(
            String visionModel,
            String chatModel,
            String egressPolicy,
            String docTitle,
            MultimodalDocumentParser.ExtractedAsset asset) {
        String ocrText = "";
        String visualSummary = "";
        byte[] compactBytes = MultimodalDocumentParser.downscaleForVisionIfNeeded(
                asset.bytes(), asset.mimeType(), 1280);
        String effectiveMime = compactBytes == asset.bytes() ? asset.mimeType() : "image/jpeg";

        // 1. Optional internal CPU OCR sidecar (works even in strict offline LOCAL_ONLY deployments)
        String localOcr = modelGatewayClient.tryLocalOcr(compactBytes, effectiveMime);
        if (!localOcr.isBlank()) {
            ocrText = localOcr.trim();
        }

        // 2. Yuheng OpenAI Vision Multimodal extraction (respects KB egress_policy header at Yuheng gateway)
        String targetModel = StringUtils.isNotBlank(visionModel)
                ? visionModel.trim()
                : StringUtils.trimToEmpty(chatModel);
        if (!targetModel.isEmpty()) {
            try {
                String prompt = "请对这张企业知识库文档中的图片进行精准解析，严格按以下两段格式输出（不要输出多余寒暄）：\n"
                        + "OCR_TEXT: 逐字提取图中所有可见文字、数字、报错码、接口路径、组件名；若包含表格请转为 Markdown 表格；无文字填“无”。\n"
                        + "VISUAL_SUMMARY: 用精炼中文描述该图的核心语义（如架构图调用链路、流程图分支步骤、统计图表指标趋势或界面截图状态）。";
                String resp = modelGatewayClient.generateMultimodal(
                        targetModel,
                        egressPolicy,
                        prompt,
                        List.of(new VisionImagePart(effectiveMime, compactBytes)),
                        768);
                ParsedVision parsed = parseStructuredVisionOutput(resp);
                if (!parsed.ocrText().isBlank()) {
                    ocrText = parsed.ocrText();
                }
                if (!parsed.visualSummary().isBlank()) {
                    visualSummary = parsed.visualSummary();
                }
            } catch (Exception ex) {
                log.debug("Vision model extraction skipped/fell back for asset={} model={}: {}",
                        asset.fileName(), targetModel, ex.getMessage());
            }
        }

        // 3. Always guarantee rich contextual searchable representation even if model is text-only stub
        if (visualSummary.isBlank()) {
            visualSummary = buildFallbackSummary(docTitle, asset);
        }
        String searchable = assembleSearchableImageText(docTitle, asset, visualSummary, ocrText);
        return new VisionSemantics(ocrText, visualSummary, searchable);
    }

    /**
     * Transcribes an uploaded query image into a dense + lexical hybrid search query string
     * for Image-to-Image and Image-to-Knowledge retrieval.
     */
    public String analyzeQueryImage(
            byte[] imageBytes,
            String mimeType,
            String userHint,
            String preferredVisionModel,
            String fallbackChatModel,
            String egressPolicy,
            String originalFileName) {
        byte[] compact = MultimodalDocumentParser.downscaleForVisionIfNeeded(imageBytes, mimeType, 1280);
        String effectiveMime = compact == imageBytes ? mimeType : "image/jpeg";

        StringBuilder synthesized = new StringBuilder();
        if (userHint != null && !userHint.isBlank()) {
            synthesized.append(userHint.trim()).append(" ");
        }

        String localOcr = modelGatewayClient.tryLocalOcr(compact, effectiveMime);
        if (!localOcr.isBlank()) {
            synthesized.append(localOcr.trim()).append(" ");
        }

        String targetModel = StringUtils.isNotBlank(preferredVisionModel)
                ? preferredVisionModel.trim()
                : StringUtils.trimToEmpty(fallbackChatModel);
        if (!targetModel.isEmpty()) {
            try {
                String prompt = "用户上传了一张图片用于在企业知识库中进行“以图搜图/以图搜文档”检索。"
                        + (userHint != null && !userHint.isBlank() ? ("用户补充说明：" + userHint.trim() + "。") : "")
                        + "\n请提取图中最关键的报错码、专业术语、标题文字、组件名称以及核心视觉主题，输出一段适合向量与关键词混合检索的精炼检索描述（150字以内，直接输出检索词与核心描述）：";
                String vlmQuery = modelGatewayClient.generateMultimodal(
                        targetModel,
                        egressPolicy,
                        prompt,
                        List.of(new VisionImagePart(effectiveMime, compact)),
                        256);
                if (vlmQuery != null && !vlmQuery.isBlank()) {
                    synthesized.append(vlmQuery.trim());
                }
            } catch (Exception ex) {
                log.debug("Query image VLM transcription fell back to filename/hint: {}", ex.getMessage());
            }
        }

        String out = synthesized.toString().trim();
        if (out.isEmpty() && originalFileName != null && !originalFileName.isBlank()) {
            out = originalFileName.replaceAll("\\.[A-Za-z0-9]+$", "").replaceAll("[_\\-]+", " ").trim();
        }
        return out.isEmpty() ? "图片架构与截图" : out;
    }

    private static ParsedVision parseStructuredVisionOutput(String raw) {
        if (raw == null || raw.isBlank()) {
            return new ParsedVision("", "");
        }
        String text = raw.trim();
        int ocrIdx = text.indexOf("OCR_TEXT:");
        int sumIdx = text.indexOf("VISUAL_SUMMARY:");
        if (ocrIdx >= 0 && sumIdx > ocrIdx) {
            String ocr = text.substring(ocrIdx + "OCR_TEXT:".length(), sumIdx).trim();
            String sum = text.substring(sumIdx + "VISUAL_SUMMARY:".length()).trim();
            if ("无".equals(ocr) || "无。".equals(ocr)) {
                ocr = "";
            }
            return new ParsedVision(ocr, sum);
        }
        if (sumIdx >= 0) {
            return new ParsedVision("", text.substring(sumIdx + "VISUAL_SUMMARY:".length()).trim());
        }
        return new ParsedVision("", text);
    }

    private static String buildFallbackSummary(String docTitle, MultimodalDocumentParser.ExtractedAsset asset) {
        StringBuilder sb = new StringBuilder();
        sb.append("图片来自文档《").append(docTitle == null || docTitle.isBlank() ? asset.fileName() : docTitle).append("》");
        if (asset.pageNo() != null && asset.pageNo() > 0) {
            sb.append(" 第 ").append(asset.pageNo()).append(" 页");
        }
        if (asset.fileName() != null && !asset.fileName().isBlank()) {
            sb.append("（").append(asset.fileName()).append("）");
        }
        if (asset.surroundingCaption() != null && !asset.surroundingCaption().isBlank()) {
            sb.append("。关联上下文：").append(asset.surroundingCaption());
        }
        return sb.toString();
    }

    private static String assembleSearchableImageText(
            String docTitle,
            MultimodalDocumentParser.ExtractedAsset asset,
            String visualSummary,
            String ocrText) {
        StringBuilder sb = new StringBuilder();
        sb.append("【图片资产】").append(asset.fileName());
        if (docTitle != null && !docTitle.isBlank()) {
            sb.append(" | 所属文档: ").append(docTitle);
        }
        if (asset.pageNo() != null && asset.pageNo() > 0) {
            sb.append(" | 第 ").append(asset.pageNo()).append(" 页");
        }
        sb.append("\n视觉摘要: ").append(visualSummary);
        if (ocrText != null && !ocrText.isBlank()) {
            sb.append("\n图中文字(OCR): ").append(ocrText);
        }
        if (asset.surroundingCaption() != null && !asset.surroundingCaption().isBlank()
                && !visualSummary.contains(asset.surroundingCaption())) {
            sb.append("\n正文上下文: ").append(asset.surroundingCaption());
        }
        return sb.toString();
    }

    private record ParsedVision(String ocrText, String visualSummary) {}
}
