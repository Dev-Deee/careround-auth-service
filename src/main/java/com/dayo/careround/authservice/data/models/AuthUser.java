package com.dayo.careround.authservice.data.models;

import com.dayo.careround.authservice.data.models.enums.AdminPermission;
import com.dayo.careround.authservice.data.models.enums.UserRole;
import com.dayo.careround.authservice.data.models.enums.UserStatus;
import org.hibernate.annotations.DynamicUpdate;
import jakarta.persistence.*;
import lombok.Data;
import java.time.Instant;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

@Data
@Entity
@DynamicUpdate // writes only what changed: never an old status back
@Table(name = "auth_users", indexes = {
        @Index(name = "idx_auth_users_email", columnList = "email"),
        @Index(name = "idx_auth_users_phone", columnList = "phone_number")
})
public class AuthUser {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(nullable = false, unique = true, updatable = false)
    private UUID publicId = UUID.randomUUID();

    @Column(nullable = false, unique = true)
    private String email;

    @Column(nullable = false, unique = true)
    private String phoneNumber;

    @Column
    private String passwordHash;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private UserRole role;

    @Column
    private String grade; // DoctorGrade or NurseGrade depending on role

    @Column
    private String pendingEmail;

    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "auth_user_permissions", joinColumns = @JoinColumn(name = "auth_user_id"))
    @Enumerated(EnumType.STRING)
    @Column(name = "permission")
    private Set<AdminPermission> permissions = new HashSet<>();

    @Column
    private UUID assignedWardId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private UserStatus status = UserStatus.ACTIVE;

    @Column(nullable = false, updatable = false)
    private Instant createdAt = Instant.now();
}