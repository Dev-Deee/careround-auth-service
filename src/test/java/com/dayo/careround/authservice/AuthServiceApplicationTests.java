package com.dayo.careround.authservice;

import com.dayo.careround.authservice.data.models.AuthUser;
import com.dayo.careround.authservice.data.models.VerificationToken;
import com.dayo.careround.authservice.data.models.enums.UserRole;
import com.dayo.careround.authservice.data.models.enums.UserStatus;
import com.dayo.careround.authservice.data.models.enums.VerificationTokenPurpose;
import com.dayo.careround.authservice.data.repositories.AuthUserRepository;
import com.dayo.careround.authservice.data.repositories.VerificationTokenRepository;
import com.dayo.careround.authservice.dto.request.ChangePasswordRequest;
import com.dayo.careround.authservice.dto.request.LoginRequest;
import com.dayo.careround.authservice.dto.request.UnlockRequest;
import com.dayo.careround.authservice.exception.AccountNotActiveException;
import com.dayo.careround.authservice.exception.InvalidCredentialsException;
import com.dayo.careround.authservice.exception.InvalidVerificationTokenException;
import com.dayo.careround.authservice.exception.TokenException;
import com.dayo.careround.authservice.services.AuthService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.*;

/** The real database, two transactions at a time: nobody keeps or regains access they should have lost. */
@SpringBootTest
@EnabledIfEnvironmentVariable(named = "CI", matches = "true") // migrates and writes rows: only where the database is thrown away
class AuthServiceApplicationTests {

    @Autowired private AuthService auth;
    @Autowired private AuthUserRepository users;
    @Autowired private VerificationTokenRepository links;
    @Autowired private BCryptPasswordEncoder passwords;
    @Autowired private TransactionTemplate transaction;

    @Test
    void contextLoads() {
    }

    private AuthUser nurse() {
        AuthUser u = new AuthUser();
        String some = UUID.randomUUID().toString();
        u.setEmail(some + "@host.test");
        u.setPhoneNumber(some);
        u.setRole(UserRole.NURSE);
        u.setPasswordHash(passwords.encode("old password"));
        u.setStatus(UserStatus.ACTIVE);
        return users.saveAndFlush(u);
    }

    // The change is made and still uncommitted while the other request checks its password and then waits for the row.
    private Throwable during(AuthUser u, java.util.function.Consumer<AuthUser> change, Callable<?> request) throws Exception {
        try (var pool = Executors.newSingleThreadExecutor()) {
            Future<?> other = transaction.execute(tx -> {
                AuthUser locked = users.findForUpdateById(u.getId()).orElseThrow();
                change.accept(locked);
                users.saveAndFlush(locked);
                Future<?> f = pool.submit(request);
                assertThatThrownBy(() -> f.get(1500, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class); // it waits
                return f;
            });
            return catchThrowable(() -> {
                try {
                    other.get(10, TimeUnit.SECONDS);
                } catch (ExecutionException e) {
                    throw e.getCause();
                }
            });
        }
    }

    @Test
    void anAccountSwitchedOffDuringAPasswordChangeStaysOff() throws Exception {
        AuthUser u = nurse();
        assertThat(during(u, l -> l.setStatus(UserStatus.INACTIVE), () -> {
            auth.changePassword(u.getId(), new ChangePasswordRequest("old password", "new password"));
            return null;
        })).isInstanceOf(AccountNotActiveException.class);
        AuthUser now = users.findById(u.getId()).orElseThrow();
        assertThat(now.getStatus()).isEqualTo(UserStatus.INACTIVE);
        assertThat(passwords.matches("old password", now.getPasswordHash())).isTrue();
    }

    @Test
    void aLoginOrUnlockWithTheOldPasswordGetsNothingOnceThePasswordChanged() throws Exception {
        AuthUser u = nurse();
        assertThat(during(u, l -> l.setPasswordHash(passwords.encode("new password")), () -> auth.login(new LoginRequest(u.getEmail(), "old password"))))
                .isInstanceOf(InvalidCredentialsException.class);
        String session = auth.login(new LoginRequest(u.getEmail(), "new password")).refreshToken();
        assertThat(during(u, l -> l.setStatus(UserStatus.INACTIVE), () -> auth.unlock(new UnlockRequest(session, "new password"))))
                .isInstanceOf(TokenException.class);
    }

    @Test
    void unlockingWithoutRedisTakesAMomentNotAMinute() {
        AuthUser u = nurse();
        String session = auth.login(new LoginRequest(u.getEmail(), "old password")).refreshToken();
        assertThatCode(() -> assertTimeout(() -> auth.unlock(new UnlockRequest(session, "old password")))).doesNotThrowAnyException();
    }

    private static void assertTimeout(Callable<?> work) throws Exception {
        long start = System.nanoTime();
        work.call();
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(6));
    }

    @Test
    void theSameLinkTwiceAtOnceSetsOnePassword() throws Exception {
        AuthUser u = nurse();
        String raw = UUID.randomUUID().toString();
        VerificationToken link = new VerificationToken();
        link.setUserId(u.getId());
        link.setTokenHash(ReflectionTestUtils.invokeMethod(auth, "hashToken", raw));
        link.setPurpose(VerificationTokenPurpose.ACCOUNT_ACTIVATION);
        link.setExpiresAt(Instant.now().plusSeconds(600));
        links.saveAndFlush(link);
        CyclicBarrier together = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var one = pool.submit(() -> { together.await(); auth.activateAccount(raw, "password one"); return "password one"; });
            var two = pool.submit(() -> { together.await(); auth.activateAccount(raw, "password two"); return "password two"; });
            String kept = null;
            int refused = 0;
            for (var f : java.util.List.of(one, two)) {
                try {
                    kept = f.get(20, TimeUnit.SECONDS);
                } catch (ExecutionException e) {
                    assertThat(e.getCause()).isInstanceOf(InvalidVerificationTokenException.class);
                    refused++;
                }
            }
            assertThat(refused).isEqualTo(1);
            assertThat(passwords.matches(kept, users.findById(u.getId()).orElseThrow().getPasswordHash())).isTrue();
        }
    }
}
