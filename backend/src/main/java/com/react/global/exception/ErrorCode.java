package com.react.global.exception;

import org.springframework.http.HttpStatus;

public enum ErrorCode {

    // 공통 요청 오류: 400
    INVALID_INPUT(HttpStatus.BAD_REQUEST, "요청 값이 올바르지 않습니다."),
    INVALID_PASSWORD(HttpStatus.BAD_REQUEST, "현재 비밀번호가 올바르지 않습니다."),
    INVALID_EMAIL_VERIFICATION(HttpStatus.BAD_REQUEST, "이메일 인증이 유효하지 않습니다."),
    INVALID_RESET_TOKEN(HttpStatus.BAD_REQUEST, "재설정 링크가 만료되었거나 사용되었습니다."),
    TERMS_VERSION_CHANGED(HttpStatus.BAD_REQUEST, "최신 약관을 다시 확인해 주세요."),
    SOCIAL_ALREADY_REGISTERED(HttpStatus.CONFLICT, "이미 가입된 소셜 계정입니다."),
    MAIL_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "지금은 메일을 보낼 수 없습니다."),
    INVALID_NICKNAME(HttpStatus.BAD_REQUEST, "닉네임이 올바르지 않습니다."),
    INVALID_POLL_OPTION(HttpStatus.BAD_REQUEST, "유효하지 않은 투표 선택지입니다."),

    // 인증 오류: 401
    UNAUTHENTICATED(HttpStatus.UNAUTHORIZED, "인증이 필요하거나 인증이 만료되었습니다."),
    INVALID_CREDENTIALS(HttpStatus.UNAUTHORIZED, "이메일 또는 비밀번호가 올바르지 않습니다."),

    // 권한 오류: 403
    FORBIDDEN(HttpStatus.FORBIDDEN, "접근 권한이 없습니다."),
    SOCIAL_REAUTHENTICATION_REQUIRED(HttpStatus.FORBIDDEN, "탈퇴하려면 연결된 소셜 계정으로 본인 확인을 다시 진행해 주세요."),

    // 리소스 오류: 404
    NOT_FOUND(HttpStatus.NOT_FOUND, "요청한 대상을 찾을 수 없습니다."),
    ROOM_NOT_FOUND(HttpStatus.NOT_FOUND, "강연방을 찾을 수 없습니다."),
    REPORT_NOT_FOUND(HttpStatus.NOT_FOUND, "이 강연방의 보고서를 찾을 수 없습니다."),
    INVALID_JOIN_CODE(HttpStatus.NOT_FOUND, "유효하지 않은 강연 참여 코드입니다."),
    POLL_NOT_FOUND(HttpStatus.NOT_FOUND, "투표를 찾을 수 없습니다."),

    // 중복 및 상태 충돌: 409
    CONFLICT(HttpStatus.CONFLICT, "현재 상태와 충돌하는 요청입니다."),
    WITHDRAWAL_CHANGED(HttpStatus.CONFLICT, "삭제 대상이 변경되었습니다. 최신 내역을 확인해 주세요."),
    PROFILE_ACCOUNT_CHANGED(HttpStatus.CONFLICT, "로그인한 계정이 변경되었습니다. 프로필을 다시 확인해 주세요."),
    LIVE_ROOM_EXISTS(HttpStatus.CONFLICT, "진행 중인 강연을 먼저 종료해 주세요."),
    EMAIL_ALREADY_EXISTS(HttpStatus.CONFLICT, "이미 가입된 이메일입니다."),
    INVALID_ROOM_STATUS(HttpStatus.CONFLICT, "현재 강연 상태에서는 요청을 처리할 수 없습니다."),
    ROOM_NOT_LIVE(HttpStatus.CONFLICT, "진행 중인 강연이 아닙니다."),
    ROOM_ENDED(HttpStatus.CONFLICT, "이미 종료된 강연입니다."),
    POLL_ALREADY_OPEN(HttpStatus.CONFLICT, "이미 진행 중인 투표가 있습니다."),
    POLL_ALREADY_CLOSED(HttpStatus.CONFLICT, "이미 종료된 투표입니다."),
    POLL_CLOSED(HttpStatus.CONFLICT, "종료된 투표에는 응답할 수 없습니다."),
    ALREADY_VOTED(HttpStatus.CONFLICT, "이미 응답한 투표입니다."),
    ROOM_NOT_ENDED(HttpStatus.CONFLICT, "강연이 끝나면 회고 보고서가 자동으로 생성됩니다."),
    REPORT_INPUT_NOT_READY(HttpStatus.CONFLICT, "회고 보고서 생성에 필요한 데이터가 준비되지 않았습니다."),
    REPORT_EXPORT_BUSY(HttpStatus.CONFLICT, "진행 중인 PDF 신청을 마친 뒤 다시 신청해 주세요."),
    REPORT_EXPORT_NOT_READY(HttpStatus.CONFLICT, "내려받을 PDF가 아직 준비되지 않았습니다."),
    REPORT_EXPORT_EXPIRED(HttpStatus.GONE, "PDF 보관 기간이 끝났습니다. 새로 신청해 주세요."),
    REPORT_EXPORT_STORAGE_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "PDF 저장 공간을 사용할 수 없습니다."),

    // 서비스 운영 제한: 409
    LIVE_ROOM_LIMIT_EXCEEDED(HttpStatus.CONFLICT, "동시에 진행할 수 있는 강연방 수를 초과했습니다."),
    HOST_LIVE_ROOM_LIMIT_EXCEEDED(HttpStatus.CONFLICT, "이미 진행 중인 강연이 있습니다."),
    ROOM_PARTICIPANT_LIMIT_EXCEEDED(HttpStatus.CONFLICT, "강연방의 최대 청중 인원을 초과했습니다."),

    // 요청 제한: 429
    TOO_MANY_REQUESTS(HttpStatus.TOO_MANY_REQUESTS, "요청 횟수가 초과되었습니다."),
    CHAT_SEND_RATE_LIMITED(HttpStatus.TOO_MANY_REQUESTS, "메시지를 너무 빠르게 보내고 있습니다. 잠시 후 다시 보내 주세요."),
    LOGIN_RATE_LIMIT_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "현재 로그인을 처리할 수 없습니다. 잠시 후 다시 시도해 주세요."),

    // 서버 및 외부 서비스 오류
    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "서버 내부 오류가 발생했습니다."),
    LLM_REQUEST_FAILED(HttpStatus.SERVICE_UNAVAILABLE, "AI 서비스 요청에 실패했습니다."),

    // HTTP 프로토콜 오류
    METHOD_NOT_ALLOWED(HttpStatus.METHOD_NOT_ALLOWED, "지원하지 않는 HTTP 메서드입니다."),
    UNSUPPORTED_MEDIA_TYPE(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "지원하지 않는 Content-Type입니다.");

    private final HttpStatus status;
    private final String message;

    ErrorCode(HttpStatus status, String message) {
        this.status = status;
        this.message = message;
    }

    public HttpStatus getStatus() {
        return status;
    }

    public String getMessage() {
        return message;
    }
}
