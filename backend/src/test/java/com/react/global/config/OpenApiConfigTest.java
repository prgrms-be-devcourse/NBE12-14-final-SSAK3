package com.react.global.config;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.Paths;
import io.swagger.v3.oas.models.security.SecurityScheme;
import io.swagger.v3.oas.models.tags.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class OpenApiConfigTest {

    @Test
    void 변경_요청용_CSRF_헤더를_문서에_정의한다() {
        OpenAPI openApi = new OpenApiConfig().openApi();

        SecurityScheme csrf = openApi.getComponents().getSecuritySchemes().get("csrf");

        assertThat(openApi.getInfo().getTitle()).isEqualTo("RE:ACT API");
        assertThat(csrf.getName()).isEqualTo("X-CSRF-TOKEN");
        assertThat(csrf.getIn()).isEqualTo(SecurityScheme.In.HEADER);
    }

    @Test
    void API_를_시연_순서의_태그와_경로_순서로_정렬한다() {
        OpenAPI openApi = new OpenAPI().paths(new Paths()
                .addPathItem("/api/v1/unknown", new PathItem().get(new Operation()))
                .addPathItem("/api/v1/rooms/{roomId}", new PathItem()
                        .get(new Operation().addTagsItem("lecture-room-controller"))
                        .delete(new Operation().addTagsItem("lecture-room-controller")))
                .addPathItem("/api/v1/rooms", new PathItem().post(new Operation()))
                .addPathItem("/api/v1/auth/csrf", new PathItem().get(new Operation())));

        OpenApiConfig.applyDemoOrder(openApi);

        assertThat(openApi.getPaths().keySet()).containsExactly(
                "/api/v1/auth/csrf", "/api/v1/rooms", "/api/v1/rooms/{roomId}", "/api/v1/unknown");
        assertThat(openApi.getTags()).extracting(Tag::getName).containsExactly(
                "01. 인증", "04. 강연방 (강연자)", "11. 강연 종료·이력", "99. 기타");
        PathItem room = openApi.getPaths().get("/api/v1/rooms/{roomId}");
        assertThat(room.getGet().getTags()).containsExactly("04. 강연방 (강연자)");
        assertThat(room.getDelete().getTags()).containsExactly("11. 강연 종료·이력");
    }
}
