package com.react.global.config;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.Paths;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import io.swagger.v3.oas.models.tags.Tag;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Configuration(proxyBeanMethods = false)
public class OpenApiConfig {

    private static final String CSRF_SCHEME = "csrf";
    private static final String ETC_TAG = "99. 기타";

    // Swagger UI 는 태그 순서대로, 태그 안에서는 경로 순서대로 API 를 보여준다.
    // 시연 흐름(인증 → 강연방 → 청중 → 소통 → STT·AI → 종료 → 보고서 → 탈퇴) 순서로 적는다.
    private static final List<Route> DEMO_ORDER = List.of(
            new Route("01. 인증", "GET", "/api/v1/auth/csrf"),
            new Route("01. 인증", "POST", "/api/v1/auth/signup"),
            new Route("01. 인증", "POST", "/api/v1/auth/login"),
            new Route("01. 인증", "GET", "/api/v1/auth/me"),
            new Route("01. 인증", "PATCH", "/api/v1/auth/me"),
            new Route("01. 인증", "PUT", "/api/v1/auth/me/avatar"),
            new Route("01. 인증", "GET", "/api/v1/auth/me/avatar"),
            new Route("01. 인증", "DELETE", "/api/v1/auth/me/avatar"),

            new Route("02. 이메일 인증·계정 찾기", "POST", "/api/v1/auth/email/send"),
            new Route("02. 이메일 인증·계정 찾기", "POST", "/api/v1/auth/email/verify"),
            new Route("02. 이메일 인증·계정 찾기", "POST", "/api/v1/auth/account/find"),
            new Route("02. 이메일 인증·계정 찾기", "POST", "/api/v1/auth/password/forgot"),
            new Route("02. 이메일 인증·계정 찾기", "POST", "/api/v1/auth/password/reset"),

            new Route("03. 소셜 로그인", "GET", "/api/v1/auth/social/{provider}/start"),
            new Route("03. 소셜 로그인", "GET", "/api/v1/auth/social/{provider}/callback"),
            new Route("03. 소셜 로그인", "GET", "/api/v1/auth/social/pending"),
            new Route("03. 소셜 로그인", "POST", "/api/v1/auth/social/complete"),

            new Route("04. 강연방 (강연자)", "POST", "/api/v1/rooms"),
            new Route("04. 강연방 (강연자)", "GET", "/api/v1/rooms/home"),
            new Route("04. 강연방 (강연자)", "GET", "/api/v1/rooms/ready"),
            new Route("04. 강연방 (강연자)", "GET", "/api/v1/rooms/{roomId}"),
            new Route("04. 강연방 (강연자)", "GET", "/api/v1/rooms/{roomId}/invitation"),
            new Route("04. 강연방 (강연자)", "POST", "/api/v1/rooms/{roomId}/start"),
            new Route("04. 강연방 (강연자)", "GET", "/api/v1/rooms/live"),

            new Route("05. 청중 입장", "GET", "/api/v1/public/rooms/{joinCode}"),
            new Route("05. 청중 입장", "POST", "/api/v1/public/rooms/{joinCode}/participants"),
            new Route("05. 청중 입장", "GET", "/api/v1/rooms/{roomId}/participants/me"),

            new Route("06. 투표·이해도 체크", "POST", "/api/v1/rooms/{roomId}/polls"),
            new Route("06. 투표·이해도 체크", "GET", "/api/v1/rooms/{roomId}/polls"),
            new Route("06. 투표·이해도 체크", "PUT", "/api/v1/rooms/{roomId}/polls/{pollId}/responses/me"),
            new Route("06. 투표·이해도 체크", "GET", "/api/v1/rooms/{roomId}/polls/{pollId}/responses/me"),
            new Route("06. 투표·이해도 체크", "GET", "/api/v1/rooms/{roomId}/polls/{pollId}/results"),
            new Route("06. 투표·이해도 체크", "POST", "/api/v1/rooms/{roomId}/polls/{pollId}/close"),
            new Route("06. 투표·이해도 체크", "GET", "/api/v1/rooms/{roomId}/polls/understanding-rounds"),

            new Route("07. 헷갈림 신호", "POST", "/api/v1/rooms/{roomId}/confusion-signals/me"),
            new Route("07. 헷갈림 신호", "GET", "/api/v1/rooms/{roomId}/confusion-signals/me"),
            new Route("07. 헷갈림 신호", "GET", "/api/v1/rooms/{roomId}/confusion-signals"),

            new Route("08. 채팅", "GET", "/api/v1/rooms/{roomId}/messages"),

            new Route("09. STT", "POST", "/api/v1/rooms/{roomId}/stt/sessions"),
            new Route("09. STT", "POST", "/api/v1/rooms/{roomId}/stt/sessions/lookup"),
            new Route("09. STT", "POST", "/api/v1/rooms/{roomId}/stt/sessions/{sessionId}/segments"),
            new Route("09. STT", "POST", "/api/v1/rooms/{roomId}/stt/sessions/{sessionId}/segments/batch"),
            new Route("09. STT", "POST", "/api/v1/rooms/{roomId}/stt/sessions/{sessionId}/gaps"),
            new Route("09. STT", "PATCH", "/api/v1/rooms/{roomId}/stt/sessions/{sessionId}/gaps/{gapId}/close"),
            new Route("09. STT", "POST", "/api/v1/rooms/{roomId}/stt/sessions/{sessionId}/stop"),
            new Route("09. STT", "GET", "/api/v1/rooms/{roomId}/stt/segments"),

            new Route("10. AI 분석", "GET", "/api/v1/rooms/{roomId}/ai/analyses"),
            new Route("10. AI 분석", "GET", "/api/v1/rooms/{roomId}/ai/question-groups"),
            new Route("10. AI 분석", "GET", "/api/v1/rooms/{roomId}/ai/topic-groups/{topicGroupId}/messages"),
            new Route("10. AI 분석", "PUT", "/api/v1/rooms/{roomId}/ai/topic-groups/{topicGroupId}/answer-status"),

            new Route("11. 강연 종료·이력", "POST", "/api/v1/rooms/{roomId}/end"),
            new Route("11. 강연 종료·이력", "GET", "/api/v1/rooms/history"),
            new Route("11. 강연 종료·이력", "GET", "/api/v1/rooms/history/latest"),
            new Route("11. 강연 종료·이력", "GET", "/api/v1/rooms/history/statuses"),
            new Route("11. 강연 종료·이력", "DELETE", "/api/v1/rooms/{roomId}"),

            new Route("12. 회고 보고서", "POST", "/api/v1/rooms/{roomId}/reports"),
            new Route("12. 회고 보고서", "GET", "/api/v1/rooms/{roomId}/reports/status"),
            new Route("12. 회고 보고서", "GET", "/api/v1/rooms/{roomId}/reports"),
            new Route("12. 회고 보고서", "POST", "/api/v1/rooms/{roomId}/reports/retry"),

            new Route("13. 보고서 내보내기", "POST", "/api/v1/report-exports"),
            new Route("13. 보고서 내보내기", "GET", "/api/v1/report-exports"),
            new Route("13. 보고서 내보내기", "GET", "/api/v1/report-exports/{id}"),
            new Route("13. 보고서 내보내기", "POST", "/api/v1/report-exports/{id}/retry"),
            new Route("13. 보고서 내보내기", "GET", "/api/v1/report-exports/{id}/download"),

            new Route("14. 로그아웃·회원 탈퇴", "POST", "/api/v1/auth/logout"),
            new Route("14. 로그아웃·회원 탈퇴", "GET", "/api/v1/auth/me/withdrawal"),
            new Route("14. 로그아웃·회원 탈퇴", "GET", "/api/v1/auth/social/{provider}/withdrawal/start"),
            new Route("14. 로그아웃·회원 탈퇴", "POST", "/api/v1/auth/me/withdrawal"),

            new Route("15. 외부 연동 (웹훅)", "POST", "/api/v1/webhooks/openai")
    );

