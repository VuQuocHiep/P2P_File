package vn.edu.p2p.client.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;
import vn.edu.p2p.client.exception.TrackerFailure;
import vn.edu.p2p.client.mapper.JobMapper;
import vn.edu.p2p.client.mapper.TrackerResponseMapper;
import vn.edu.p2p.client.model.Entry;
import vn.edu.p2p.client.network.TrackerGateway;
import vn.edu.p2p.client.repository.*;
import vn.edu.p2p.client.storage.PeerStorage;
import vn.edu.p2p.common.model.Manifest;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PeerRoomSharingTest {
    @TempDir Path temp;
    final ObjectMapper json = new ObjectMapper();
    PeerStorage storage;
    PeerContext context;
    TrackerGateway tracker;
    PeerSessionService sessionService;
    PeerLibraryService libraryService;
    PeerRoomService roomService;
    PeerDownloadService downloadService;

    @BeforeEach
    void setup() throws Exception {
        storage = new PeerStorage(temp.toString(), json);
        tracker = mock(TrackerGateway.class);
        when(tracker.token()).thenReturn("test-token");
        context =
                new PeerContext(
                        storage,
                        new PeerProfileRepository(storage),
                        new LibraryRepository(storage),
                        new DownloadJobRepository(storage),
                        new PeerEventRepository(storage),
                        tracker,
                        json,
                        0,
                        0);
        var responseMapper = new TrackerResponseMapper(json);
        sessionService = new PeerSessionService(context, responseMapper);
        libraryService = new PeerLibraryService(context);
        roomService = new PeerRoomService(context, libraryService, json);
        downloadService = spy(new PeerDownloadService(context, new JobMapper()));
        doNothing().when(downloadService).dispatchQueued();

        context.peerSessionService = sessionService;
        context.peerCatalogService = new PeerCatalogService(context, responseMapper);
        context.peerLibraryService = libraryService;
        context.peerDownloadService = downloadService;
        context.peerDeletionService = new PeerDeletionService(context);

        context.user =
                json.createObjectNode()
                        .put("username", "alice")
                        .put("role", "USER")
                        .put("status", "APPROVED")
                        .put("created", 1);
        context.peerStatus = "APPROVED";
        synchronized (storage.monitor()) {
            context.profile.update("alice", "Laptop", "127.0.0.1");
            context.profile.updatePeerId("peer-alice");
            storage.saveCheckpoint();
        }
    }

    @AfterEach
    void close() throws Exception {
        context.uploadBandwidth.close();
        context.tcpClient.close();
        context.coordinators.shutdownNow();
        context.pulse.shutdownNow();
        context.telemetry.shutdownNow();
        context.labWorker.shutdownNow();
        storage.close();
    }

    @Test
    void directRoomUploadAdvertisesWithRoomIdImmediatelyAndNeverExposesNullRoom() throws Exception {
        List<Object> advertisedRooms = new ArrayList<>();
        when(tracker.call(eq("POST"), eq("/api/files"), any()))
                .thenAnswer(
                        invocation -> {
                            Map<?, ?> body = invocation.getArgument(2);
                            advertisedRooms.add(body.get("roomId"));
                            return json.readTree("{\"status\":\"PENDING\"}");
                        });

        var upload =
                new MockMultipartFile(
                        "file",
                        "room-only.txt",
                        "text/plain",
                        "secret room payload".getBytes(StandardCharsets.UTF_8));
        var response = libraryService.upload(upload, "ltm-room");

        assertEquals(List.of("ltm-room"), advertisedRooms);
        Entry stored = context.library.findByFileId(response.manifest().id());
        assertNotNull(stored);
        assertEquals("ltm-room", stored.roomId);
        assertTrue(stored.sharing);
    }

    @Test
    void rejectedRoomUploadRollsBackLocalEntrySoHeartbeatCannotLeakItPublicly() throws Exception {
        when(tracker.call(eq("POST"), eq("/api/files"), any()))
                .thenThrow(new TrackerFailure(403, "Bạn chưa được duyệt vào phòng."));

        byte[] data = "unauthorized room upload".getBytes(StandardCharsets.UTF_8);
        String id = Manifest.hash(data);
        var upload = new MockMultipartFile("file", "blocked.txt", "text/plain", data);

        assertThrows(TrackerFailure.class, () -> libraryService.upload(upload, "ltm-room"));
        assertNull(context.library.findByFileId(id));
        assertFalse(Files.exists(storage.blob(id)));
    }

    @Test
    void sharingLibraryFileIntoRoomEnablesSharingAndScopesItToRoom() throws Exception {
        List<Object> advertisedRooms = new ArrayList<>();
        when(tracker.call(eq("POST"), eq("/api/files"), any()))
                .thenAnswer(
                        invocation -> {
                            Map<?, ?> body = invocation.getArgument(2);
                            advertisedRooms.add(body.get("roomId"));
                            return json.readTree("{\"status\":\"APPROVED\"}");
                        });

        var upload =
                new MockMultipartFile(
                        "file",
                        "public-first.txt",
                        "text/plain",
                        "initially library file".getBytes(StandardCharsets.UTF_8));
        var created = libraryService.upload(upload);
        String fileId = created.manifest().id();
        synchronized (storage.monitor()) {
            context.library.findByFileId(fileId).sharing = false;
            storage.saveCheckpoint();
        }

        roomService.share("ltm-room", fileId);

        assertEquals(Arrays.asList(null, "ltm-room"), advertisedRooms);
        Entry stored = context.library.findByFileId(fileId);
        assertEquals("ltm-room", stored.roomId);
        assertTrue(stored.sharing);
    }

    @Test
    void downloadingRoomFilePreservesRoomIdAndKickedMemberDisablesSharingOnHeartbeat()
            throws Exception {
        byte[] content = "room member download".getBytes(StandardCharsets.UTF_8);
        String fileId = Manifest.hash(content);
        Manifest manifest =
                new Manifest(fileId, "shared-in-room.bin", content.length, Manifest.CHUNK_SIZE, List.of(fileId));

        String catalogJson =
                json.writeValueAsString(
                        List.of(
                                Map.of(
                                        "manifest",
                                        manifest,
                                        "status",
                                        "APPROVED",
                                        "submittedBy",
                                        "owner",
                                        "sources",
                                        1,
                                        "holders",
                                        1,
                                        "roomId",
                                        "ltm-room")));
        when(tracker.call(eq("GET"), startsWith("/api/files?q="), isNull()))
                .thenReturn(json.readTree(catalogJson));

        downloadService.download(fileId);
        Entry downloaded = context.library.findByFileId(fileId);
        assertNotNull(downloaded);
        assertEquals("ltm-room", downloaded.roomId);

        // Simulate peer later losing room membership: heartbeat disables sharing without crashing.
        when(tracker.call(anyString(), anyString(), any()))
                .thenAnswer(
                        invocation -> {
                            String method = invocation.getArgument(0);
                            String path = invocation.getArgument(1);
                            if ("GET".equals(method) && "/api/files/deletions".equals(path))
                                return json.createArrayNode();
                            if ("GET".equals(method) && "/api/auth/me".equals(path))
                                return context.user;
                            if ("POST".equals(method) && "/api/peers/heartbeat".equals(path))
                                return json.readTree("{\"id\":\"peer-alice\",\"status\":\"APPROVED\"}");
                            if ("GET".equals(method) && "/api/files".equals(path))
                                return json.createArrayNode();
                            if ("POST".equals(method) && "/api/files".equals(path)) {
                                Map<?, ?> body = invocation.getArgument(2);
                                assertEquals("ltm-room", body.get("roomId"));
                                throw new TrackerFailure(403, "Bạn chưa được duyệt vào phòng.");
                            }
                            return json.createObjectNode();
                        });

        sessionService.heartbeat();

        assertFalse(context.library.findByFileId(fileId).sharing);
        assertEquals("Đã kết nối tracker", context.connection);
    }
}
