package com.react;

import com.react.auth.config.LoginRateLimitProperties;
import com.react.chat.config.ChatSendRateLimitProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

@SpringBootApplication
@EnableConfigurationProperties({LoginRateLimitProperties.class, ChatSendRateLimitProperties.class})
public class ReActApplication {

    public static void main(String[] args) {
        SpringApplication.run(ReActApplication.class, args);
    }
}
