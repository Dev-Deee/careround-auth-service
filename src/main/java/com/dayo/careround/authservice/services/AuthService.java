package com.dayo.careround.authservice.services;

import com.dayo.careround.authservice.dto.request.UnlockRequest;
import com.dayo.careround.authservice.utils.PhoneNumbers;
import org.springframework.beans.factory.annotation.Value;
import java.util.Optional;
import com.dayo.careround.authservice.config.JwtProperties;
import com.dayo.careround.authservice.data.models.AuthUser;
import com.dayo.careround.authservice.data.models.OutboxEvent;
import com.dayo.careround.authservice.data.models.RefreshToken;
import com.dayo.careround.authservice.data.models.VerificationToken;
import com.dayo.careround.authservice.data.models.enums.*;
import com.dayo.careround.authservice.data.repositories.AuthUserRepository;
import com.dayo.careround.authservice.data.repositories.OutboxEventRepository;
import com.dayo.careround.authservice.data.repositories.RefreshTokenRepository;
import com.dayo.careround.authservice.data.repositories.VerificationTokenRepository;
import com.dayo.careround.authservice.dto.request.*;
import com.dayo.careround.authservice.dto.response.AuthResponse;
import com.dayo.careround.authservice.exception.*;
import com.dayo.careround.authservice.grpc.LicenseVerificationClient;
import com.dayo.careround.authservice.grpc.WardVerificationClient;
import com.dayo.careround.authservice.utils.AuthMapper;
import com.dayo.careround.authservice.utils.GradeValidator;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.transaction.Transactional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class AuthService {

    private final JwtService jwtService;
    private final AuthUserRepository authUserRepository;
    private final RefreshTokenRepository refreshTokenRepository;
    private final VerificationTokenRepository verificationTokenRepository;
    private final OutboxEventRepository outboxEventRepository;
    private final JwtProperties jwtProperties;
    private final BCryptPasswordEncoder passwordEncoder;
    private final StringRedisTemplate redisTemplate;
    private final LicenseVerificationClient licenseVerificationClient;
    private final WardVerificationClient wardVerificationClient;
    private final ObjectMapper objectMapper;
    private final UnlockAttempts unlockAttempts;
    private final SessionEnd sessionEnd;
    private final TransactionTemplate transaction;

    @Value("${app.phone.default-country-code:234}")
    private String defaultCountryCode = "234";


    // ---------------------------------------------------------------
    // LOGIN
    // ---------------------------------------------------------------

    public AuthResponse login(LoginRequest request) {
        AuthUser user = authUserRepository
                .findByEmailOrPhoneNumber(request.identifier(), request.identifier())
                .or(() -> findByOtherPhoneForm(request.identifier()))
                .orElseThrow(InvalidCredentialsException::new);

        if (user.getStatus() != UserStatus.ACTIVE) {
            throw new AccountNotActiveException();
        }

        if (!passwordEncoder.matches(request.password(), user.getPasswordHash())) {
            throw new InvalidCredentialsException();
        }

        return transaction.execute(tx -> tokensFor(stillValid(user)));
    }

    // Checking a password takes time. Locked and read again before tokens are given out: the account may have been switched off, or
    // got another password, in between.
    private AuthUser stillValid(AuthUser checked) {
        AuthUser now = authUserRepository.findForUpdateById(checked.getId()).orElseThrow(InvalidCredentialsException::new);
        if (now.getStatus() != UserStatus.ACTIVE) throw new AccountNotActiveException();
        if (!Objects.equals(now.getPasswordHash(), checked.getPasswordHash())) throw new InvalidCredentialsException();
        return now;
    }

    private AuthResponse tokensFor(AuthUser user) {
        String accessToken = jwtService.generateAccessToken(
                user.getId(), user.getRole().name(), user.getGrade(),
                user.getAssignedWardId(), user.getPermissions());
        String rawRefreshToken = UUID.randomUUID().toString();
        refreshTokenRepository.save(AuthMapper.toRefreshToken(
                hashToken(rawRefreshToken), user.getId(), user.getRole().name(), jwtProperties.getRefreshTokenExpiryMs()));
        return AuthMapper.toAuthResponse(accessToken, rawRefreshToken, jwtProperties.getAccessTokenExpiryMs());
    }

    // "0803 ..." and "+234803 ..." log in to the same account, however the number was stored.
    private Optional<AuthUser> findByOtherPhoneForm(String identifier) {
        String phone;
        try {
            phone = PhoneNumbers.toE164(identifier, defaultCountryCode);
        } catch (InvalidPhoneNumberException e) {
            return Optional.empty(); // an email, or nothing we know: invalid credentials
        }
        return PhoneNumbers.storedForms(phone, defaultCountryCode).stream()
                .map(authUserRepository::findByPhoneNumber).flatMap(Optional::stream).findFirst();
    }

    // ---------------------------------------------------------------
    // REGISTER (admin-only)
    // ---------------------------------------------------------------

    public AuthUser register(RegisterRequest request, AuthUser creator) {
        requireMayCreate(creator, request);

        if (authUserRepository.existsByEmail(request.email())) {
            throw new UserAlreadyExistsException("Email already registered");
        }
        // Stored as E.164. A number registered before that in another form is still the same number.
        String phone = PhoneNumbers.toE164(request.phoneNumber(), defaultCountryCode);
        if (authUserRepository.existsByPhoneNumber(request.phoneNumber())
                || PhoneNumbers.storedForms(phone, defaultCountryCode).stream().anyMatch(authUserRepository::existsByPhoneNumber)) {
            throw new UserAlreadyExistsException("Phone number already registered");
        }
        GradeValidator.validate(request.role(), request.grade());

        boolean clinical = request.role() == UserRole.DOCTOR || request.role() == UserRole.NURSE;
        // Checked before the gRPC call: a null license number cannot be put on the proto and surfaced as a 500.
        if (clinical && (request.licenseNumber() == null || request.licenseNumber().isBlank())) {
            throw new LicenseNumberRequiredException("licenseNumber is required for " + request.role() + " accounts");
        }
        if (clinical && licenseVerificationClient.licenseNumberExists(request.licenseNumber())) {
            throw new UserAlreadyExistsException("This license number is already registered");
        }

        // assignedWardId becomes the JWT ward claim; null is allowed (e.g. ADMINs).
        if (request.assignedWardId() != null && !wardVerificationClient.wardExists(request.assignedWardId())) {
            throw new WardNotFoundException("No ward with that id");
        }

        return transaction.execute(tx -> {
            // Locked and read again: a token goes on for a while after its account was switched off, an account made with it would stay.
            requireMayCreate(authUserRepository.findForUpdateById(creator.getId()).orElseThrow(InvalidCredentialsException::new), request);
            AuthUser newUser = AuthMapper.toAuthUser(request);
            newUser.setPhoneNumber(phone);
            authUserRepository.save(newUser);
            issueRegistrationVerification(newUser, request);
            return newUser;
        });
    }

    private static void requireMayCreate(AuthUser creator, RegisterRequest request) {
        if (creator.getStatus() != UserStatus.ACTIVE) throw new AccountNotActiveException();
        if (request.role() == UserRole.ADMIN) {
            if (!creator.getPermissions().contains(AdminPermission.GRANT_PERMISSIONS)) {
                throw new InsufficientPermissionException("Only admins with GRANT_PERMISSIONS can create other admins");
            }
            if (!creator.getPermissions().containsAll(request.permissions())) {
                throw new PrivilegeEscalationException("Cannot grant permissions you do not hold");
            }
        } else if (!creator.getPermissions().contains(AdminPermission.CREATE_USER)) {
            throw new InsufficientPermissionException("You do not have permission to create staff accounts");
        }
    }

    // ---------------------------------------------------------------
    // ACTIVATE ACCOUNT
    // ---------------------------------------------------------------

    @Transactional
    public void activateAccount(String rawToken, String newPassword) {
        VerificationToken vt = findUsableActivationToken(rawToken);
        String hash = passwordEncoder.encode(newPassword);

        AuthUser user = authUserRepository.findForUpdateById(vt.getUserId())
                .orElseThrow(() -> new InvalidVerificationTokenException("Invalid or expired verification token"));
        useOnce(vt);
        // The same link chooses a first password and a new one. It never opens an account that was switched off.
        boolean newPasswordOnly = user.getStatus() == UserStatus.ACTIVE;
        if (!newPasswordOnly && user.getStatus() != UserStatus.PENDING_VERIFICATION) {
            throw new InvalidVerificationTokenException("Invalid or expired verification token");
        }

        user.setPasswordHash(hash);
        user.setStatus(UserStatus.ACTIVE);
        authUserRepository.save(user);

        if (newPasswordOnly) { // whoever used the old password is out
            refreshTokenRepository.deleteAllByUserId(user.getId());
            sessionEnd.refuseIssuedUntilNow(user.getId());
        }
    }

    // Decided by the database, after the person is locked: the same link twice at once, or one replaced meanwhile, works once at most.
    private void useOnce(VerificationToken vt) {
        if (verificationTokenRepository.useOnce(vt.getId()) != 1) {
            throw new InvalidVerificationTokenException("Invalid or expired verification token");
        }
    }

    // Used by the emailed link's set-password page: rejects unknown, used or expired tokens up front.
    public void checkActivationToken(String rawToken) {
        findUsableActivationToken(rawToken);
    }

    private VerificationToken findUsableActivationToken(String rawToken) {
        VerificationToken vt = verificationTokenRepository
                .findByTokenHashAndPurpose(hashToken(rawToken), VerificationTokenPurpose.ACCOUNT_ACTIVATION)
                .orElseThrow(() -> new InvalidVerificationTokenException("Invalid or expired verification token"));

        if (vt.isUsed() || vt.getExpiresAt().isBefore(Instant.now())) {
            throw new InvalidVerificationTokenException("Invalid or expired verification token");
        }
        return vt;
    }

    // ---------------------------------------------------------------
    // RESEND ACTIVATION
    // ---------------------------------------------------------------

    @Transactional
    public void resendActivation(String email) {
        AuthUser user = authUserRepository.findByEmail(email)
                .orElseThrow(() -> new UserNotFoundException("No user with that email"));

        if (user.getStatus() != UserStatus.PENDING_VERIFICATION) {
            throw new InvalidStateException("Account is not pending verification");
        }

        verificationTokenRepository.invalidateAllForUserAndPurpose(user.getId(), VerificationTokenPurpose.ACCOUNT_ACTIVATION);
        issueResendVerification(user, "ACTIVATION");
    }

    /** For someone who forgot their password: a link to choose a new one, asked for by an administrator. */
    @Transactional
    public void sendPasswordLink(UUID userId, UUID adminId) {
        AuthUser user = authUserRepository.findForUpdateById(userId)
                .orElseThrow(() -> new UserNotFoundException("No user with that id"));
        if (user.getStatus() == UserStatus.PENDING_VERIFICATION) {
            throw new InvalidStateException("This person has not chosen a password yet: send the invitation again instead");
        }
        if (user.getStatus() != UserStatus.ACTIVE) {
            throw new InvalidStateException("This account is switched off. Switch it on first");
        }
        verificationTokenRepository.invalidateAllForUserAndPurpose(userId, VerificationTokenPurpose.ACCOUNT_ACTIVATION);
        issueResendVerification(user, "NEW_PASSWORD");
        log.info("AUDIT new-password link requested: userId={} by={}", userId, adminId);
    }

    // ---------------------------------------------------------------
    // REFRESH
    // ---------------------------------------------------------------

    // A token works once, also when two requests bring it at the same time, and never again after the account was switched off.
    @Transactional
    public AuthResponse refresh(RefreshRequest request) {
        return renew(usableToken(request.refreshToken()));
    }

    private record Session(AuthUser user, RefreshToken token) {}

    private Session usableToken(String rawToken) {
        String hash = hashToken(rawToken);
        AuthUser user = refreshTokenRepository.findUserIdByTokenHash(hash).flatMap(authUserRepository::findForUpdateById)
                .orElseThrow(() -> new TokenException("Invalid refresh token"));
        return new Session(user, requireUsable(rawToken, user));
    }

    private RefreshToken requireUsable(String rawToken, AuthUser user) {
        RefreshToken stored = refreshTokenRepository.findByTokenHash(hashToken(rawToken)).orElseThrow(() -> new TokenException("Invalid refresh token"));
        if (stored.isRevoked()) throw new TokenException("Refresh token has been revoked");
        if (stored.getExpiresAt().isBefore(Instant.now())) throw new TokenException("Refresh token has expired");
        if (user.getStatus() != UserStatus.ACTIVE) throw new TokenException("This account is switched off");
        return stored;
    }

    private AuthResponse renew(Session session) {
        session.token().setRevoked(true);
        session.token().setRevokedAt(Instant.now());
        refreshTokenRepository.save(session.token());

        return tokensFor(session.user());
    }

    // ---------------------------------------------------------------
    // UNLOCK
    // ---------------------------------------------------------------

    /**
     * The refresh token of the locked session and the password. Without that token nobody can guess here at all; with it, thirty
     * wrong passwords in 15 minutes stop this one person only (429). They can still log in as usual.
     */
    public AuthResponse unlock(UnlockRequest request) {
        AuthUser user = refreshTokenRepository.findUserIdByTokenHash(hashToken(request.refreshToken())).flatMap(authUserRepository::findById)
                .orElseThrow(() -> new TokenException("Invalid refresh token"));
        requireUsable(request.refreshToken(), user);
        // Counting and checking hold no lock and no transaction: Redis may be slow to say that it is away.
        unlockAttempts.before(user.getId());
        if (!passwordEncoder.matches(request.password(), user.getPasswordHash())) {
            throw new InvalidCredentialsException();
        }
        unlockAttempts.clear(user.getId());
        return transaction.execute(tx -> {
            Session session = usableToken(request.refreshToken());
            stillValid(user);
            return renew(session);
        });
    }

    // ---------------------------------------------------------------
    // LOGOUT
    // ---------------------------------------------------------------

    public void logout(String rawRefreshToken) {
        refreshTokenRepository.findByTokenHash(hashToken(rawRefreshToken)).ifPresent(token -> {
            token.setRevoked(true);
            token.setRevokedAt(Instant.now());
            refreshTokenRepository.save(token);
        });
    }

    // ---------------------------------------------------------------
    // CHANGE PASSWORD
    // ---------------------------------------------------------------

    /** Ends every session of the person, this one too: they log in with the new password. Links for a new password stop working. */
    public void changePassword(UUID userId, ChangePasswordRequest request) {
        AuthUser user = authUserRepository.findById(userId)
                .orElseThrow(InvalidCredentialsException::new);

        if (!passwordEncoder.matches(request.currentPassword(), user.getPasswordHash())) {
            throw new InvalidCredentialsException();
        }
        String hash = passwordEncoder.encode(request.newPassword());
        transaction.executeWithoutResult(tx -> {
            AuthUser locked = stillValid(user);
            locked.setPasswordHash(hash);
            authUserRepository.save(locked);
            refreshTokenRepository.deleteAllByUserId(userId);
            verificationTokenRepository.invalidateAllForUserAndPurpose(userId, VerificationTokenPurpose.ACCOUNT_ACTIVATION);
            sessionEnd.refuseIssuedUntilNow(userId); // under the lock: it must not overwrite a switch-off that comes right after
        });
    }

    // ---------------------------------------------------------------
    // CHANGE EMAIL
    // ---------------------------------------------------------------

    @Transactional
    public void changeEmail(UUID userId, ChangeEmailRequest request) {
        AuthUser user = authUserRepository.findForUpdateById(userId)
                .orElseThrow(InvalidCredentialsException::new);
        if (user.getStatus() != UserStatus.ACTIVE) throw new AccountNotActiveException();

        if (!passwordEncoder.matches(request.currentPassword(), user.getPasswordHash())) {
            throw new InvalidCredentialsException();
        }
        if (authUserRepository.existsByEmail(request.newEmail())) {
            throw new UserAlreadyExistsException("Email already in use");
        }

        verificationTokenRepository.invalidateAllForUserAndPurpose(userId, VerificationTokenPurpose.EMAIL_CHANGE);

        user.setPendingEmail(request.newEmail());
        authUserRepository.save(user);
        issueEmailChangeVerification(user);
    }

    @Transactional
    public void confirmEmailChange(String rawToken) {
        VerificationToken vt = verificationTokenRepository
                .findByTokenHashAndPurpose(hashToken(rawToken), VerificationTokenPurpose.EMAIL_CHANGE)
                .orElseThrow(() -> new InvalidVerificationTokenException("Invalid or expired verification token"));

        if (vt.isUsed() || vt.getExpiresAt().isBefore(Instant.now())) {
            throw new InvalidVerificationTokenException("Invalid or expired verification token");
        }

        AuthUser user = authUserRepository.findForUpdateById(vt.getUserId())
                .filter(u -> u.getStatus() == UserStatus.ACTIVE)
                .orElseThrow(() -> new InvalidVerificationTokenException("Invalid or expired verification token"));
        useOnce(vt);

        if (user.getPendingEmail() == null) {
            throw new InvalidStateException("No pending email change for this account");
        }

        user.setEmail(user.getPendingEmail());
        user.setPendingEmail(null);
        authUserRepository.save(user);

        refreshTokenRepository.deleteAllByUserId(user.getId());
    }

    private void issueEmailChangeVerification(AuthUser user) {
        String rawToken = UUID.randomUUID().toString();

        VerificationToken vt = new VerificationToken();
        vt.setUserId(user.getId());
        vt.setTokenHash(hashToken(rawToken));
        vt.setPurpose(VerificationTokenPurpose.EMAIL_CHANGE);
        vt.setExpiresAt(Instant.now().plus(1, ChronoUnit.HOURS));
        verificationTokenRepository.save(vt);

        // The link opens the account, so it is never logged. Nothing sends it yet: that comes with the real e-mail service.
        log.info("Email change asked for: userId={}", user.getId());
    }

    // ---------------------------------------------------------------
    // CANCEL AND DELETE PENDING ACCOUNT
    // ---------------------------------------------------------------

    @Transactional
    public void cancelPendingAccount(UUID userId) {
        AuthUser user = authUserRepository.findForUpdateById(userId)
                .orElseThrow(() -> new UserNotFoundException("No user with that id"));

        if (user.getStatus() != UserStatus.PENDING_VERIFICATION) {
            throw new AccountNotCancellableException(
                    "Only a PENDING_VERIFICATION account can be cancelled — current status: " + user.getStatus());
        }

        verificationTokenRepository.deleteAllByUserId(userId);
        redisTemplate.delete("activation-token:" + userId);

        Map<String, Object> payload = new HashMap<>();
        payload.put("userId", userId.toString());

        outboxEventRepository.save(buildOutboxEvent(
                "user-registration-cancelled-" + userId,
                "user.registration_cancelled",
                serialize(payload)));

        authUserRepository.delete(user);
    }

    // ---------------------------------------------------------------
    // PRIVATE HELPERS — verification issuing (split events, mapper-driven)
    // ---------------------------------------------------------------

    private void issueRegistrationVerification(AuthUser user, RegisterRequest request) {
        // The token stays in Redis/DB; notification-service fetches the link over gRPC, never via Kafka.
        createAndStashActivationToken(user, Duration.ofHours(1));
        outboxEventRepository.save(buildOutboxEvent(
                "user-registered-" + user.getId(),
                "user.registered",
                serialize(AuthMapper.toUserRegisteredPayload(user, request))));
    }

    private void issueResendVerification(AuthUser user, String purpose) {
        createAndStashActivationToken(user, Duration.ofMinutes(30));
        outboxEventRepository.save(buildOutboxEvent(
                "verification-resent-" + user.getId() + "-" + Instant.now().toEpochMilli(),
                "user.verification_resent",
                serialize(AuthMapper.toVerificationResentPayload(user, purpose))));
    }

    private void createAndStashActivationToken(AuthUser user, Duration expiry) {
        String rawToken = UUID.randomUUID().toString();

        VerificationToken vt = new VerificationToken();
        vt.setUserId(user.getId());
        vt.setTokenHash(hashToken(rawToken));
        vt.setPurpose(VerificationTokenPurpose.ACCOUNT_ACTIVATION);
        vt.setExpiresAt(Instant.now().plus(expiry));
        verificationTokenRepository.save(vt);

        // Temporarily hold the RAW token in Redis, keyed by userId, so notification-service
        // can retrieve it via gRPC — the hash stored above can never be reversed back to this.
        redisTemplate.opsForValue().set(
                "activation-token:" + user.getId(),
                rawToken,
                expiry
        );
    }

    private OutboxEvent buildOutboxEvent(String idempotencyKey, String eventType, String payload) {
        OutboxEvent event = new OutboxEvent();
        event.setIdempotencyKey(idempotencyKey);
        event.setEventType(eventType);
        event.setStatus(OutboxStatus.PENDING);
        event.setPayload(payload);
        event.setAttempts(0);
        event.setNextRetryAt(Instant.now());
        event.setCreatedAt(Instant.now());
        return event;
    }

    private String serialize(Object payload) {
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (Exception e) {
            throw new RuntimeException("Failed to serialize event payload", e);
        }
    }

    private String hashToken(String token) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(token.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(hash);
        } catch (Exception e) {
            throw new RuntimeException("Failed to hash token", e);
        }
    }
}