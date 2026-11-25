package dev.gamecloud.auth;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.Optional;
import java.util.UUID;

@Repository
public class AccountStore {
    record Account(UUID id, String username, String passwordHash) {}

    private final JdbcTemplate jdbc;

    public AccountStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    Optional<Account> find(String username) {
        return jdbc.query("SELECT * FROM accounts WHERE username = ?", (rs, row) ->
                new Account(rs.getObject("id", UUID.class), rs.getString("username"),
                        rs.getString("password_hash")), username).stream().findFirst();
    }

    String username(UUID id) {
        return jdbc.queryForObject("SELECT username FROM accounts WHERE id = ?", String.class, id);
    }

    void insert(String username, String hash) throws DuplicateKeyException {
        jdbc.update("INSERT INTO accounts (id, username, password_hash) VALUES (?, ?, ?)",
                UUID.randomUUID(), username, hash);
    }
}
