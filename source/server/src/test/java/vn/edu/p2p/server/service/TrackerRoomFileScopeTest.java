package vn.edu.p2p.server.service;

import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.web.server.ResponseStatusException;
import vn.edu.p2p.common.model.Manifest;
import vn.edu.p2p.server.dto.request.*;
import vn.edu.p2p.server.entity.*;
import vn.edu.p2p.server.mapper.FileMapper;
import vn.edu.p2p.server.mapper.PeerMapper;
import vn.edu.p2p.server.migration.LegacyRegistryMigration;
import vn.edu.p2p.server.model.Session;
import vn.edu.p2p.server.repository.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TrackerRoomFileScopeTest {
    final Map<String, AccountEntity> accounts = new LinkedHashMap<>();
    final Map<String, PeerEntity> peers = new LinkedHashMap<>();
    final Map<String, FileEntity> files = new LinkedHashMap<>();
    final Map<String, RoomEntity> rooms = new LinkedHashMap<>();
    final Map<String, RoomMemberEntity> members = new LinkedHashMap<>();
    final Set<String> deletions = new LinkedHashSet<>();

    TrackerContext context;
    TrackerRoomService roomService;
    TrackerFileService fileService;
    TrackerTicketService ticketService;

    @BeforeEach
    void setup() throws Exception {
        AccountRepository accountRepo = mock(AccountRepository.class);
        when(accountRepo.findByUsername(anyString()))
                .thenAnswer(i -> Optional.ofNullable(accounts.get(i.getArgument(0))));
        when(accountRepo.findAllByOrderByPositionAsc())
                .thenAnswer(i -> new ArrayList<>(accounts.values()));
        when(accountRepo.save(any()))
                .thenAnswer(
                        i -> {
                            AccountEntity a = i.getArgument(0);
                            accounts.put(a.username, a);
                            return a;
                        });

        PeerRepository peerRepo = mock(PeerRepository.class);
        when(peerRepo.findPeerById(anyString()))
                .thenAnswer(i -> Optional.ofNullable(peers.get(i.getArgument(0))));
        when(peerRepo.findAllByOrderByPositionAsc())
                .thenAnswer(i -> new ArrayList<>(peers.values()));
        when(peerRepo.save(any()))
                .thenAnswer(
                        i -> {
                            PeerEntity p = i.getArgument(0);
                            peers.put(p.id, p);
                            return p;
                        });

        FileRepository fileRepo = mock(FileRepository.class);
        when(fileRepo.findFileById(anyString()))
                .thenAnswer(i -> Optional.ofNullable(files.get(i.getArgument(0))));
        when(fileRepo.findAllByOrderByPositionAsc())
                .thenAnswer(i -> new ArrayList<>(files.values()));
        when(fileRepo.findByRoomIdOrderByPositionAsc(anyString()))
                .thenAnswer(
                        i -> {
                            String roomId = i.getArgument(0);
                            return files.values().stream()
                                    .filter(f -> roomId.equals(f.roomId))
                                    .toList();
                        });
        when(fileRepo.save(any()))
                .thenAnswer(
                        i -> {
                            FileEntity f = i.getArgument(0);
                            files.put(f.id, f);
                            return f;
                        });
        doAnswer(
                        i -> {
                            FileEntity f = i.getArgument(0);
                            files.remove(f.id);
                            return null;
                        })
                .when(fileRepo)
                .delete(any());

        RoomRepository roomRepo = mock(RoomRepository.class);
        when(roomRepo.findRoomById(anyString()))
                .thenAnswer(i -> Optional.ofNullable(rooms.get(i.getArgument(0))));
        when(roomRepo.findAllByOrderByPositionAsc())
                .thenAnswer(i -> new ArrayList<>(rooms.values()));
        when(roomRepo.save(any()))
                .thenAnswer(
                        i -> {
                            RoomEntity r = i.getArgument(0);
                            rooms.put(r.id, r);
                            return r;
                        });

        RoomMemberRepository memberRepo = mock(RoomMemberRepository.class);
        when(memberRepo.findByRoomIdAndUsername(anyString(), anyString()))
                .thenAnswer(
                        i ->
                                Optional.ofNullable(
                                        members.get(i.getArgument(0) + ":" + i.getArgument(1))));
        when(memberRepo.findByRoomIdAndStatusOrderByRequestedAtAsc(anyString(), anyString()))
                .thenAnswer(
                        i -> {
                            String rId = i.getArgument(0), st = i.getArgument(1);
                            return members.values().stream()
                                    .filter(m -> rId.equals(m.roomId) && st.equals(m.status))
                                    .toList();
                        });
        when(memberRepo.save(any()))
                .thenAnswer(
                        i -> {
                            RoomMemberEntity m = i.getArgument(0);
                            members.put(m.id, m);
                            return m;
                        });

        FileDeletionRepository deletionRepo = mock(FileDeletionRepository.class);
        when(deletionRepo.existsById(anyString()))
                .thenAnswer(i -> deletions.contains(i.getArgument(0)));

        TransferRepository transferRepo = mock(TransferRepository.class);
        AuditRepository auditRepo = mock(AuditRepository.class);
        LegacyRegistryMigration migration = mock(LegacyRegistryMigration.class);
        PlatformTransactionManager tx = mock(PlatformTransactionManager.class);
        when(tx.getTransaction(any())).thenReturn(new SimpleTransactionStatus());

        context =
                new TrackerContext(
                        accountRepo,
                        peerRepo,
                        fileRepo,
                        transferRepo,
                        auditRepo,
                        deletionRepo,
                        roomRepo,
                        memberRepo,
                        migration,
                        tx,
                        "admin",
                        "test-admin-secret-2026");
        TrackerAccess access = new TrackerAccess(context);
        FileMapper fileMapper = new FileMapper();
        PeerMapper peerMapper = new PeerMapper();
        TrackerScanJobService scanJobs = mock(TrackerScanJobService.class);
        roomService = new TrackerRoomService(context, access, fileMapper);
        fileService =
                new TrackerFileService(
                        context, access, fileMapper, peerMapper, roomService, scanJobs);
        ticketService = new TrackerTicketService(context, access, roomService);
    }

    String createApprovedUser(String username) {
        var account = new AccountEntity(username, "hash", "USER", "APPROVED");
        accounts.put(username, account);
        String token = "tok-" + username;
        context.sessions.put(token, new Session(username, System.currentTimeMillis() + 3600_000));
        return token;
    }

    String createApprovedPeer(String username, String peerId, int port) {
        var peer = new PeerEntity();
        peer.id = peerId;
        peer.owner = username;
        peer.name = username + "-device";
        peer.host = "127.0.0.1";
        peer.port = port;
        peer.status = "APPROVED";
        peer.lastSeen = System.currentTimeMillis();
        peers.put(peerId, peer);
        return peerId;
    }

    Manifest manifest(String name) {
        byte[] bytes = (name + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
        String id = Manifest.hash(bytes);
        return new Manifest(id, name, bytes.length, Manifest.CHUNK_SIZE, List.of(id));
    }

    @Test
    void outsidersNeverSeeRoomFilesAfterDirectShareOrMoveFromLibrary() {
        String a = createApprovedUser("alice");
        String b = createApprovedUser("bob");
        String c = createApprovedUser("carol");
        String alicePeer = createApprovedPeer("alice", "p-alice", 9101);
        String bobPeer = createApprovedPeer("bob", "p-bob", 9102);
        String carolPeer = createApprovedPeer("carol", "p-carol", 9103);

        roomService.create(a, new RoomCreate("Phòng mật", "room-sec", null));
        roomService.join(b, "room-sec", null);
        roomService.decide(a, "room-sec", "bob", new RoomDecision("APPROVED"));

        // 1. Direct room upload: outsider Carol never sees it in files(), sources(), or ticket()
        Manifest directRoom = manifest("direct-room.pdf");
        fileService.advertise(
                a, new Advertisement(alicePeer, directRoom, List.of(0), false, "room-sec"));
        files.get(directRoom.id()).status = "APPROVED";

        assertTrue(fileService.files(c, "").isEmpty());
        assertEquals(1, fileService.files(b, "").size());
        assertThrows(ResponseStatusException.class, () -> fileService.sources(c, directRoom.id()));
        assertThrows(
                ResponseStatusException.class,
                () -> ticketService.ticket(c, new TicketRequest(directRoom.id(), alicePeer)));

        // 2. Uploaded to library first (public), then moved into room: disappears from Carol & revokes Carol's ticket
        Manifest moved = manifest("library-then-room.pdf");
        fileService.advertise(a, new Advertisement(alicePeer, moved, List.of(0)));
        files.get(moved.id()).status = "APPROVED";
        assertEquals(1, fileService.files(c, "library-then-room").size());
        String carolTicket =
                ticketService.ticket(c, new TicketRequest(moved.id(), alicePeer)).ticket();

        var updated =
                fileService.advertise(
                        a, new Advertisement(alicePeer, moved, List.of(0), false, "room-sec"));
        assertEquals("room-sec", updated.roomId());
        assertTrue(fileService.files(c, "").isEmpty());
        assertThrows(
                ResponseStatusException.class,
                () -> ticketService.authorize(a, new CheckTicket(carolTicket, alicePeer, moved.id())));

        // 3. Member Bob seeds room file, then gets kicked -> removed from holders & tickets, loses catalog visibility
        fileService.advertise(
                b, new Advertisement(bobPeer, moved, List.of(0), false, "room-sec"));
        assertEquals(2, fileService.sources(a, moved.id()).size());
        String bobTicket =
                ticketService.ticket(b, new TicketRequest(moved.id(), alicePeer)).ticket();

        roomService.removeMember(a, "room-sec", "bob");
        assertTrue(fileService.files(b, "").isEmpty());
        assertEquals(1, fileService.sources(a, moved.id()).size());
        assertThrows(
                ResponseStatusException.class,
                () -> ticketService.authorize(a, new CheckTicket(bobTicket, alicePeer, moved.id())));

        // 4. Public file already held by an outsider cannot be hijacked into a room
        Manifest sharedPublic = manifest("public-held-by-outsider.txt");
        fileService.advertise(a, new Advertisement(alicePeer, sharedPublic, List.of(0)));
        fileService.advertise(c, new Advertisement(carolPeer, sharedPublic, List.of(0)));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        fileService.advertise(
                                a,
                                new Advertisement(
                                        alicePeer, sharedPublic, List.of(0), false, "room-sec")));
    }
}
