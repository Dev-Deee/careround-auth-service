package com.dayo.careround.authservice.grpc;

import com.dayo.careround.authservice.data.models.enums.UserStatus;
import com.dayo.careround.authservice.data.repositories.AuthUserRepository;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import lombok.RequiredArgsConstructor;
import net.devh.boot.grpc.server.service.GrpcService;

import java.util.UUID;

/** Role, ward and whether the account works, for ward-service. No contact details. */
@GrpcService
@RequiredArgsConstructor
public class StaffAccountGrpcService extends StaffAccountServiceGrpc.StaffAccountServiceImplBase {

    private final AuthUserRepository users;

    @Override
    public void getStaffAccount(StaffAccountRequest request, StreamObserver<StaffAccountResponse> responseObserver) {
        UUID id;
        try {
            id = UUID.fromString(request.getUserId());
        } catch (IllegalArgumentException e) {
            responseObserver.onError(Status.INVALID_ARGUMENT.withDescription("user_id is not a UUID").asRuntimeException());
            return;
        }
        StaffAccountResponse.Builder reply = StaffAccountResponse.newBuilder().setFound(false);
        users.findById(id).ifPresent(u -> reply.setFound(true).setRole(u.getRole().name()).setActive(u.getStatus() == UserStatus.ACTIVE)
                .setWardId(u.getAssignedWardId() == null ? "" : u.getAssignedWardId().toString()));
        responseObserver.onNext(reply.build());
        responseObserver.onCompleted();
    }
}
