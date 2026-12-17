package com.bitbi.dfm.delta.presentation;

import com.bitbi.dfm.delta.grpc.v2.ClientEvent;
import com.bitbi.dfm.delta.grpc.v2.FolderInventory;
import com.bitbi.dfm.delta.grpc.v2.ServerEvent;
import com.bitbi.dfm.delta.grpc.v2.SessionMode;
import com.bitbi.dfm.delta.grpc.v2.SessionStart;
import com.bitbi.dfm.delta.grpc.v2.SyncStateRequest;
import com.bitbi.dfm.delta.grpc.v2.SyncStateResponse;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * The period-folders contract is in the proto before any of its behaviour is (issue #413, epic
 * #407): the client pins the proto this server merged, and the packages that implement it come
 * later. Until they do, nothing folder-scoped may be accepted by accident — which is what this
 * class pins.
 */
class DeltaIngestionFolderContractOnlyTest extends DeltaIngestionContractTestSupport {

    @Test
    @DisplayName("a FOLDER_SNAPSHOT session is refused INVALID_ARGUMENT before anything is opened")
    void folderSnapshotIsRefused() throws Exception {
        openableBatch(UUID.randomUUID());

        Refusal refusal = startSession(SessionStart.newBuilder()
                .setMode(SessionMode.FOLDER_SNAPSHOT).setFirstSeq(1L).setFolderKey("f2025").build());

        assertThat(refusal.events()).as("no SessionOpened, no ServerError").isEmpty();
        assertThat(refusal.status().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(refusal.status().getDescription()).contains("FOLDER_SNAPSHOT");
        verify(batchLifecycle, never()).startBatch(any(), any(), any());
        verify(siteFolderService, never()).ensureDefaultFolder(any());
    }

    @Test
    @DisplayName("a session mode this server does not know is refused, not run as an ordinary session")
    void anUnknownModeIsRefused() throws Exception {
        openableBatch(UUID.randomUUID());

        // 99 is no value of SessionMode: the generated enum reads it as UNRECOGNIZED, which used to
        // fall past both the gap check (DELTA / CONTINUOUS) and the re-baseline branch
        // (FULL_SNAPSHOT) and open a batch whose session_mode was the string "UNRECOGNIZED".
        Refusal refusal = startSession(SessionStart.newBuilder().setModeValue(99).setFirstSeq(500L).build());

        assertThat(refusal.events()).isEmpty();
        assertThat(refusal.status().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(refusal.status().getDescription()).contains("99");
        verify(batchLifecycle, never()).startBatch(any(), any(), any());
        verify(siteFolderService, never()).ensureDefaultFolder(any());
    }

    @Test
    @DisplayName("the three modes the server implements still open a session")
    void theImplementedModesStillOpen() throws Exception {
        for (SessionMode mode : List.of(SessionMode.DELTA, SessionMode.FULL_SNAPSHOT, SessionMode.CONTINUOUS)) {
            openableBatch(UUID.randomUUID());
            List<ServerEvent> events = new CopyOnWriteArrayList<>();
            StreamObserver<ClientEvent> session =
                    asyncStub.streamChanges(collect(events, new CountDownLatch(1)));
            session.onNext(start(mode, 1L));

            assertThat(events).as("events for " + mode).isNotEmpty();
            assertThat(events.get(0).hasOpened()).as(mode + " opened").isTrue();
            session.onCompleted();
        }
    }

    @Test
    @DisplayName("SyncFolders and ListFolders are in the contract and not implemented yet")
    void theFolderCallsAreUnimplemented() {
        assertThatThrownBy(() -> blockingStub.syncFolders(FolderInventory.newBuilder()
                .setSiteId(SITE.toString()).build()))
                .isInstanceOfSatisfying(StatusRuntimeException.class, e ->
                        assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.UNIMPLEMENTED));
        assertThatThrownBy(() -> blockingStub.listFolders(SyncStateRequest.newBuilder()
                .setSiteId(SITE.toString()).build()))
                .isInstanceOfSatisfying(StatusRuntimeException.class, e ->
                        assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.UNIMPLEMENTED));
    }

    @Test
    @DisplayName("GetSyncState announces no capability: folders/1 waits for the packages that implement it")
    void noFeatureIsAnnounced() {
        SyncStateResponse response = blockingStub.getSyncState(SyncStateRequest.newBuilder()
                .setSiteId(SITE.toString()).build());

        assertThat(response.getFeaturesList()).isEmpty();
    }

    private record Refusal(List<ServerEvent> events, Status status) {
    }

    private Refusal startSession(SessionStart start) throws InterruptedException {
        List<ServerEvent> events = new CopyOnWriteArrayList<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(1);
        StreamObserver<ClientEvent> session = asyncStub.streamChanges(new StreamObserver<>() {
            @Override
            public void onNext(ServerEvent event) {
                events.add(event);
            }

            @Override
            public void onError(Throwable t) {
                failure.set(t);
                done.countDown();
            }

            @Override
            public void onCompleted() {
                done.countDown();
            }
        });
        session.onNext(ClientEvent.newBuilder().setStart(start).build());
        assertThat(done.await(5, TimeUnit.SECONDS)).as("the server ended the call").isTrue();
        assertThat(failure.get()).as("the call ended with a status, not a clean completion").isNotNull();
        return new Refusal(events, Status.fromThrowable(failure.get()));
    }
}
