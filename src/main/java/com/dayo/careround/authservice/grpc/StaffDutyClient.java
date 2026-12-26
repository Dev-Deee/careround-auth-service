package com.dayo.careround.authservice.grpc;

import com.dayo.careround.authservice.exception.DownstreamServiceUnavailableException;
import com.dayo.careround.wardservice.grpc.EndDutyRequest;
import com.dayo.careround.wardservice.grpc.StaffDutyServiceGrpc;
import io.grpc.StatusRuntimeException;
import net.devh.boot.grpc.client.inject.GrpcClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@Service
public class StaffDutyClient {

    @GrpcClient("ward-service")
    private StaffDutyServiceGrpc.StaffDutyServiceBlockingStub dutyStub;

    @Value("${app.grpc.deadline-ms:5000}")
    private long deadlineMs;

    /** Clocks the person out. Not empty: nothing was changed, because they are in charge of these wards. again: asked a second time. */
    public List<UUID> endDuty(UUID staffId, UUID adminId, boolean again) {
        try {
            return dutyStub.withDeadlineAfter(deadlineMs, TimeUnit.MILLISECONDS)
                    .endDuty(EndDutyRequest.newBuilder().setStaffId(staffId.toString()).setAdminId(adminId.toString()).setAgain(again).build())
                    .getChargeWardIdsList().stream().map(UUID::fromString).toList();
        } catch (StatusRuntimeException e) {
            throw new DownstreamServiceUnavailableException("Could not check whether this person is in charge of a ward (ward-service: "
                    + e.getStatus().getCode() + ")", e);
        }
    }
}
