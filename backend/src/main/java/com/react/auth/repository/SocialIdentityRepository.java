package com.react.auth.repository;

import com.react.auth.entity.SocialIdentity;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface SocialIdentityRepository extends JpaRepository<SocialIdentity, Long> {
    Optional<SocialIdentity> findByUserId(long userId);

    @EntityGraph(attributePaths = "user")
    Optional<SocialIdentity> findByProviderAndSubject(String provider, String subject);
}
