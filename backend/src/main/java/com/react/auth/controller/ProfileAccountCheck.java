package com.react.auth.controller;

import com.react.auth.security.HostPrincipal;
import com.react.global.exception.BusinessException;
import com.react.global.exception.ErrorCode;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;

/** 다른 탭에서 재로그인한 경우, 이전 탭에 표시된 계정에 대한 동작을 중단한다. */
@ControllerAdvice(assignableTypes = {ProfileController.class, WithdrawalController.class})
public class ProfileAccountCheck {
    @ModelAttribute
    public void verify(Authentication authentication,
                       @RequestHeader(value = "X-Expected-User-Id", required = false) String displayedAccount,
                       @RequestParam(value = "expectedUserId", required = false) String imageAccount) {
        if (displayedAccount == null && imageAccount == null) return;
        String current = Long.toString(HostPrincipal.requireUserId(authentication));
        if ((displayedAccount != null && !displayedAccount.equals(current))
                || (imageAccount != null && !imageAccount.equals(current))) {
            throw new BusinessException(ErrorCode.PROFILE_ACCOUNT_CHANGED);
        }
    }
}
