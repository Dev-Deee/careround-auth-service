package com.dayo.careround.authservice.services;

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
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;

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
        List<UUID> charge = duty.endDuty(userId, adminId); // also clocks them out; asked before the transaction opens
        if (!charge.isEmpty()) throw new StillInChargeException(charge);
        transaction.executeWithoutResult(tx -> {
            AuthUser locked = users.findForUpdateById(userId).orElseThrow(() -> new UserNotFoundException("No user with that id"));
            locked.setStatus(UserStatus.INACTIVE);
            users.save(locked);
            refreshTokens.deleteAllByUserId(userId);
            for (VerificationTokenPurpose purpose : VerificationTokenPurpose.values()) {
                verificationTokens.invalidateAllForUserAndPurpose(userId, purpose); // a link still in the mail must not open it again
            }
        });
        boolean ended = sessionEnd.refuseAll(userId);
        // No audit table exists in auth-service; this line is the record, next to ward-service's ACCOUNT_SWITCHED_OFF.
        log.info("AUDIT account switched off: userId={} by={} sessionsEnded={}", userId, adminId, ended);
        return new AccountSwitchResponse(userId, UserStatus.INACTIVE, ended);
    }

    /** With the old password; an administrator can send a link for a new one. */
    public AccountSwitchResponse switchOn(UUID userId, UUID adminId) {
        find(userId);
        transaction.executeWithoutResult(tx -> {
            AuthUser locked = users.findForUpdateById(userId).orElseThrow(() -> new UserNotFoundException("No user with that id"));
            if (locked.getStatus() != UserStatus.INACTIVE && locked.getStatus() != UserStatus.SUSPENDED) {
                throw new InvalidStateException("This account is not switched off");
            }
            locked.setStatus(UserStatus.ACTIVE);
            users.save(locked);
        });
        sessionEnd.allowNew(userId);
        log.info("AUDIT account switched on: userId={} by={}", userId, adminId);
        return new AccountSwitchResponse(userId, UserStatus.ACTIVE, true);
    }

    private AuthUser find(UUID userId) {
        return users.findById(userId).orElseThrow(() -> new UserNotFoundException("No user with that id"));
    }
}
