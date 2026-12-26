package com.dayo.careround.authservice.services;

import com.dayo.careround.authservice.config.JwtProperties;
import com.dayo.careround.authservice.data.models.AuthUser;
import com.dayo.careround.authservice.data.models.enums.UserRole;
import com.dayo.careround.authservice.data.models.enums.UserStatus;
import com.dayo.careround.authservice.data.models.enums.AdminPermission;
import com.dayo.careround.authservice.data.repositories.*;
import com.dayo.careround.authservice.dto.request.LoginRequest;
import com.dayo.careround.authservice.dto.request.RegisterRequest;
import com.dayo.careround.authservice.exception.InvalidCredentialsException;
import com.dayo.careround.authservice.exception.InvalidPhoneNumberException;
import com.dayo.careround.authservice.exception.UserAlreadyExistsException;
import com.dayo.careround.authservice.grpc.LicenseVerificationClient;
import com.dayo.careround.authservice.grpc.WardVerificationClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** 11a: one phone number is one account, however it is written. */
class StaffPhoneTest {

    private final AuthUserRepository users = mock(AuthUserRepository.class);
    private final BCryptPasswordEncoder passwords = mock(BCryptPasswordEncoder.class);
    private final AuthService service = new AuthService(mock(JwtService.class), users, mock(RefreshTokenRepository.class),
            mock(VerificationTokenRepository.class), mock(OutboxEventRepository.class), mock(JwtProperties.class), passwords,
            mock(StringRedisTemplate.class), mock(LicenseVerificationClient.class), mock(WardVerificationClient.class), new ObjectMapper(), mock(UnlockAttempts.class), mock(SessionEnd.class), null);

    private void register(String phone) {
        AuthUser admin = new AuthUser();
        admin.setStatus(UserStatus.ACTIVE);
        admin.setPermissions(Set.of(AdminPermission.CREATE_USER));
        service.register(new RegisterRequest("A", "B", "a@host.test", phone, UserRole.NURSE, "STAFF_NURSE", null, null, "LIC", Set.of()), admin);
    }

    @Test
    void aNumberRegisteredInAnotherFormIsTaken() {
        when(users.existsByPhoneNumber("08031234567")).thenReturn(true); // stored before E.164
        assertThatThrownBy(() -> register("+234 803 123 4567")).isInstanceOf(UserAlreadyExistsException.class);
        when(users.existsByPhoneNumber("08031234567")).thenReturn(false);
        when(users.existsByPhoneNumber("2348031234567")).thenReturn(true);
        assertThatThrownBy(() -> register("08031234567")).isInstanceOf(UserAlreadyExistsException.class);
        when(users.existsByPhoneNumber("2348031234567")).thenReturn(false);
        when(users.existsByPhoneNumber("+2348031234567")).thenReturn(true);
        assertThatThrownBy(() -> register("0803-123-4567")).isInstanceOf(UserAlreadyExistsException.class);
        assertThatThrownBy(() -> register("12345")).isInstanceOf(InvalidPhoneNumberException.class);
    }

    // Reaching the password check proves that the account was found.
    @Test
    void loginFindsTheAccountInEitherForm() {
        AuthUser user = new AuthUser();
        user.setStatus(UserStatus.ACTIVE);
        when(users.findByEmailOrPhoneNumber(any(), any())).thenReturn(Optional.empty());
        when(users.findByPhoneNumber(any())).thenReturn(Optional.empty());
        for (String[] c : new String[][]{{"08031234567", "+2348031234567"}, {"+2348031234567", "08031234567"},
                {"0803 123 4567", "2348031234567"}, {"2348031234567", "+2348031234567"}}) {
            reset(passwords);
            when(users.findByPhoneNumber(c[1])).thenReturn(Optional.of(user));
            assertThatThrownBy(() -> service.login(new LoginRequest(c[0], "x"))).isInstanceOf(InvalidCredentialsException.class);
            verify(passwords).matches(any(), any());
            when(users.findByPhoneNumber(c[1])).thenReturn(Optional.empty());
        }
        assertThatThrownBy(() -> service.login(new LoginRequest("nobody@host.test", "x"))).isInstanceOf(InvalidCredentialsException.class);
    }
}
