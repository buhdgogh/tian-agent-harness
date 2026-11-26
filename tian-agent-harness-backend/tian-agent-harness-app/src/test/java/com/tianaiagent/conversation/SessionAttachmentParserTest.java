package com.tianaiagent.conversation;

import com.tianaiagent.infrastructure.gateway.document.SessionTikaParser;
import com.tianaiagent.infrastructure.adapter.port.conversation.SessionAttachmentDocumentParser;
import com.tianaiagent.domain.agent.model.valobj.PersonalTool;
import com.tianaiagent.domain.agent.service.ToolCredentialService;
import com.tianaiagent.domain.conversation.adapter.port.SessionAttachmentParser;
import com.tianaiagent.domain.knowledge.adapter.port.DocumentSource.LoadedSource;
import com.tianaiagent.domain.knowledge.adapter.port.MultimodalDocumentParser;
import com.tianaiagent.domain.knowledge.adapter.port.MultimodalDocumentParser.ParseOptions;
import org.mockito.ArgumentCaptor;
import org.junit.jupiter.api.Test;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class SessionAttachmentParserTest {
    private final SessionTikaParser parser = new SessionTikaParser();
    private final MultimodalDocumentParser mineru = mock(MultimodalDocumentParser.class);
    private final MultimodalDocumentParser personal = mock(MultimodalDocumentParser.class);
    private final ToolCredentialService credentials = mock(ToolCredentialService.class);
    private final SessionAttachmentParser fallback = mock(SessionAttachmentParser.class);

    private SessionAttachmentDocumentParser mineruFirst() {
        when(credentials.resolve(anyString(), eq(PersonalTool.MINERU))).thenAnswer(call -> call.getArgument(0) + "-token");
        when(mineru.withToken(anyString())).thenReturn(personal);
        when(personal.isAvailable()).thenReturn(true);
        return new SessionAttachmentDocumentParser(mineru, credentials, fallback);
    }

    @Test void prefersMineruWithTheOwnersTokenAndOcrEnabled() {
        var combined = mineruFirst();
        byte[] bytes = {1, 2, 3};
        when(personal.parseUpload(any(), any())).thenReturn(" OCR resume text ");
        assertThat(combined.parse("alice", "resume.pdf", bytes)).isEqualTo("OCR resume text");
        var source = ArgumentCaptor.forClass(LoadedSource.class);
        var options = ArgumentCaptor.forClass(ParseOptions.class);
        verify(personal).parseUpload(source.capture(), options.capture());
        assertThat(source.getValue().fileName()).isEqualTo("resume.pdf");
        assertThat(source.getValue().bytes()).isEqualTo(bytes);
        assertThat(source.getValue().publicUri()).isNull();
        assertThat(options.getValue().ocr()).isTrue();
        verify(mineru).withToken("alice-token");
        verifyNoInteractions(fallback);
    }

    @Test void mineruFailureFallsBackToTheOriginalBytes() {
        var combined = mineruFirst();
        byte[] bytes = {4, 5};
        when(personal.parseUpload(any(), any())).thenThrow(new IllegalStateException("unavailable"));
        when(fallback.parse("report.docx", bytes)).thenReturn("Tika text");
        assertThat(combined.parse("alice", "report.docx", bytes)).isEqualTo("Tika text");
        var order = inOrder(personal, fallback);
        order.verify(personal).parseUpload(any(), any());
        order.verify(fallback).parse("report.docx", bytes);
    }

    @Test void emptyOrOversizedMineruResultsAlsoFallBack() {
        var combined = mineruFirst();
        when(fallback.parse(anyString(), any())).thenReturn("Tika text");
        for (String text : new String[]{null, "", "  ", "x".repeat(2_000_001)}) {
            when(personal.parseUpload(any(), any())).thenReturn(text);
            assertThat(combined.parse("alice", "report.pdf", new byte[0])).isEqualTo("Tika text");
        }
    }

    @Test void missingCredentialsSkipMineruAndBothParserFailuresRemainFailures() {
        var combined = mineruFirst();
        when(credentials.resolve("alice", PersonalTool.MINERU)).thenReturn("");
        when(personal.isAvailable()).thenReturn(false);
        when(fallback.parse(anyString(), any())).thenThrow(new IllegalStateException("no text"));
        assertThatThrownBy(() -> combined.parse("alice", "image.pdf", new byte[0]))
                .isInstanceOf(IllegalStateException.class);
        verify(personal, never()).parseUpload(any(), any());
        when(personal.isAvailable()).thenReturn(true);
        when(personal.parseUpload(any(), any())).thenThrow(new IllegalStateException("MinerU failed"));
        assertThatThrownBy(() -> combined.parse("alice", "image.pdf", new byte[0]))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test void eachUserGetsTheirOwnMineruClientAndResult() {
        var combined = mineruFirst();
        var bob = mock(MultimodalDocumentParser.class);
        when(mineru.withToken("bob-token")).thenReturn(bob);
        when(bob.isAvailable()).thenReturn(true);
        when(personal.parseUpload(any(), any())).thenReturn("Alice text");
        when(bob.parseUpload(any(), any())).thenReturn("Bob text");
        assertThat(combined.parse("alice", "resume.pdf", new byte[0])).isEqualTo("Alice text");
        assertThat(combined.parse("bob", "resume.pdf", new byte[0])).isEqualTo("Bob text");
        verify(credentials).resolve("alice", PersonalTool.MINERU);
        verify(credentials).resolve("bob", PersonalTool.MINERU);
        verifyNoInteractions(fallback);
    }

    @Test void localParsingRemainsAvailableWithoutMcpOrAnOwner() {
        when(fallback.parse(anyString(), any())).thenReturn("local text");
        var combined = new SessionAttachmentDocumentParser(null, null, fallback);
        assertThat(combined.parse("report.txt", new byte[0])).isEqualTo("local text");
    }

    @Test void exposesSafeHttpErrorsWhenBothParsersFail() {
        var combined = mineruFirst();
        when(fallback.parse(anyString(), any())).thenThrow(new IllegalStateException("private internal path"));
        for (String status : new String[]{"401", "403", "429", "503"}) {
            doThrow(new IllegalStateException("MinerU HTTP " + status)).when(personal).parseUpload(any(), any());
            assertThatThrownBy(() -> combined.parse("alice", "scan.pdf", new byte[0]))
                    .isInstanceOf(SessionAttachmentParser.ParsingException.class)
                    .hasMessageContaining("HTTP " + status).hasMessageContaining("Tika")
                    .hasMessageNotContaining("private internal path");
        }
    }

    @Test void neverExposesUpstreamMessagesTokensOrSignedUrls() {
        var combined = mineruFirst();
        when(personal.parseUpload(any(), any())).thenThrow(new IllegalStateException(
                "Bearer secret-token https://files.example.com/document?signature=private"));
        when(fallback.parse(anyString(), any())).thenThrow(new IllegalStateException("private content"));
        assertThatThrownBy(() -> combined.parse("alice", "scan.pdf", new byte[0]))
                .hasMessageContaining("MinerU 解析请求失败").hasMessageNotContaining("secret-token")
                .hasMessageNotContaining("signature").hasMessageNotContaining("private content");
    }

    @Test void extractsWordDocumentBody() throws Exception {
        byte[] document = zip(Map.of(
                "[Content_Types].xml", """
                        <Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
                        <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
                        <Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>
                        </Types>""",
                "_rels/.rels", """
                        <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                        <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/>
                        </Relationships>""",
                "word/document.xml", """
                        <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
                        <w:body><w:p><w:r><w:t>Private Word attachment 481</w:t></w:r></w:p></w:body></w:document>"""));
        assertThat(parser.parse("report.docx", document)).contains("Private Word attachment 481");
    }

    @Test void extractsSpreadsheetValues() throws Exception {
        try (var workbook = new org.apache.poi.xssf.usermodel.XSSFWorkbook(); var bytes = new ByteArrayOutputStream()) {
            var row = workbook.createSheet("Results").createRow(0);
            row.createCell(0).setCellValue("Revenue");
            row.createCell(1).setCellValue(7123);
            workbook.write(bytes);
            assertThat(parser.parse("report.xlsx", bytes.toByteArray())).contains("Revenue", "7123");
        }
    }

    @Test void extractsPdfTextWithoutExternalOcr() throws Exception {
        try (var pdf = new org.apache.pdfbox.pdmodel.PDDocument(); var bytes = new ByteArrayOutputStream()) {
            var page = new org.apache.pdfbox.pdmodel.PDPage();
            pdf.addPage(page);
            try (var content = new org.apache.pdfbox.pdmodel.PDPageContentStream(pdf, page)) {
                content.beginText();
                content.setFont(new org.apache.pdfbox.pdmodel.font.PDType1Font(
                        org.apache.pdfbox.pdmodel.font.Standard14Fonts.FontName.HELVETICA), 12);
                content.newLineAtOffset(50, 700);
                content.showText("Private PDF attachment 982");
                content.endText();
            }
            pdf.save(bytes);
            assertThat(parser.parse("report.pdf", bytes.toByteArray())).contains("Private PDF attachment 982");
        }
    }

    @Test void failsExplicitlyInsteadOfSilentlyTruncatingOversizedParsedText() {
        byte[] bytes = "x".repeat(2_000_001).getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> parser.parse("large.txt", bytes)).isInstanceOf(IllegalStateException.class);
    }

    private byte[] zip(Map<String, String> files) throws Exception {
        var output = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(output)) {
            for (var file : files.entrySet()) {
                zip.putNextEntry(new ZipEntry(file.getKey()));
                zip.write(file.getValue().getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return output.toByteArray();
    }
}
