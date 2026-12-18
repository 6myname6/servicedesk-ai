package com.servicedesk.service.ai.impl;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.entity.enums.AiScene;

import lombok.extern.slf4j.Slf4j;

/**
 * 提示词装载器：按场景或提示词名读取 {@code resources/prompts/{name}.md}，并按段取用。
 *
 * <p>
 * 属于 AI 场景内部的支撑组件。场景名取 {@link AiScene} 的小写形式，
 * 新增场景只需加同名 md 文件，不再为每个场景写一个 Loader 类；
 * 同场景下的辅助提示词（如领域外拒答的 {@code rag-refuse.md}）按名称直接加载。
 * </p>
 *
 * <p>
 * 文件格式有两种，装载器都支持：
 * </p>
 *
 * <ul>
 * <li><b>整份即 system</b>：如 {@code classify.md}，没有段标记，请求 {@link Section#SYSTEM} 返回全文；</li>
 * <li><b>分段</b>：用单独一行 {@code # SYSTEM} / {@code # USER} 分隔，如 {@code suggest.md}；
 * 段标记本身不进入内容，首个标记之前的内容按 system 处理。</li>
 * </ul>
 *
 * <p>
 * 按场景缓存解析结果：文件随 jar 打包、运行期不会变，读到内存后不再重复 IO 与解析。
 * 用 {@link ConcurrentHashMap} 而不是锁，两个线程同时首次读取只是多读一次，结果幂等。
 * </p>
 */
@Slf4j
@Component
public class PromptLoader {

    /** 提示词所在目录，相对于 classpath 根 */
    private static final String PROMPT_DIR = "prompts/";

    /** 提示词文件扩展名 */
    private static final String PROMPT_SUFFIX = ".md";

    /** 段标记：整行只有一到六个 # 加 SYSTEM 或 USER，忽略大小写 */
    private static final Pattern SECTION_HEADING = Pattern.compile("^#{1,6}\\s*(SYSTEM|USER)$",
            Pattern.CASE_INSENSITIVE);

    /** 提示词名（小写）→ 已解析的提示词；缺失即未加载 */
    private final Map<String, ParsedPrompt> cache = new ConcurrentHashMap<>();

    /**
     * 按场景与段取出提示词。
     *
     * @param scene   场景枚举，不能为空
     * @param section 段，SYSTEM 或 USER，不能为空
     * @return 去掉首尾空白的段内容
     * @throws BusinessException 文件缺失、内容为空或该段缺失时抛出 503
     */
    public String loadSection(AiScene scene, Section section) {
        Objects.requireNonNull(scene, "提示词场景不能为空");
        return loadSection(scene.name(), section);
    }

    /**
     * 按提示词名与段取出提示词，用于同场景下的辅助提示词（如 {@code rag-refuse}）。
     *
     * @param promptName 提示词名，对应 {@code resources/prompts/{name}.md}，忽略大小写
     * @param section    段，SYSTEM 或 USER，不能为空
     * @return 去掉首尾空白的段内容
     * @throws BusinessException 文件缺失、内容为空或该段缺失时抛出 503
     */
    public String loadSection(String promptName, Section section) {
        Objects.requireNonNull(promptName, "提示词名称不能为空");
        Objects.requireNonNull(section, "提示词段不能为空");
        String normalized = promptName.toLowerCase(Locale.ROOT);
        ParsedPrompt parsed = prompt(normalized);
        String content = section == Section.SYSTEM ? parsed.system() : parsed.user();
        if (content == null || content.isBlank()) {
            log.error("提示词段缺失，prompt={},section={}", normalized, section);
            throw new BusinessException(503, "AI服务暂不可用，请稍后重试");
        }
        return content;
    }

    /**
     * 取提示词的解析结果，未加载时读文件并解析。
     *
     * @param promptName 已转小写的提示词名
     * @return 解析后的提示词
     */
    private ParsedPrompt prompt(String promptName) {
        ParsedPrompt cached = cache.get(promptName);
        if (cached != null) {
            return cached;
        }
        ParsedPrompt loaded = parse(read(promptName));
        ParsedPrompt previous = cache.putIfAbsent(promptName, loaded);
        return previous == null ? loaded : previous;
    }

    /**
     * 从 classpath 读取提示词原文。
     *
     * <p>
     * 文件缺失按 503 而不是 500：提示词随包发布，缺文件说明构建或部署不完整，
     * 对前端而言结果同样是「AI 不可用」，不需要暴露内部路径。
     * </p>
     *
     * @param promptName 已转小写的提示词名
     * @return 去掉首尾空白的原文
     * @throws BusinessException 读取失败或内容为空时抛出 503
     */
    private String read(String promptName) {
        String path = PROMPT_DIR + promptName + PROMPT_SUFFIX;
        ClassPathResource resource = new ClassPathResource(path);
        try (InputStream in = resource.getInputStream()) {
            String content = new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
            if (content.isEmpty()) {
                log.error("提示词为空，prompt={},path={}", promptName, path);
                throw new BusinessException(503, "AI服务暂不可用，请稍后重试");
            }
            return content;
        } catch (IOException e) {
            log.error("提示词加载失败，prompt={},path={}", promptName, path, e);
            throw new BusinessException(503, "AI服务暂不可用，请稍后重试");
        }
    }

    /**
     * 按段标记切分原文；没有标记时整份归入 system。
     *
     * <p>
     * 只在「段标记占满整行」时才切分，正文里出现的 {@code # 输出要求} 这类小节标题不会被误判，
     * 因此 prompt 内部仍可自由使用 Markdown 层级。
     * </p>
     *
     * @param raw 提示词原文
     * @return 解析结果，缺失的段为 null
     */
    private ParsedPrompt parse(String raw) {
        StringBuilder system = new StringBuilder();
        StringBuilder user = new StringBuilder();
        StringBuilder target = system;
        for (String line : raw.split("\n")) {
            Matcher matcher = SECTION_HEADING.matcher(line.strip());
            if (matcher.matches()) {
                target = "USER".equalsIgnoreCase(matcher.group(1)) ? user : system;
                continue;
            }
            target.append(line).append('\n');
        }
        return new ParsedPrompt(blankToNull(system.toString()), blankToNull(user.toString()));
    }

    /**
     * 空白串归一为 null，便于判断「该段不存在」。
     *
     * @param value 原文
     * @return 去空白后的内容；全空白返回 null
     */
    private String blankToNull(String value) {
        String stripped = value.strip();
        return stripped.isEmpty() ? null : stripped;
    }

    /**
     * 提示词段。
     */
    public enum Section {

        /** 系统提示词，放角色与输出约束 */
        SYSTEM,

        /** 用户提示词模板，可含 {@code {placeholder}} 占位符 */
        USER
    }

    /**
     * 解析后的提示词，缺失的段为 null。
     *
     * @param system system 段
     * @param user   user 段
     */
    private record ParsedPrompt(String system, String user) {
    }
}
