package com.tianaiagent.infrastructure.gateway.document;

import com.tianaiagent.domain.conversation.adapter.port.SessionAttachmentParser;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.metadata.TikaCoreProperties;
import org.apache.tika.parser.AutoDetectParser;
import org.apache.tika.parser.ParseContext;
import org.apache.tika.sax.BodyContentHandler;
import java.io.ByteArrayInputStream;

/** Local, bounded parsing; independent from the knowledge-base parser and its configuration. */
public final class SessionTikaParser implements SessionAttachmentParser {
    @Override public String parse(String fileName, byte[] bytes) {
        try (var input = new ByteArrayInputStream(bytes)) {
            Metadata metadata = new Metadata();
            metadata.set(TikaCoreProperties.RESOURCE_NAME_KEY, fileName);
            var handler = new BodyContentHandler(2_000_000);
            var context = new ParseContext();
            // Do not launch external OCR processes or follow embedded attachments.
            var pdf = new org.apache.tika.parser.pdf.PDFParserConfig();
            pdf.setOcrStrategy(org.apache.tika.parser.pdf.PDFParserConfig.OCR_STRATEGY.NO_OCR);
            context.set(org.apache.tika.parser.pdf.PDFParserConfig.class, pdf);
            context.set(org.apache.tika.extractor.EmbeddedDocumentExtractor.class,
                    new org.apache.tika.extractor.EmbeddedDocumentExtractor() {
                        @Override public boolean shouldParseEmbedded(Metadata ignored) { return false; }
                        @Override public void parseEmbedded(java.io.InputStream stream, org.xml.sax.ContentHandler output,
                                Metadata embedded, boolean html) {}
                    });
            new AutoDetectParser().parse(input, handler, metadata, context);
            String text = handler.toString().replace("\r\n", "\n").strip();
            if (text.isBlank()) throw new IllegalArgumentException("附件没有可提取的正文");
            return text;
        } catch (Exception e) { throw new IllegalStateException("会话附件解析失败", e); }
    }
}
