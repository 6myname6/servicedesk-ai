package com.servicedesk.service.support;

import com.servicedesk.common.exception.BusinessException;
import lombok.extern.slf4j.Slf4j;
import org.apache.tika.detect.DefaultEncodingDetector;
import org.apache.tika.detect.EncodingDetector;
import org.apache.tika.detect.EncodingResult;
import org.apache.tika.exception.EncryptedDocumentException;
import org.apache.tika.exception.TikaException;
import org.apache.tika.io.TikaInputStream;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.parser.ParseContext;
import org.apache.tika.parser.Parser;
import org.apache.tika.parser.microsoft.ooxml.OOXMLParser;
import org.apache.tika.parser.pdf.PDFParser;
import org.apache.tika.sax.BodyContentHandler;
import org.springframework.stereotype.Component;
import org.xml.sax.SAXException;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;

/**
 * 知识库文档正文抽取器（K-02a）。
 *
 * <p>
 * 属于 service.support 层的解析器：只把字节转成纯文本，不访问数据库、不依赖用户上下文，
 * 因此可被单测直接构造覆盖。支持扩展名与 {@code FileBizType.KB} 的白名单一致：pdf / docx / md。
 * </p>
 *
 * <p>
 * 三种格式分两条路：pdf/docx 走 Tika 的具体 Parser，类型由扩展名白名单确定，不做类型探测；
 * md 走编码探测后直接解码，规避 Markdown 没有统一 media type 导致解析落空的风险。
 * </p>
 *
 * <p>
 * 线程安全：{@link PDFParser} / {@link OOXMLParser} 无状态可复用，构造一次即可；
 * {@link Metadata} / {@link ParseContext} 每次调用新建，不可共享。
 * </p>
 */
@Slf4j
@Component
public class KbDocumentTextExtractor {

    /** PDF 解析器，Tika 内部基于 PDFBox 3.x。 */
    private final Parser pdfParser = new PDFParser();

    /** docx 解析器，Tika 内部基于 POI。 */
    private final Parser ooxmlParser = new OOXMLParser();

    /** 编码探测器，含 BOM、UTF-8 校验与 Mojibuster 多语言统计探测。 */
    private final EncodingDetector encodingDetector = new DefaultEncodingDetector();

    /**
     * 按扩展名抽取正文。
     *
     * @param extension 小写扩展名，不含点，例如 {@code pdf}
     * @param bytes     文件字节，不可为 null
     * @return 纯文本，不返回 null；空文本由调用方判定为失败
     * @throws BusinessException 扩展名不支持、文档加密、文件损坏或编码无法识别时抛出 400
     */
    public String extract(String extension, byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            throw new BusinessException(400, "文件内容为空或无法解析");
        }
        String normalized = extension == null ? "" : extension.toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "md" -> decodeMarkdown(bytes);
            case "pdf" -> parse(pdfParser, "PDF", bytes);
            case "docx" -> parse(ooxmlParser, "Word", bytes);
            default -> throw new BusinessException(400, "不支持的文档类型: " + normalized);
        };
    }

    /**
     * 用具体 Parser 抽取正文。
     *
     * <p>
     * writeLimit 必须传 -1：默认构造只收 100k 字符，超出会抛 {@code SAXException}，
     * 一篇长手册就会被误判成解析失败。
     * </p>
     *
     * @param parser 具体解析器
     * @param label  面向用户的格式名，用于拼错误提示
     * @param bytes  文件字节
     * @return 正文文本
     */
    private String parse(Parser parser, String label, byte[] bytes) {
        BodyContentHandler handler = new BodyContentHandler(-1);
        Metadata metadata = new Metadata();
        try (TikaInputStream stream = TikaInputStream.get(bytes)) {
            parser.parse(stream, handler, metadata, new ParseContext());
            return handler.toString();
        } catch (EncryptedDocumentException e) {
            log.warn("{}文档已加密，size={}", label, bytes.length);
            throw new BusinessException(400, label + "已加密，请上传未加密文件");
        } catch (TikaException | SAXException | IOException e) {
            log.warn("{}文档解析失败，size={}", label, bytes.length, e);
            throw new BusinessException(400, label + "解析失败，请确认文件未损坏");
        }
    }

    /**
     * 解码 Markdown 文本。
     *
     * <p>
     * 不硬编码 UTF-8：Windows 上另存为 GBK 的 .md 会被探测出来，否则中文整篇乱码且不报错，
     * 坏数据静默入库后检索永远命中不到。
     * </p>
     *
     * @param bytes 文件字节
     * @return 解码后的文本
     */
    private String decodeMarkdown(byte[] bytes) {
        Metadata metadata = new Metadata();
        try (TikaInputStream stream = TikaInputStream.get(bytes)) {
            List<EncodingResult> results = encodingDetector.detect(stream, metadata, new ParseContext());
            Charset charset = results.isEmpty() ? StandardCharsets.UTF_8 : results.get(0).getDecodeAs();
            return new String(bytes, charset);
        } catch (IOException e) {
            log.warn("Markdown编码探测失败，size={}", bytes.length, e);
            throw new BusinessException(400, "无法识别Markdown文件编码");
        }
    }
}
