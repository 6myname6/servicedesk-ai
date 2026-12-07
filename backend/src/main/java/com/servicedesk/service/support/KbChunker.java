package com.servicedesk.service.support;

import java.util.ArrayList;
import java.util.List;

import org.springframework.stereotype.Component;

/**
 * 知识库标题感知分块器（K-02）。
 *
 * <p>
 * 属于 service.support 的纯规则组件：输入标题与正文，输出待入库的分块草稿，
 * 不访问数据库、不调用模型，边界完全由单测覆盖。
 * </p>
 *
 * <p>
 * 三条口径来自开发文档 7.17：优先按 Markdown / 章节标题切；单块约 400-600 token、
 * 重叠 80-120 token；块首拼「文章标题 > 章节标题」前缀。
 * </p>
 */
@Component
public class KbChunker {

    /** 单块目标 token 上限，超过就收块。 */
    private static final int TARGET_TOKENS = 600;

    /** 相邻块重叠的目标 token 数，落在 80-120 区间内。 */
    private static final int OVERLAP_TOKENS = 100;

    /** 无可切分段落时的兜底字符数，约等于 600 token。 */
    private static final int HARD_CUT_CHARS = 600;

    /** 标题分隔符，与契约「文章标题 > 章节标题」一致。 */
    private static final String TITLE_SEPARATOR = " > ";

    /**
     * 把正文切成有序分块。
     *
     * @param articleTitle 文章标题，用于拼接块首前缀；可为空
     * @param content      正文，可为空
     * @return 按章节顺序排列的分块草稿；正文为空时返回空列表
     */
    public List<Draft> split(String articleTitle, String content) {
        if (content == null || content.isBlank()) {
            return List.of();
        }
        String title = articleTitle == null ? "" : articleTitle.trim();
        List<Draft> drafts = new ArrayList<>();
        for (Section section : sections(content)) {
            buildChunks(title, section.heading(), splitLongParagraphs(section.body()), drafts);
        }
        return drafts;
    }

    /**
     * 按 token 预算装桶：装满就收块，并用上一块的尾部段落做重叠种子。
     *
     * <p>
     * 块内容用段落列表而不是字符串缓冲维护，否则重叠取尾时无法按段落边界回退，
     * 只能退化成整块重复或完全无重叠。
     * </p>
     *
     * @param title      文章标题
     * @param heading    章节标题，可为 null
     * @param paragraphs 段落列表
     * @param drafts     结果集合，chunk_no 取「已有块数 + 1」
     */
    private void buildChunks(String title, String heading, List<String> paragraphs, List<Draft> drafts) {
        List<String> parts = new ArrayList<>();
        int currentTokens = 0;
        for (String paragraph : paragraphs) {
            int paragraphTokens = estimateTokens(paragraph);
            if (currentTokens > 0 && currentTokens + paragraphTokens > TARGET_TOKENS) {
                addDraft(title, heading, parts, drafts);
                parts = overlapTail(parts);
                currentTokens = parts.stream().mapToInt(this::estimateTokens).sum();
            }
            parts.add(paragraph);
            currentTokens += paragraphTokens;
        }
        addDraft(title, heading, parts, drafts);
    }

    /**
     * 从块尾倒取若干段落，累计不超过重叠预算。
     *
     * @param parts 上一块的段落列表
     * @return 作为下一块种子的段落副本；首段就超预算时返回空列表
     */
    private List<String> overlapTail(List<String> parts) {
        List<String> tail = new ArrayList<>();
        int tokens = 0;
        for (int i = parts.size() - 1; i >= 0; i--) {
            int paragraphTokens = estimateTokens(parts.get(i));
            if (tokens + paragraphTokens > OVERLAP_TOKENS) {
                break;
            }
            tail.add(0, parts.get(i));
            tokens += paragraphTokens;
        }
        return tail;
    }

