package com.dayo.careround.authservice.dto.response;

import com.dayo.careround.authservice.data.models.enums.UserStatus;

import java.util.UUID;

/** sessionsEnded=false: Redis was away, and someone logged in already can go on for up to 15 minutes. */
public record AccountSwitchResponse(UUID userId, UserStatus status, boolean sessionsEnded) {}
