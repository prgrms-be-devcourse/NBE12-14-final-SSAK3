package com.react.report.export;

import com.react.ai.security.HostAuthentication;
import com.react.global.response.ApiResponse;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/report-exports")
@RequiredArgsConstructor
public class ReportExportController {
    private final ReportExportService exports;
    private final ExportDownload download;
    private final HostAuthentication hosts;

    public record Create(@NotNull UUID requestKey, @NotNull @Size(min = 1, max = 20) List<@NotNull @Positive Long> roomIds) {}
    public record Retry(@NotNull UUID requestKey) {}

    @PostMapping
    @ResponseStatus(HttpStatus.ACCEPTED)
    public ApiResponse<ExportView> create(@Valid @RequestBody Create input, Authentication authentication) {
        return ApiResponse.of(exports.create(hosts.requireHostEmail(authentication), input.requestKey(), input.roomIds()));
    }

    @GetMapping
    public ApiResponse<ExportView.Page> history(@RequestParam(defaultValue = "0") int page, Authentication authentication) {
        return ApiResponse.of(exports.history(hosts.requireHostEmail(authentication), page));
    }

    @GetMapping("/{id}")
    public ApiResponse<ExportView> detail(@PathVariable long id, Authentication authentication) {
        return ApiResponse.of(exports.detail(hosts.requireHostEmail(authentication), id));
    }

    @PostMapping("/{id}/retry")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public ApiResponse<ExportView> retry(@PathVariable long id, @Valid @RequestBody Retry input, Authentication authentication) {
        return ApiResponse.of(exports.retry(hosts.requireHostEmail(authentication), id, input.requestKey()));
    }

    @GetMapping("/{id}/download")
    public void download(@PathVariable long id, Authentication authentication, HttpServletResponse response) throws IOException {
        download.write(hosts.requireHostEmail(authentication), id, response);
    }
}
