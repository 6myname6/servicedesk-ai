package com.servicedesk.service.support;

import com.servicedesk.common.exception.BusinessException;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.encryption.AccessPermission;
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 知识库文档正文抽取器的单元测试（K-02a）。
 *
 * <p>
 * 属于纯函数层测试：直接 new 出抽取器，不启动 Spring、不触网。文档样本在用例内用
 * PDFBox / POI 现场生成，避免把二进制夹具提交进仓库。覆盖三种格式的正常抽取，
 * 以及四类失败：加密 PDF、损坏 PDF、空字节、不支持的扩展名。
 * </p>
 *
 * <p>
 * 重点守住两件事：Tika 的默认 100k 字符限制不能生效（长文档不能被误判为失败），
 * 以及 GBK 编码的 Markdown 不能静默乱码——后者是选用 Tika 编码探测模块的直接收益。
 * </p>
 */
class KbDocumentTextExtractorTest {

    /** 被测抽取器，无外部依赖，可直接构造。 */
    private final KbDocumentTextExtractor extractor = new KbDocumentTextExtractor();

    /**
     * UTF-8 的 Markdown 原样抽出。
     */
    @Test
    @DisplayName("markdown：UTF-8 中文原文可完整抽出")
    void shouldExtractUtf8Markdown() {
        String content = "# 空压机保养\n\n每 500 小时更换一次滤芯。";
        String text = extractor.extract("md", content.getBytes(StandardCharsets.UTF_8));
        assertThat(text).contains("空压机保养").contains("每 500 小时更换一次滤芯");
    }

    /**
     * GBK 的 Markdown 按探测到的编码解码，不出现乱码。
     */
    @Test
    @DisplayName("markdown：GBK 编码不乱码")
    void shouldDetectGbkMarkdown() {
        String content = "空压机异响排查：首先检查进气阀是否卡滞，再检查皮带张紧度，"
                + "最后确认主机轴承润滑是否充足。若仍有金属摩擦声，请立即停机并联系厂家。";
        byte[] gbkBytes = content.getBytes(Charset.forName("GBK"));

        String text = extractor.extract("md", gbkBytes);

        assertThat(text).contains("空压机异响排查").contains("停机并联系厂家");
    }

    /**
     * docx 的段落文字可抽出。
     *
     * @throws IOException 生成样本失败
     */
    @Test
    @DisplayName("docx：段落文字可抽出")
    void shouldExtractDocx() throws IOException {
        byte[] bytes = buildDocx("空压机保养手册", "每 500 小时更换滤芯");
        String text = extractor.extract("docx", bytes);
        assertThat(text).contains("空压机保养手册").contains("每 500 小时更换滤芯");
    }

    /**
     * PDF 文本层可抽出。
     *
     * @throws IOException 生成样本失败
     */
    @Test
    @DisplayName("pdf：文本层可抽出")
    void shouldExtractPdf() throws IOException {
        byte[] bytes = buildPdf("Air compressor maintenance guide");
        String text = extractor.extract("pdf", bytes);
        assertThat(text).contains("Air compressor maintenance guide");
    }

    /**
     * 超过 100k 字符的长文档不会被 Tika 的写入上限打断。
     *
     * <p>
     * BodyContentHandler 默认只收 100k 字符，超出抛 SAXException；
     * 这条用例确保抽取器传的是 -1。
     * </p>
     */
    @Test
    @DisplayName("pdf：超长文档不被写入上限截断")
    void shouldNotHitWriteLimit() throws IOException {
        byte[] bytes = buildPdf("A".repeat(120_000));
        String text = extractor.extract("pdf", bytes);
        assertThat(text).hasSizeGreaterThan(100_000);
    }

    /**
     * 带用户口令的加密 PDF 返回 400 加密提示。
     *
     * @throws IOException 生成样本失败
     */
    @Test
    @DisplayName("pdf：加密文档返回 400 并提示已加密")
    void shouldRejectEncryptedPdf() throws IOException {
        byte[] bytes = buildEncryptedPdf();
        assertThatThrownBy(() -> extractor.extract("pdf", bytes))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("加密");
    }

