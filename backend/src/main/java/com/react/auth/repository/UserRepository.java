package com.react.auth.repository;

import com.react.auth.entity.User;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

public interface UserRepository extends JpaRepository<User, Long> {

    boolean existsByEmail(String email);

    Optional<User> findByEmail(String email);

    // 비밀번호 검증부터 세션 등록까지 비밀번호 재설정과 순서를 보장한다.
    @Lock(LockModeType.PESSIMISTIC_READ)
    @Query("select u from User u where u.email = :email")
    Optional<User> findForEmailAuthentication(@Param("email") String email);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select u from User u where u.id = :id")
    Optional<User> findForUpdate(@Param("id") long id);
}
