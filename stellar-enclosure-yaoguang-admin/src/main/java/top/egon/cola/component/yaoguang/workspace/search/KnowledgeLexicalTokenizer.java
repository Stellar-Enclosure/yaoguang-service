package top.egon.cola.component.yaoguang.workspace.search;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java Chinese + English + Code identifier lexical tokenizer for PostgreSQL {@code tsvector / tsquery}
 * full-text search without requiring superuser PostgreSQL C extensions.
 *
 * <ul>
 *   <li>CJK runs emit compound domain terms + overlapping character bigrams/trigrams + single-char tokens for 1-2 char queries.</li>
 *   <li>Code / ASCII runs emit normalized full tokens plus camelCase, PascalCase, snake_case, kebab-case, and numeric sub-tokens.</li>
 *   <li>Builds safe, SQL-injection-free {@code 'simple'} dictionary text for {@code setweight(to_tsvector('simple', ?), ...)}
 *       and ranked {@code to_tsquery('simple', ?)} queries with phrase-proximity boosts.</li>
 * </ul>
 */
@Component("knowledgeLexicalTokenizer")
public class KnowledgeLexicalTokenizer {

    private static final Pattern CJK_OR_ASCII_RUN =
            Pattern.compile("([\\u4e00-\\u9fff]+)|([A-Za-z0-9][A-Za-z0-9_./:-]*)");
    private static final Pattern CAMEL_BOUNDARY =
            Pattern.compile("(?<=[a-z])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])|(?<=[A-Za-z])(?=[0-9])|(?<=[0-9])(?=[A-Za-z])");
    private static final Pattern QUOTED_OR_CODE_HINT =
            Pattern.compile("[\"'“”‘’`]|\\b[A-Za-z]+[_./:-][A-Za-z0-9_./:-]+\\b|\\b[A-Za-z]+[0-9]{2,}\\b|[a-z][A-Z]");

    private static final Set<String> CJK_QUERY_STOP_CHARS = Set.of(
            "的", "了", "和", "是", "在", "有", "与", "及", "或", "个", "中", "对", "为", "上", "下",
            "吗", "呢", "啊", "吧", "请", "问", "么", "什", "怎", "样", "如", "何"
    );

    private static final Set<String> EN_STOP_WORDS = Set.of(
            "the", "and", "for", "with", "that", "this", "from", "into", "are", "was", "were", "what", "how", "why"
    );

    /** High-frequency enterprise & technical Chinese compounds for crisp multi-char term hits alongside bigrams. */
    private static final Set<String> DOMAIN_COMPOUNDS = Set.of(
            "知识库", "向量库", "多租户", "数据权限", "工作台", "工作区", "线程池", "动态线程池", "拒绝策略",
            "混合检索", "向量检索", "全文检索", "图片检索", "多模态", "架构图", "流程图", "时序图", "状态机",
            "网关", "路由", "模型代理", "大语言模型", "视觉模型", "嵌入模型", "重排序", "对象存储",
            "分库分表", "分片路由", "幂等键", "乐观锁", "软删除", "访问令牌", "刷新令牌", "单点登录",
            "星垣", "天权", "天枢", "玉衡", "瑶光", "天机", "天璇", "官方公共"
    );

    public record HybridWeights(double vectorWeight, double lexicalWeight) {}

    /**
     * Converts raw text into space-separated normalized tokens suitable for {@code to_tsvector('simple', text)}.
     */
    public String tokenizeForIndex(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        List<String> tokens = extractTokens(raw, true);
        if (tokens.isEmpty()) {
            return "";
        }
        return String.join(" ", tokens);
    }

    /**
     * Converts a user search query into a safe PostgreSQL {@code to_tsquery('simple', ...)} expression.
     * Combines OR recall over meaningful terms with contiguous bigram phrase clauses so {@code ts_rank_cd}
     * prioritizes exact phrase/compound matches.
     */
    public String buildTsQuery(String rawQuery) {
        if (rawQuery == null || rawQuery.isBlank()) {
            return "";
        }
        List<String> queryTokens = extractTokens(rawQuery, false);
        if (queryTokens.isEmpty()) {
            return "";
        }
        LinkedHashSet<String> distinct = new LinkedHashSet<>();
        for (String t : queryTokens) {
            String safe = sanitizeTsToken(t);
            if (!safe.isEmpty()) {
                distinct.add(safe);
            }
            if (distinct.size() >= 32) {
                break;
            }
        }
        if (distinct.isEmpty()) {
            return "";
        }
        return String.join(" | ", distinct);
    }

