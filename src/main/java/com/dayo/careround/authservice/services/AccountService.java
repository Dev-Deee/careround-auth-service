package com.dayo.careround.authservice.services;

import com.dayo.careround.authservice.exception.DownstreamServiceUnavailableException;
import com.dayo.careround.authservice.data.models.enums.UserRole;
import com.dayo.careround.authservice.data.models.AuthUser;
import com.dayo.careround.authservice.data.models.enums.UserStatus;
import com.dayo.careround.authservice.data.models.enums.VerificationTokenPurpose;
import com.dayo.careround.authservice.data.repositories.AuthUserRepository;
import com.dayo.careround.authservice.data.repositories.RefreshTokenRepository;
import com.dayo.careround.authservice.data.repositories.VerificationTokenRepository;
import com.dayo.careround.authservice.dto.response.AccountSwitchResponse;
import com.dayo.careround.authservice.exception.InvalidStateException;
import com.dayo.careround.authservice.exception.StillInChargeException;
import com.dayo.careround.authservice.exception.UserNotFoundException;
import com.dayo.careround.authservice.grpc.StaffDutyClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

/** Switching an account off and on again. */
@Slf4j
@Service
@RequiredArgsConstructor
public class AccountService {

    private final AuthUserRepository users;
    private final RefreshTokenRepository refreshTokens;
    private final VerificationTokenRepository verificationTokens;
    private final StaffDutyClient duty;
    private final SessionEnd sessionEnd;
    private final TransactionTemplate transaction;

    /**
     * Every session ends at once. Someone who holds charge keeps the account until charge is handed on, so that no ward is
     * left without a charge nurse. Repeating it is safe.
     */
    public AccountSwitchResponse switchOff(UUID userId, UUID adminId) {
        AuthUser user = find(userId);
        if (userId.equals(adminId)) throw new InvalidStateException("You cannot switch off your own account");
        if (user.getStatus() == UserStatus.PENDING_VERIFICATION) {
            throw new InvalidStateException("This person was only invited: cancel the invitation instead");
        }
        requireEnoughRights(find(adminId), user);
        List<UUID> charge = duty.endDuty(userId, adminId, false); // also clocks them out; asked before the transaction opens
        if (!charge.isEmpty()) throw new StillInChargeException(charge);
        transaction.executeWithoutResult(tx -> {
            AuthUser locked = lockBoth(userId, adminId);
            locked.setStatus(UserStatus.INACTIVE);
            users.save(locked);
            refreshTokens.deleteAllByUserId(userId);
            for (VerificationTokenPurpose purpose : VerificationTokenPurpose.values()) {
                verificationTokens.invalidateAllForUserAndPurpose(userId, purpose); // a link still in the mail must not open it again
            }
        });
        boolean ended = tellTheGateway(userId);
        charge = dutyTakenMeanwhile(userId, adminId);
        if (!charge.isEmpty()) { // charge came between the two questions: the ward keeps its charge nurse
            transaction.executeWithoutResult(tx -> {
                AuthUser locked = lockBoth(userId, adminId);
                locked.setStatus(UserStatus.ACTIVE);
                users.save(locked);
            });
            tellTheGateway(userId);
            throw new StillInChargeException("This nurse was put in charge of a ward just now, so the account stays on. They must log in "
                    + "and clock in again. Give charge to someone else first", charge);
        }
        // No audit table exists in auth-service; this line is the record, next to ward-service's ACCOUNT_SWITCHED_OFF.
        log.info("AUDIT account switched off: userId={} by={} sessionsEnded={}", userId, adminId, ended);
        return new AccountSwitchResponse(userId, UserStatus.INACTIVE, ended);
    }

    /**
     * With the old password; an administrator can send a link for a new one. For an account that is on already it only tells the
     * gateway again, in case that failed before.
     */
    public AccountSwitchResponse switchOn(UUID userId, UUID adminId) {
        find(userId);
        transaction.executeWithoutResult(tx -> {
            AuthUser locked = lockBoth(userId, adminId);
            if (locked.getStatus() == UserStatus.PENDING_VERIFICATION) {
                throw new InvalidStateException("This person has not chosen a password yet: send the invitation again instead");
            }
            locked.setStatus(UserStatus.ACTIVE);
            users.save(locked);
        });
        boolean told = tellTheGateway(userId);
        log.info("AUDIT account switched on: userId={} by={} gatewayTold={}", userId, adminId, told);
        return new AccountSwitchResponse(userId, UserStatus.ACTIVE, told);
    }

    // What the database says now, written while the row is locked: off and on right after each other never end the wrong way round.
    private boolean tellTheGateway(UUID userId) {
        return Boolean.TRUE.equals(transaction.execute(tx -> users.findForUpdateById(userId)
                .map(u -> u.getStatus() == UserStatus.ACTIVE ? sessionEnd.allowNew(userId) : sessionEnd.refuseAll(userId)).orElse(false)));
    }

    private List<UUID> dutyTakenMeanwhile(UUID userId, UUID adminId) {
        try {
            return duty.endDuty(userId, adminId, true);
        } catch (DownstreamServiceUnavailableException e) {
            log.error("Not checked again whether {} clocked in or got charge while the account was switched off: {}", userId, e.getMessage());
            return List.of();
        }
    }

    // Both rows, always in the same order: two administrators cannot switch each other off at the same moment.
    private AuthUser lockBoth(UUID userId, UUID adminId) {
        Map<UUID, AuthUser> locked = new HashMap<>();
        Stream.of(userId, adminId).distinct().sorted().forEach(id -> users.findForUpdateById(id).ifPresent(u -> locked.put(id, u)));
        if (!locked.containsKey(userId)) throw new UserNotFoundException("No user with that id");
        requireEnoughRights(locked.get(adminId), locked.get(userId));
        return locked.get(userId);
    }

    // The same rule as for giving rights: nobody decides about an administrator who may do more than they may themselves.
    private static void requireEnoughRights(AuthUser admin, AuthUser target) {
        if (admin == null || admin.getStatus() != UserStatus.ACTIVE) throw new AccessDeniedException("Your own account is switched off");
        if (target.getRole() == UserRole.ADMIN && !admin.getPermissions().containsAll(target.getPermissions())) {
            throw new AccessDeniedException("This administrator has rights that you do not have");
        }
    }

    private AuthUser find(UUID userId) {
        return users.findById(userId).orElseThrow(() -> new UserNotFoundException("No user with that id"));
    }
}
