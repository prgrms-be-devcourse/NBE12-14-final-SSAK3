package com.react.report.export.pdf;

import com.fasterxml.jackson.databind.JsonNode;
import com.openhtmltopdf.outputdevice.helper.BaseRendererBuilder.FontStyle;
import com.openhtmltopdf.outputdevice.helper.ExternalResourceControlPriority;
import com.openhtmltopdf.pdfboxout.PdfRendererBuilder;
import com.react.report.dto.LessonSheet;
import com.react.report.print.ReportPrintFont;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Objects;

/** 완료 보고서의 저장 본문만 사용한다. 파일의 위치와 수명은 호출자가 관리한다. */
@Component
public class PdfReportRenderer {
    private static final String DIRECTORY = "/report-export/";
    private static final String BOLD = "NanumGothic-Bold.ttf";

    private final String stylesheet;
    private final ReportPrintFont font;

    public PdfReportRenderer(ReportPrintFont font) throws IOException {
        this.font = font;
        try (var css = resource("report.css")) {
            stylesheet = new String(css.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    public void render(String title, Instant startedAt, Instant generatedAt, JsonNode content, LessonSheet sheet, Path output)
            throws IOException {
        if (content == null || !content.isObject() || (sheet == null && !content.hasNonNull("overview"))) {
            throw new IOException("완료된 보고서 본문을 읽을 수 없습니다.");
        }
        var document = new ReportPrintDocument(startedAt, font);
        var html = document.build(title, generatedAt, content, sheet, stylesheet);
        try (var stream = Files.newOutputStream(output)) {
            var renderer = new PdfRendererBuilder();
            renderer.withW3cDocument(html, null);
            renderer.useFont(ReportPrintFont::openRegular, "NanumGothic", 400, FontStyle.NORMAL, true);
            renderer.useFont(() -> resource(BOLD), "NanumGothic", 700, FontStyle.NORMAL, true);
            renderer.useExternalResourceAccessControl((uri, type) -> false,
                    ExternalResourceControlPriority.RUN_BEFORE_RESOLVING_URI);
            renderer.toStream(stream);
            renderer.run();
        }
    }

    private static InputStream resource(String name) {
        return Objects.requireNonNull(PdfReportRenderer.class.getResourceAsStream(DIRECTORY + name), name);
    }
}
