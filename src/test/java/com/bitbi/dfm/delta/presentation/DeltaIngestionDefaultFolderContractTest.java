package com.bitbi.dfm.delta.presentation;

import com.bitbi.dfm.delta.domain.SiteSyncState;
import com.bitbi.dfm.delta.grpc.v2.ClientEvent;
import com.bitbi.dfm.delta.grpc.v2.ServerEvent;
import com.bitbi.dfm.delta.grpc.v2.SessionMode;
import com.bitbi.dfm.delta.grpc.v2.SessionStart;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * An old Loader's first session to a site creates the folder {@code default} (issue #410, CR §2.3
 * path 2). The creation itself — atomic, once, a site with folders left alone — is
 * {@code SiteFolderServiceIntegrationTest}'s; this class pins where ingestion asks for it.
 */
class DeltaIngestionDefaultFolderContractTest extends DeltaIngestionContractTestSupport {

    @Test
    @DisplayName("a session start asks for default before the session opens")
    void aSessionStartEnsuresDefault() {
        openableBatch(UUID.randomUUID());

        List<ServerEvent> events = new CopyOnWriteArrayList<>();
        StreamObserver<ClientEvent> session = asyncStub.streamChanges(collect(events, new CountDownLatch(1)));
        session.onNext(start(SessionMode.FULL_SNAPSHOT, 1L));

        assertThat(events).isNotEmpty();
        assertThat(events.get(0).hasOpened()).as("the session opened").isTrue();
        verify(siteFolderService, times(1)).ensureDefaultFolder(SITE);
    }

    @Test
    @DisplayName("a session of a stale epoch is refused before it can create anything")
    void aStaleEpochCreatesNothing() {
        SiteSyncState wiped = SiteSyncState.initial(SITE);
        wiped.resetForWipe();
        when(syncRepo.findBySiteId(SITE)).thenReturn(Optional.of(wiped));

        List<ServerEvent> events = new CopyOnWriteArrayList<>();
        StreamObserver<ClientEvent> session = asyncStub.streamChanges(collect(events, new CountDownLatch(1)));
        session.onNext(ClientEvent.newBuilder()
                .setStart(SessionStart.newBuilder().setMode(SessionMode.DELTA).setFirstSeq(1L).setGeneration(0L))
                .build());

        assertThat(events).isNotEmpty();
        assertThat(events.get(0).hasError()).as("GENERATION_MISMATCH").isTrue();
        verify(siteFolderService, never()).ensureDefaultFolder(any());
    }
}
