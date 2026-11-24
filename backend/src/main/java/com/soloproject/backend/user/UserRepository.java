package com.soloproject.backend.user;

import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface UserRepository extends JpaRepository<User, Long> {

    /**
     * 이메일(대소문자 무시)이 없을 때만 가입시킨다. 0이면 이미 있는 이메일이다.
     * 유니크 충돌을 예외로 잡지 않고 ON CONFLICT DO NOTHING + 건수로 판단한다 (AGENTS §2).
     * 같은 이메일로 동시에 가입하면 두 번째 INSERT는 첫 트랜잭션이 끝날 때까지 기다린 뒤 0건이 된다.
     */
    @Modifying
    @Query(nativeQuery = true, value = """
            INSERT INTO users (email, password_hash, role)
            VALUES (:email, :passwordHash, 'ROLE_USER')
            ON CONFLICT ((lower(email))) DO NOTHING
            """)
    int insertIfEmailAvailable(@Param("email") String email, @Param("passwordHash") String passwordHash);

    /** uq_users_email_lower 인덱스를 타도록 lower(email)로 찾는다. */
    @Query(nativeQuery = true, value = "SELECT * FROM users WHERE lower(email) = lower(:email)")
    Optional<User> findByEmailIgnoringCase(@Param("email") String email);
}
