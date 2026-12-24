package com.dayo.careround.authservice.dto;

import com.dayo.careround.authservice.data.models.enums.UserRole;
import com.dayo.careround.authservice.dto.request.RegisterRequest;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class RegisterRequestTest {

    @Test
    void permissionsLeftOutMeansNone() {
        assertThat(new RegisterRequest("A", "B", "a@host.test", "+2348030000000", UserRole.ADMIN, null, null, null, null, null).permissions()).isEmpty();
    }
}
