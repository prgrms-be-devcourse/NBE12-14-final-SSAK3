package com.react.report.print;

import com.react.report.dto.LessonSheet;
import com.react.report.dto.LessonSheet.Section;
import org.springframework.stereotype.Component;

import java.awt.Font;
import java.awt.FontFormatException;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/** 웹 수업 보고서와 PDF가 사용하는 나눔고딕의 문자 표시 범위. */
@Component
public final class ReportPrintFont {
    public static final String SUBSTITUTION_NOTE = "글꼴에 없는 문자는 대괄호 안에 유니코드 번호로 표시했습니다.";
    private final Font font;

    public ReportPrintFont() throws IOException, FontFormatException {
        try (var input = openRegular()) {
            font = Font.createFont(Font.TRUETYPE_FONT, input);
        }
    }

    public static InputStream openRegular() {
        String path = "/report-export/NanumGothic-Regular.ttf";
        return Objects.requireNonNull(ReportPrintFont.class.getResourceAsStream(path), path);
    }

    public String format(String value) {
        var text = new StringBuilder(value.length());
        value.codePoints().forEach(code -> {
            if (code == '\n' || code == '\t' || code == '\r' || (code >= 32 && font.canDisplay(code))) {
                text.appendCodePoint(code);
            } else {
                text.append("[U+").append(Integer.toHexString(code).toUpperCase(Locale.ROOT)).append(']');
            }
        });
        return text.toString();
    }

    public LessonSheet formatSections(List<Section> original, String recordNote) {
        var sections = new ArrayList<Section>(original.size());
        for (var section : original) {
            sections.add(new Section(format(section.title()), section.lines().stream().map(this::format).toList()));
        }
        if (!sections.equals(original)) {
            var basicInfo = sections.getFirst();
            var lines = new ArrayList<>(basicInfo.lines());
            lines.add(SUBSTITUTION_NOTE);
            sections.set(0, new Section(basicInfo.title(), List.copyOf(lines)));
        }
        return new LessonSheet(List.copyOf(sections), recordNote);
    }
}
