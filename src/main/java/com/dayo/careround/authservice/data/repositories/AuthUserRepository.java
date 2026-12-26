package com.dayo.careround.authservice.data.repositories;

import org.springframework.data.repository.query.Param;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.Lock;
import jakarta.persistence.LockModeType;
import com.dayo.careround.authservice.data.models.AuthUser;
import com.dayo.careround.authservice.data.models.enums.UserRole;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface AuthUserRepository extends JpaRepository<AuthUser, UUID>, JpaSpecificationExecutor<AuthUser> {
    Optional<AuthUser>findByEmailOrPhoneNumber(String email, String phoneNumber);
    Optional<AuthUser> findByEmail(String email);
    Optional<AuthUser> findByPublicId(UUID publicId);
    // Switching an account off, and giving out new tokens, run one at a time for one person.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select u from AuthUser u where u.id = :id")
    Optional<AuthUser> findForUpdateById(@Param("id") UUID id);

    boolean existsByEmail(String email);
    Optional<AuthUser> findByPhoneNumber(String phoneNumber);

    boolean existsByPhoneNumber(String phoneNumber);
    boolean existsByRole(UserRole role);
    List<AuthUser> findByRoleIn(Collection<UserRole> roles);
}