    /**
     * 损坏的 PDF 返回 400 解析失败，不透出 PDFBox 堆栈。
     */
    @Test
    @DisplayName("pdf：损坏文件返回 400 解析失败")
    void shouldRejectBrokenPdf() {
        byte[] bytes = "this is not a pdf".getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> extractor.extract("pdf", bytes))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("解析失败");
    }

    /**
     * 空字节直接返回 400。
     */
    @Test
    @DisplayName("空内容：返回 400")
    void shouldRejectEmptyBytes() {
        assertThatThrownBy(() -> extractor.extract("md", new byte[0]))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("文件内容为空");
    }

    /**
     * 白名单外的扩展名返回 400。
     */
    @Test
    @DisplayName("不支持的扩展名：返回 400")
    void shouldRejectUnsupportedExtension() {
        assertThatThrownBy(() -> extractor.extract("txt", "hello".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("不支持的文档类型");
    }

    /**
     * 生成一份只含指定段落的 docx。
     *
     * <p>
     * 手工拼最小 OOXML 包，不依赖 POI 的 schema 类：Tika 的微软模块显式排除了
     * {@code poi-ooxml-lite}，用 POI 的 {@code XWPFDocument} 造样本会直接
     * {@code NoClassDefFoundError}，而生产侧走的是 Tika 自带的 OOXML 解析器。
     * </p>
     *
     * @param lines 段落文字
     * @return docx 字节
     * @throws IOException 写出失败
     */
    private byte[] buildDocx(String... lines) throws IOException {
        StringBuilder body = new StringBuilder();
        for (String line : lines) {
            body.append("<w:p><w:r><w:t>").append(line).append("</w:t></w:r></w:p>");
        }
        String documentXml = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
                + "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\">"
                + "<w:body>" + body + "</w:body></w:document>";
        String contentTypes = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
                + "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">"
                + "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>"
                + "<Default Extension=\"xml\" ContentType=\"application/xml\"/>"
                + "<Override PartName=\"/word/document.xml\" "
                + "ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/>"
                + "</Types>";
        String relationships = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
                + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                + "<Relationship Id=\"rId1\" "
                + "Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" "
                + "Target=\"word/document.xml\"/>"
                + "</Relationships>";

        try (ByteArrayOutputStream out = new ByteArrayOutputStream();
                ZipOutputStream zip = new ZipOutputStream(out)) {
            writeZipEntry(zip, "[Content_Types].xml", contentTypes);
            writeZipEntry(zip, "_rels/.rels", relationships);
            writeZipEntry(zip, "word/document.xml", documentXml);
            zip.finish();
            return out.toByteArray();
        }
    }

    /**
     * 向 docx 包写一个 UTF-8 文本条目。
     *
     * @param zip    压缩包
     * @param name   条目名
     * @param content 文本内容
     * @throws IOException 写出失败
     */
    private void writeZipEntry(ZipOutputStream zip, String name, String content) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(content.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }

    /**
     * 生成一份只含指定文本的 PDF（Helvetica，仅支持 ASCII）。
     *
     * @param text 页面文字
     * @return PDF 字节
     * @throws IOException 写出失败
     */
    private byte[] buildPdf(String text) throws IOException {
        try (PDDocument document = new PDDocument();
                ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDPage page = new PDPage();
            document.addPage(page);
            try (PDPageContentStream stream = new PDPageContentStream(document, page)) {
                stream.beginText();
                stream.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 10);
                stream.newLineAtOffset(40, 700);
                stream.showText(text);
                stream.endText();
            }
            document.save(out);
            return out.toByteArray();
        }
    }

    /**
     * 生成一份带用户口令的加密 PDF。
     *
     * @return PDF 字节
     * @throws IOException 写出失败
     */
    private byte[] buildEncryptedPdf() throws IOException {
        try (PDDocument document = new PDDocument();
                ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDPage page = new PDPage();
            document.addPage(page);
            try (PDPageContentStream stream = new PDPageContentStream(document, page)) {
                stream.beginText();
                stream.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 10);
                stream.newLineAtOffset(40, 700);
                stream.showText("secret");
                stream.endText();
            }
            StandardProtectionPolicy policy = new StandardProtectionPolicy(
                    "owner-password", "user-password", new AccessPermission());
            policy.setEncryptionKeyLength(128);
            document.protect(policy);
            document.save(out);
            return out.toByteArray();
        }
    }
}