    // 세션 쿠키는 브라우저가 알아서 보낸다. POST·PUT·DELETE 는 GET /api/v1/auth/csrf 로 받은 토큰을 직접 넣어야 한다.
    @Bean
    OpenAPI openApi() {
        return new OpenAPI()
                .info(new Info()
                        .title("RE:ACT API")
                        .description("청중 반응 실시간 소통 서비스 REST API. 변경 요청은 X-CSRF-TOKEN 헤더가 필요하다.")
                        .version("v1"))
                .components(new Components()
                        .addSecuritySchemes(CSRF_SCHEME, new SecurityScheme()
                                .type(SecurityScheme.Type.APIKEY)
                                .in(SecurityScheme.In.HEADER)
                                .name("X-CSRF-TOKEN")))
                .addSecurityItem(new SecurityRequirement().addList(CSRF_SCHEME));
    }

    // 컨트롤러 이름으로 묶이던 API 를 시연 순서의 태그로 다시 묶는다. 목록에 없는 API 는 "기타" 로 맨 뒤에 둔다.
    @Bean
    OpenApiCustomizer demoOrderCustomizer() {
        return OpenApiConfig::applyDemoOrder;
    }

    static void applyDemoOrder(OpenAPI openApi) {
        Paths paths = openApi.getPaths();
        if (paths == null) return;

        Set<String> orderedPaths = new LinkedHashSet<>();
        Set<String> tagNames = new LinkedHashSet<>();
        for (Route route : DEMO_ORDER) {
            PathItem item = paths.get(route.path());
            Operation operation = item == null ? null : item.readOperationsMap().get(route.method());
            if (operation == null) continue;
            operation.setTags(new ArrayList<>(List.of(route.tag())));
            orderedPaths.add(route.path());
            tagNames.add(route.tag());
        }

        Set<String> tagged = new LinkedHashSet<>();
        for (Route route : DEMO_ORDER) tagged.add(route.method() + " " + route.path());
        for (Map.Entry<String, PathItem> entry : paths.entrySet()) {
            entry.getValue().readOperationsMap().forEach((method, operation) -> {
                if (!tagged.contains(method + " " + entry.getKey())) {
                    operation.setTags(new ArrayList<>(List.of(ETC_TAG)));
                    tagNames.add(ETC_TAG);
                }
            });
        }

        Map<String, PathItem> reordered = new LinkedHashMap<>();
        for (String path : orderedPaths) reordered.put(path, paths.get(path));
        paths.forEach(reordered::putIfAbsent);
        Paths sorted = new Paths();
        reordered.forEach(sorted::addPathItem);
        openApi.setPaths(sorted);

        List<Tag> tags = new ArrayList<>();
        for (String name : tagNames) tags.add(new Tag().name(name));
        openApi.setTags(tags);
    }

    private record Route(String tag, PathItem.HttpMethod method, String path) {

        Route(String tag, String method, String path) {
            this(tag, PathItem.HttpMethod.valueOf(method), path);
        }
    }
}
