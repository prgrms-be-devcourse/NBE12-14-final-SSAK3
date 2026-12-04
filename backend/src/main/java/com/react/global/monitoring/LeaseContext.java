package com.react.global.monitoring;

import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.HandlerMapping;

import java.util.Set;
import java.util.regex.Pattern;

/** 서버의 코드 위치와 Spring이 선택한 매핑만 남긴다. 요청 URI와 네이티브 헤더는 읽지 않는다. */
record LeaseContext(String source, String method, String route, String operation, String stage) {
    static final LeaseContext UNKNOWN = new LeaseContext("other", "none", "none", "unknown", "other");
    private static final StackWalker WALKER = StackWalker.getInstance();
    private static final Pattern ROUTE = Pattern.compile("/[a-zA-Z0-9_./{}*:-]{0,159}");
    private static final Pattern IDENTIFIER = Pattern.compile("[a-zA-Z][a-zA-Z0-9_]{0,79}");
    private static final Set<String> METHODS = Set.of("GET", "HEAD", "POST", "PUT", "DELETE", "PATCH", "OPTIONS", "TRACE");

    record Http(String method, String mapping) {
        static final Http NONE = new Http("none", null);

        static Http atCheckout() {
            if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes) {
                var request = attributes.getRequest();
                Object mapping = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
                return new Http(request.getMethod(), mapping instanceof String template ? template : null);
            }
            return NONE;
        }

        LeaseContext withOperation(String operation) {
            String route = mapping != null && ROUTE.matcher(mapping).matches() ? mapping : "none";
            return new LeaseContext("http", method != null && METHODS.contains(method) ? method : "none", route, operation, "other");
        }
    }

    /** 느린 대여 중 로그 한도가 허용하는 건만 호출한다. 다른 스레드에서 반납하면 원래 경로를 추측하지 않는다. */
    static LeaseContext classify(Http http, boolean sameThread) {
        if (!sameThread) {
            return http == Http.NONE ? UNKNOWN : http.withOperation("unknown");
        }
        return WALKER.walk(frames -> {
            var iterator = frames.limit(160).iterator();
            String operation = "unknown";
            String stage = "other";
            boolean worker = false;
            while (iterator.hasNext()) {
                var frame = iterator.next();
                String name = frame.getClassName();
                if (name.startsWith("org.springframework.scheduling.") || name.equals("java.util.concurrent.ThreadPoolExecutor")) {
                    worker = true;
                }
                if (!name.startsWith("com.react.") || name.startsWith("com.react.global.monitoring.")) {
                    continue;
                }
                int from = name.lastIndexOf('.') + 1;
                int generated = name.indexOf('$', from);
                String type = name.substring(from, generated < 0 ? name.length() : generated);
                String method = frame.getMethodName();
                if ("unknown".equals(operation) && IDENTIFIER.matcher(type).matches() && IDENTIFIER.matcher(method).matches()) {
                    operation = type + "." + method;
                }
                if ("other".equals(stage)) {
                    stage = switch (type) {
                        case "StompSessionAuthInterceptor" -> "connection_check";
                        case "StompSendAuthorizationInterceptor" -> "send_authorization";
                        case "StompSubscribeInterceptor" -> "subscribe_authorization";
                        case "ChatStompController" -> "chat_handler";
                        default -> "other";
                    };
                }
            }

            if (!"other".equals(stage)) {
                return new LeaseContext("stomp", "none", "none", operation, stage);
            }
            if (http != Http.NONE) {
                return http.withOperation(operation);
            }
            return new LeaseContext(worker ? "background" : "other", "none", "none", operation, stage);
        });
    }
}
