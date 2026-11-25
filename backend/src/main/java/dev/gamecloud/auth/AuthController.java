package dev.gamecloud.auth;

import dev.gamecloud.exception.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

@RestController
@RequestMapping("/api/auth")
public class AuthController {
    private final AccountStore accounts;
    private final PasswordEncoder passwords;
    private final HttpSessionSecurityContextRepository contexts;
    private final boolean registrationEnabled;
    private final String unavailableAccountHash;

    public AuthController(AccountStore accounts, PasswordEncoder passwords,
                          HttpSessionSecurityContextRepository contexts,
                          @Value("${gamecloud.registration-enabled:true}") boolean registrationEnabled) {
        this.accounts = accounts;
        this.passwords = passwords;
        this.contexts = contexts;
        this.registrationEnabled = registrationEnabled;
        this.unavailableAccountHash = passwords.encode(UUID.randomUUID().toString());
    }

    public record Credentials(@NotBlank @Size(max = 32) String username,
                              @NotBlank @Size(max = 72) String password) {}
    public record Session(String id, String username) {}
    public record Csrf(String headerName, String token, boolean registrationEnabled) {}

    @GetMapping("/csrf")
    public Csrf csrf(CsrfToken token) {
        return new Csrf(token.getHeaderName(), token.getToken(), registrationEnabled);
    }

    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    public void register(@Valid @RequestBody Credentials credentials) {
        if (!registrationEnabled) {
            throw new ApiException(HttpStatus.FORBIDDEN, "Registration is disabled.");
        }
        String username = normalize(credentials.username());
        String password = credentials.password();
        if (!username.matches("[a-z0-9][a-z0-9_.-]{2,31}") || password.length() < 12 || !validBytes(password)) {
            throw new ApiException(HttpStatus.BAD_REQUEST,
                    "Use a 3–32 character username and a password of at least 12 characters and at most 72 UTF-8 bytes.");
        }
        try {
            accounts.insert(username, passwords.encode(password));
        } catch (DuplicateKeyException ex) {
            throw new ApiException(HttpStatus.CONFLICT, "This username is unavailable.");
        }
    }

    @PostMapping("/login")
    public Session login(@Valid @RequestBody Credentials credentials, HttpServletRequest request,
                         HttpServletResponse response) {
        var account = accounts.find(normalize(credentials.username()));
        var hash = account.map(AccountStore.Account::passwordHash).orElse(unavailableAccountHash);
        if (!validBytes(credentials.password()) || !passwords.matches(credentials.password(), hash) || account.isEmpty()) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "Invalid username or password.");
        }
        var user = account.orElseThrow();
        request.getSession().invalidate();
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                user.id().toString(), null, List.of()));
        contexts.saveContext(context, request, response);
        return new Session(user.id().toString(), user.username());
    }

    @GetMapping("/me")
    public Session me(Authentication authentication) {
        return new Session(authentication.getName(), accounts.username(UUID.fromString(authentication.getName())));
    }

    private static String normalize(String username) {
        return username.toLowerCase(Locale.ROOT);
    }

    private static boolean validBytes(String password) {
        return password.getBytes(StandardCharsets.UTF_8).length <= 72;
    }
}
