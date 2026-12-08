package org.myorg.dispatchpay.iam.user;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class UserAccountRepository {

    private static final String SELECT = "SELECT id, email, mobile, status FROM user_account";

    private final JdbcClient jdbc;
    private final Clock clock;

    public UserAccountRepository(JdbcClient jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** Returns the account for a verified email, creating it on first sign-in (race-safe). */
    @Transactional(propagation = Propagation.MANDATORY)
    public UserAccount findOrCreateByEmail(String email) {
        Instant now = clock.instant();
        jdbc.sql("""
                        INSERT INTO user_account (id, email, status, created_at, updated_at)
                        VALUES (:id, :email, 'ACTIVE', :now, :now)
                        ON CONFLICT (email) DO NOTHING
                        """)
                .param("id", UUID.randomUUID())
                .param("email", email)
                .param("now", Timestamp.from(now))
                .update();
        return findByEmail(email).orElseThrow();
    }

    /** Sets the profile mobile (E.164). It is not verified and may be shared by several accounts. */
    public void updateMobile(UUID userId, String mobile) {
        jdbc.sql("UPDATE user_account SET mobile = :mobile, updated_at = :now WHERE id = :id")
                .param("mobile", mobile)
                .param("now", Timestamp.from(clock.instant()))
                .param("id", userId)
                .update();
    }

    public Optional<UserAccount> findByEmail(String email) {
        return jdbc.sql(SELECT + " WHERE email = :email")
                .param("email", email)
                .query(UserAccountRepository::map)
                .optional();
    }

    public Optional<UserAccount> findById(UUID id) {
        return jdbc.sql(SELECT + " WHERE id = :id")
                .param("id", id)
                .query(UserAccountRepository::map)
                .optional();
    }

    private static UserAccount map(ResultSet rs, int rowNum) throws SQLException {
        return new UserAccount(rs.getObject("id", UUID.class), rs.getString("email"), rs.getString("mobile"),
                UserAccount.Status.valueOf(rs.getString("status")));
    }
}