    /**
     * 去重后写入一条草稿：块首拼标题前缀，token 数按最终内容估算。
     *
     * @param title   文章标题
     * @param heading 章节标题，可为 null
     * @param parts   块内段落
     * @param drafts  结果集合
     */
    private void addDraft(String title, String heading, List<String> parts, List<Draft> drafts) {
        String text = String.join("\n", parts).strip();
        if (text.isEmpty()) {
            return;
        }
        String prefix = title;
        if (heading != null && !heading.isBlank()) {
            prefix = title.isEmpty() ? heading : title + TITLE_SEPARATOR + heading;
        }
        String content = prefix.isEmpty() ? text : prefix + '\n' + text;
        drafts.add(new Draft(drafts.size() + 1, heading, content, estimateTokens(content)));
    }

    /**
     * 粗略估算 token 数：CJK 按 1 字 1 token，其余非空白字符按 4 字符 1 token。
     *
     * <p>
     * 只用于分块调参与排障，不参与计量——真实 token 由供应商返回。
     * </p>
     *
     * @param text 文本
     * @return 估算 token 数
     */
    private int estimateTokens(String text) {
        int cjk = 0;
        int other = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c >= '\u4e00' && c <= '\u9fff') {
                cjk++;
            } else if (!Character.isWhitespace(c)) {
                other++;
            }
        }
        return cjk + other / 4;
    }

    /**
     * 把超长段落先切成不超过兜底字符数的片段，避免单个段落撑爆一块。
     *
     * @param body 章节正文
     * @return 段落列表，空行已丢弃
     */
    private List<String> splitLongParagraphs(String body) {
        List<String> paragraphs = new ArrayList<>();
        for (String paragraph : body.split("\n\\s*\n")) {
            String text = paragraph.strip();
            if (text.isEmpty()) {
                continue;
            }
            for (int from = 0; from < text.length(); from += HARD_CUT_CHARS) {
                paragraphs.add(text.substring(from, Math.min(from + HARD_CUT_CHARS, text.length())));
            }
        }
        return paragraphs;
    }

    /**
     * 按 Markdown 标题行切章节；标题行本身不进入正文，只作为 {@link Section#heading()}。
     *
     * @param content 已确认非空的正文
     * @return 有序章节；没有标题行时整篇是一个 heading 为 null 的章节
     */
    private List<Section> sections(String content) {
        List<Section> sections = new ArrayList<>();
        String heading = null;
        StringBuilder body = new StringBuilder();
        String normalized = content.replace("\r\n", "\n").replace('\r', '\n');
        for (String line : normalized.split("\n")) {
            String trimmed = line.strip();
            if (isHeading(trimmed)) {
                appendSection(sections, heading, body);
                heading = trimmed.replaceFirst("^#{1,6}\\s*", "").strip();
                continue;
            }
            body.append(line).append('\n');
        }
        appendSection(sections, heading, body);
        return sections;
    }

    /**
     * 收拢一个章节，空白章节直接丢弃。
     *
     * @param sections 结果集合
     * @param heading  章节标题，可为 null
     * @param body     章节正文缓冲，收拢后清空
     */
    private void appendSection(List<Section> sections, String heading, StringBuilder body) {
        String text = body.toString().strip();
        if (!text.isEmpty()) {
            sections.add(new Section(heading, text));
        }
        body.setLength(0);
    }

    /**
     * 判断一行是否为 Markdown 标题。
     *
     * @param line 去掉首尾空白的整行
     * @return 以 1-6 个 # 开头且后面有内容时为 true
     */
    private boolean isHeading(String line) {
        return line.matches("#{1,6}\\s+\\S.*");
    }

    /**
     * 章节中间态，只在切分过程中使用。
     *
     * @param heading 章节标题，可为 null
     * @param body    章节正文
     */
    private record Section(String heading, String body) {
    }

    /**
     * 分块草稿，与 {@code kb_chunk} 的业务字段一一对应（不含 id / 向量 / 创建时间）。
     *
     * @param chunkNo    块序号，从 1 起
     * @param heading    章节标题，可为 null
     * @param content    已拼好标题前缀的块正文
     * @param tokenCount 估算 token 数
     */
    public record Draft(int chunkNo, String heading, String content, int tokenCount) {
    }
}