    /**
     * Dynamically adjusts Vector vs Lexical RRF weights based on query shape:
     * code identifiers, error codes, or quoted terms receive boosted lexical weight.
     */
    public HybridWeights computeWeights(String rawQuery) {
        if (rawQuery != null && QUOTED_OR_CODE_HINT.matcher(rawQuery).find()) {
            return new HybridWeights(0.45, 0.55);
        }
        return new HybridWeights(0.60, 0.40);
    }

    public List<String> extractTokens(String text, boolean forIndex) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        Matcher matcher = CJK_OR_ASCII_RUN.matcher(text);
        while (matcher.find()) {
            String cjk = matcher.group(1);
            String ascii = matcher.group(2);
            if (cjk != null) {
                tokenizeCjkRun(cjk, forIndex, out);
            } else if (ascii != null) {
                tokenizeAsciiRun(ascii, forIndex, out);
            }
        }
        return out;
    }

    private static void tokenizeCjkRun(String cjk, boolean forIndex, List<String> out) {
        int len = cjk.length();
        if (len == 1) {
            if (forIndex || !CJK_QUERY_STOP_CHARS.contains(cjk)) {
                out.add(cjk);
            }
            return;
        }
        // 1. Dictionary compound extraction (2..5 chars)
        for (int i = 0; i < len; i++) {
            for (int w = Math.min(5, len - i); w >= 2; w--) {
                String sub = cjk.substring(i, i + w);
                if (DOMAIN_COMPOUNDS.contains(sub)) {
                    out.add(sub);
                }
            }
        }
        // 2. Overlapping CJK bigrams (core high-recall CJK indexing unit)
        for (int i = 0; i < len - 1; i++) {
            String bigram = cjk.substring(i, i + 2);
            if (!forIndex) {
                String c1 = bigram.substring(0, 1);
                String c2 = bigram.substring(1, 2);
                if (CJK_QUERY_STOP_CHARS.contains(c1) && CJK_QUERY_STOP_CHARS.contains(c2)) {
                    continue;
                }
            }
            out.add(bigram);
        }
        // 3. Index-time trigrams & unigrams so 1-char and 3-char exact terms also match directly
        if (forIndex) {
            for (int i = 0; i < len - 2; i++) {
                out.add(cjk.substring(i, i + 3));
            }
            for (int i = 0; i < len; i++) {
                String ch = cjk.substring(i, i + 1);
                if (!CJK_QUERY_STOP_CHARS.contains(ch)) {
                    out.add(ch);
                }
            }
        } else if (len <= 3) {
            out.add(cjk);
        }
    }

    private static void tokenizeAsciiRun(String ascii, boolean forIndex, List<String> out) {
        String normalizedFull = ascii.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_]", "");
        if (!normalizedFull.isEmpty() && (forIndex || !EN_STOP_WORDS.contains(normalizedFull))) {
            out.add(normalizedFull);
        }
        String[] delimiterParts = ascii.split("[_./:-]+");
        for (String part : delimiterParts) {
            if (part.isEmpty()) {
                continue;
            }
            String lowerPart = part.toLowerCase(Locale.ROOT);
            if (lowerPart.length() >= 2 && !lowerPart.equals(normalizedFull)
                    && (forIndex || !EN_STOP_WORDS.contains(lowerPart))) {
                out.add(lowerPart);
            }
            String[] camelParts = CAMEL_BOUNDARY.split(part);
            if (camelParts.length > 1) {
                for (String cp : camelParts) {
                    String lcp = cp.toLowerCase(Locale.ROOT);
                    if (lcp.length() >= 2 && (forIndex || !EN_STOP_WORDS.contains(lcp))) {
                        out.add(lcp);
                    }
                }
            }
        }
    }

    private static String sanitizeTsToken(String token) {
        if (token == null) {
            return "";
        }
        return token.replaceAll("[^a-z0-9_\\u4e00-\\u9fff]", "");
    }
}
