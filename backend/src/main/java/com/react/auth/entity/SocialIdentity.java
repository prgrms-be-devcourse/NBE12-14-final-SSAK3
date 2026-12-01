package com.react.auth.entity;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.OnDelete;
import org.hibernate.annotations.OnDeleteAction;

@Entity
@Table(name = "social_identities", uniqueConstraints =
        @UniqueConstraint(name = "uk_social_provider_subject", columnNames = {"provider", "subject"}))
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class SocialIdentity {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @OneToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id", nullable = false, unique = true)
    @OnDelete(action = OnDeleteAction.CASCADE)
    private User user;

    @Column(nullable = false, length = 12)
    private String provider;

    @Column(nullable = false, columnDefinition = "varchar(255) collate utf8mb4_bin")
    private String subject;

    public SocialIdentity(User user, String provider, String subject) {
        this.user = user;
        this.provider = provider;
        this.subject = subject;
    }
}
