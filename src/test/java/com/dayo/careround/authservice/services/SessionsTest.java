package com.dayo.careround.authservice.services;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.dayo.careround.authservice.config.JwtProperties;
import com.dayo.careround.authservice.data.models.AuthUser;
import com.dayo.careround.authservice.data.models.OutboxEvent;
import com.dayo.careround.authservice.data.models.RefreshToken;
import com.dayo.careround.authservice.data.models.VerificationToken;
import com.dayo.careround.authservice.data.models.enums.UserRole;
import com.dayo.careround.authservice.data.models.enums.UserStatus;
import com.dayo.careround.authservice.data.repositories.*;
import com.dayo.careround.authservice.dto.request.RefreshRequest;
import com.dayo.careround.authservice.dto.request.UnlockRequest;
import com.dayo.careround.authservice.exception.*;
import com.dayo.careround.authservice.grpc.LicenseVerificationClient;
import com.dayo.careround.authservice.grpc.StaffDutyClient;
import com.dayo.careround.authservice.grpc.WardVerificationClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.*;

/** Refreshing, unlocking, switching an account off, and the link for a new password. */
@SuppressWarnings("unchecked")
class SessionsTest {

    private final AuthUserRepository users = mock(AuthUserRepository.class);
    private final RefreshTokenRepository tokens = mock(RefreshTokenRepository.class);
    private final VerificationTokenRepository links = mock(VerificationTokenRepository.class);
    private final OutboxEventRepository outbox = mock(OutboxEventRepository.class);
    private final BCryptPasswordEncoder passwords = mock(BCryptPasswordEncoder.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final ValueOperations<String, String> values = mock(ValueOperations.class);
    private final JwtService jwt = mock(JwtService.class);
    private final StaffDutyClient duty = mock(StaffDutyClient.class);
    private final SessionEnd sessionEnd = new SessionEnd(redis);
    private final AuthService auth = new AuthService(jwt, users, tokens, links, outbox, mock(JwtProperties.class), passwords, redis,
            mock(LicenseVerificationClient.class), mock(WardVerificationClient.class), new ObjectMapper(), new UnlockAttempts(redis), sessionEnd);
    private final AccountService accounts = new AccountService(users, tokens, links, duty, sessionEnd,
            new TransactionTemplate(mock(PlatformTransactionManager.class)));
    private final UUID admin = UUID.randomUUID();
    private final AuthUser nurse = new AuthUser();
    private final RefreshToken token = new RefreshToken();

    @BeforeEach
    void setUp() {
        when(redis.opsForValue()).thenReturn(values);
        nurse.setId(UUID.randomUUID());
        nurse.setRole(UserRole.NURSE);
        nurse.setEmail("nurse@host.test");
        nurse.setPasswordHash("hash");
        nurse.setStatus(UserStatus.ACTIVE);
        token.setUserId(nurse.getId());
        token.setExpiresAt(Instant.now().plusSeconds(60));
        when(tokens.findUserIdByTokenHash(any())).thenReturn(Optional.of(nurse.getId()));
        when(tokens.findByTokenHash(any())).thenReturn(Optional.of(token));
        when(users.findById(nurse.getId())).thenReturn(Optional.of(nurse));
        when(users.findForUpdateById(nurse.getId())).thenReturn(Optional.of(nurse));
        when(jwt.generateAccessToken(any(), any(), any(), any(), any())).thenReturn("access");
        when(passwords.matches("right", "hash")).thenReturn(true);
    }

    @Test
    void aRefreshTokenWorksOnceAndItsOwnerIsLockedFirst() {
        assertThat(auth.refresh(new RefreshRequest("r")).accessToken()).isEqualTo("access");
        assertThatThrownBy(() -> auth.refresh(new RefreshRequest("r"))).isInstanceOf(TokenException.class);
        var order = inOrder(users, tokens);
        order.verify(users).findForUpdateById(nurse.getId());
        order.verify(tokens).findByTokenHash(any());
    }

    @Test
    void aSwitchedOffAccountCannotRefreshOrUnlock() {
        nurse.setStatus(UserStatus.INACTIVE);
        assertThatThrownBy(() -> auth.refresh(new RefreshRequest("r"))).isInstanceOf(TokenException.class);
        assertThatThrownBy(() -> auth.unlock(new UnlockRequest("r", "right"))).isInstanceOf(TokenException.class);
        verify(tokens, never()).save(any());
    }

    @Test
    void unlockingNeedsTheSessionsOwnPassword() {
        when(values.increment(anyString())).thenReturn(1L);
        assertThatThrownBy(() -> auth.unlock(new UnlockRequest("r", "wrong"))).isInstanceOf(InvalidCredentialsException.class);
        assertThat(token.isRevoked()).isFalse(); // the tablet stays locked, not logged out
        assertThat(auth.unlock(new UnlockRequest("r", "right")).accessToken()).isEqualTo("access");
        verify(redis).delete("careround:auth:unlock-attempts:" + nurse.getId());
        assertThat(token.isRevoked()).isTrue();
    }

    @Test
    void theEleventhAttemptWaitsEvenWithTheRightPassword() {
        when(redis.getExpire(anyString(), any())).thenReturn(300L);
        when(values.increment(anyString())).thenReturn(10L);
        auth.unlock(new UnlockRequest("r", "right"));
        token.setRevoked(false);
        when(values.increment(anyString())).thenReturn(11L);
        assertThatThrownBy(() -> auth.unlock(new UnlockRequest("r", "right")))
                .isInstanceOfSatisfying(TooManyAttemptsException.class, e -> assertThat(e.getRetryAfterSeconds()).isEqualTo(300));
    }

    @Test
    void withoutRedisStaffCanStillUnlock() {
        when(values.increment(anyString())).thenThrow(new QueryTimeoutException("down"));
        when(redis.delete(anyString())).thenThrow(new QueryTimeoutException("down"));
        assertThatCode(() -> auth.unlock(new UnlockRequest("r", "right"))).doesNotThrowAnyException();
    }

    @Test
    void switchingOffEndsEverySessionAndEveryOpenLink() {
        var result = accounts.switchOff(nurse.getId(), admin);
        assertThat(nurse.getStatus()).isEqualTo(UserStatus.INACTIVE);
        assertThat(result.sessionsEnded()).isTrue();
        verify(tokens).deleteAllByUserId(nurse.getId());
        verify(links, times(2)).invalidateAllForUserAndPurpose(eq(nurse.getId()), any());
        verify(values).set(eq("careround:session-end:" + nurse.getId()), eq("off"), any(java.time.Duration.class));
        accounts.switchOn(nurse.getId(), admin);
        assertThat(nurse.getStatus()).isEqualTo(UserStatus.ACTIVE);
    }

    @Test
    void theChargeNurseYourselfAndAnInvitationAreNotSwitchedOff() {
        UUID ward = UUID.randomUUID();
        when(duty.endDuty(nurse.getId(), admin)).thenReturn(List.of(ward));
        assertThatThrownBy(() -> accounts.switchOff(nurse.getId(), admin))
                .isInstanceOfSatisfying(StillInChargeException.class, e -> assertThat(e.getWardIds()).containsExactly(ward));
        when(duty.endDuty(any(), any())).thenThrow(new DownstreamServiceUnavailableException("down", null));
        assertThatThrownBy(() -> accounts.switchOff(nurse.getId(), admin)).isInstanceOf(DownstreamServiceUnavailableException.class);
        assertThatThrownBy(() -> accounts.switchOff(nurse.getId(), nurse.getId())).isInstanceOf(InvalidStateException.class);
        assertThat(nurse.getStatus()).isEqualTo(UserStatus.ACTIVE);
        nurse.setStatus(UserStatus.PENDING_VERIFICATION);
        assertThatThrownBy(() -> accounts.switchOff(nurse.getId(), admin)).isInstanceOf(InvalidStateException.class);
        verify(tokens, never()).deleteAllByUserId(any());
    }

    @Test
    void aNewPasswordLinkOnlyForAWorkingAccountAndNeverWithTheTokenInTheEvent() {
        auth.sendPasswordLink(nurse.getId(), admin);
        ArgumentCaptor<OutboxEvent> event = ArgumentCaptor.forClass(OutboxEvent.class);
        verify(outbox).save(event.capture());
        ArgumentCaptor<String> raw = ArgumentCaptor.forClass(String.class);
        verify(values).set(startsWith("activation-token:"), raw.capture(), any(java.time.Duration.class));
        assertThat(event.getValue().getPayload()).contains("NEW_PASSWORD").doesNotContain(raw.getValue());
        for (UserStatus other : List.of(UserStatus.PENDING_VERIFICATION, UserStatus.INACTIVE, UserStatus.SUSPENDED)) {
            nurse.setStatus(other);
            assertThatThrownBy(() -> auth.sendPasswordLink(nurse.getId(), admin)).isInstanceOf(InvalidStateException.class);
        }
    }

    @Test
    void theLinkSetsANewPasswordEndsOldSessionsAndNeverReopensAnAccount() {
        VerificationToken link = new VerificationToken();
        link.setUserId(nurse.getId());
        link.setExpiresAt(Instant.now().plusSeconds(60));
        when(links.findByTokenHashAndPurpose(any(), any())).thenReturn(Optional.of(link));
        nurse.setStatus(UserStatus.INACTIVE);
        assertThatThrownBy(() -> auth.activateAccount("l", "new password")).isInstanceOf(InvalidVerificationTokenException.class);
        assertThat(nurse.getStatus()).isEqualTo(UserStatus.INACTIVE);
        nurse.setStatus(UserStatus.ACTIVE);
        auth.activateAccount("l", "new password");
        assertThat(link.isUsed()).isTrue();
        verify(tokens).deleteAllByUserId(nurse.getId());
        verify(values).set(startsWith("careround:session-end:"), matches("\\d+"), any(java.time.Duration.class));
    }

    private static String matches(String regex) {
        return org.mockito.ArgumentMatchers.matches(regex);
    }
}
