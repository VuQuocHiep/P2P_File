package vn.edu.p2p.client.service;

import vn.edu.p2p.common.protocol.ChunkRequest;
import vn.edu.p2p.client.util.AtomicFiles;
import com.fasterxml.jackson.databind.*;
import org.springframework.web.multipart.MultipartFile;
import vn.edu.p2p.common.model.Manifest;
import vn.edu.p2p.client.model.*;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import org.springframework.stereotype.Service;
import vn.edu.p2p.client.dto.response.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

@Service
public class PeerLibraryService {
    private final PeerContext context;

    public PeerLibraryService(PeerContext context) {
        this.context = context;
    }

    void advertise(String fileId) throws Exception {
        Map<String, Object> body = new HashMap<>();
        synchronized (context.storage.monitor()) {
            Entry entry = context.library.findByFileId(fileId);
            if (entry == null || !entry.sharing) return;
            body.put("peerId", context.profile.getPeerId());
            body.put("manifest", entry.manifest);
            body.put("chunks", new ArrayList<>(entry.chunks));
            body.put("scanConsent", entry.complete);
            if (entry.roomId != null && !entry.roomId.isBlank()) body.put("roomId", entry.roomId);
        }
        JsonNode result;
        try {
            result = context.tracker.call("POST", "/api/files", body);
        } catch (vn.edu.p2p.client.exception.TrackerFailure failure) {
            if (failure.status == 410) context.peerDeletionService.apply(List.of(fileId));
            throw failure;
        }
        synchronized (context.storage.monitor()) {
            Entry e = context.library.findByFileId(fileId);
            if (e != null) {
                e.catalogStatus = result.path("status").asText();
                context.storage.saveCheckpoint();
            }
        }
    }

    public UploadResponse upload(MultipartFile upload) throws Exception {
        return upload(upload, null);
    }

    public UploadResponse upload(MultipartFile upload, String roomId) throws Exception {
        context.peerSessionService.ready();
        if (upload.isEmpty()) throw new IllegalArgumentException("Hãy chọn file có dữ liệu.");
        String targetRoom = roomId == null || roomId.isBlank() ? null : roomId.trim();
        if (targetRoom != null && !targetRoom.matches("[a-zA-Z0-9][a-zA-Z0-9_-]{2,23}"))
            throw new IllegalArgumentException("Mã phòng không hợp lệ.");
        String name =
                Optional.ofNullable(upload.getOriginalFilename())
                        .orElse("file.bin")
                        .replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1);
        Path temporary = Files.createTempFile(context.storage.root(), "upload-", ".tmp");
        try {
            upload.transferTo(temporary);
            Manifest manifest = Manifest.create(temporary, name);
            boolean existed;
            String oldRoomId;
            boolean oldSharing;
            boolean oldComplete;
            Set<Integer> oldChunks;
            synchronized (context.storage.monitor()) {
                if (context.storage.isDeleted(manifest.id()))
                    throw new IllegalArgumentException("File đã được quản trị viên xóa toàn mạng.");
                Entry previous = context.library.findByFileId(manifest.id());
                existed = previous != null;
                if (previous != null
                        && previous.roomId != null
                        && !Objects.equals(previous.roomId, targetRoom))
                    throw new IllegalArgumentException(
                            "File đã thuộc phòng " + previous.roomId + ".");
                if (previous == null) {
                    previous = new Entry();
                    previous.manifest = manifest;
                    oldRoomId = null;
                    oldSharing = false;
                    oldComplete = false;
                    oldChunks = Set.of();
                } else {
                    oldRoomId = previous.roomId;
                    oldSharing = previous.sharing;
                    oldComplete = previous.complete;
                    oldChunks = new TreeSet<>(previous.chunks);
                }
                if (context.jobs.findAll().stream()
                        .anyMatch(
                                j ->
                                        j.fileId.equals(manifest.id())
                                                && context.running.contains(j.id)))
                    throw new IllegalArgumentException(
                            "File đang tải. Hãy tạm dừng trước khi thêm file này.");
                AtomicFiles.move(temporary, context.storage.blob(manifest.id()));
                previous.complete = true;
                previous.sharing = true;
                if (targetRoom != null || !existed) previous.roomId = targetRoom;
                previous.chunks.clear();
                for (int i = 0; i < manifest.hashes().size(); i++) previous.chunks.add(i);
                context.library.save(manifest.id(), previous);
                context.events.append(
                        targetRoom == null
                                ? "Chia sẻ " + manifest.name()
                                : "Chia sẻ " + manifest.name() + " vào phòng " + targetRoom);
                context.storage.saveCheckpoint();
            }
            try {
                advertise(manifest.id());
            } catch (Exception | Error failure) {
                if (targetRoom != null) {
                    synchronized (context.storage.monitor()) {
                        if (!existed) {
                            context.library.deleteByFileId(manifest.id());
                            try {
                                context.storage.deleteManagedFile(manifest.id());
                            } catch (IOException ignored) {
                            }
                        } else {
                            Entry entry = context.library.findByFileId(manifest.id());
                            if (entry != null) {
                                entry.roomId = oldRoomId;
                                entry.sharing = oldSharing;
                                entry.complete = oldComplete;
                                entry.chunks = new TreeSet<>(oldChunks);
                            }
                        }
                        context.storage.saveCheckpoint();
                    }
                }
                throw failure;
            }
            String scopePrefix =
                    targetRoom == null ? "Đã chia sẻ." : "Đã chia sẻ vào phòng " + targetRoom + ".";
            String message = manifest.size() <= 32L * 1024 * 1024
                    ? scopePrefix + " Tracker sẽ tự quét VirusTotal và tự duyệt nếu không có cảnh báo."
                    : scopePrefix + " File vượt 32 MiB nên tracker chỉ tra cứu báo cáo VirusTotal theo SHA-256.";
            return new UploadResponse(message, manifest);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    public void sharing(String fileId, boolean enabled) throws Exception {
        context.peerSessionService.validId(fileId);
        context.peerSessionService.ready();
        String peerId;
        synchronized (context.storage.monitor()) {
            Entry entry = context.library.findByFileId(fileId);
            if (entry == null) throw new IllegalArgumentException("File không tồn tại.");
            entry.sharing = enabled;
            peerId = context.profile.getPeerId();
            context.storage.saveCheckpoint();
        }
        if (enabled) advertise(fileId);
        else context.tracker.call("DELETE", "/api/files/" + fileId + "/holders/" + peerId, null);
    }

    byte[] readChunk(ChunkRequest request) throws Exception {
        context.peerSessionService.validId(request.fileId());
        String peerId;
        synchronized (context.storage.monitor()) {
            peerId = context.profile.getPeerId();
        }
        context.tracker.call(
                "POST",
                "/api/tickets/authorize",
                Map.of("ticket", request.ticket(), "peerId", peerId, "fileId", request.fileId()));
        synchronized (context.storage.monitor()) {
            Entry entry = context.library.findByFileId(request.fileId());
            if (entry == null || !entry.sharing || !entry.chunks.contains(request.chunk()))
                throw new IOException("Peer không chia sẻ chunk này.");
            int length = entry.manifest.length(request.chunk());
            byte[] bytes;
            if (entry.complete) {
                bytes = new byte[length];
                try (var file =
                        new RandomAccessFile(
                                context.storage.blob(request.fileId()).toFile(), "r")) {
                    file.seek((long) request.chunk() * entry.manifest.chunkSize());
                    file.readFully(bytes);
                }
            } else
                bytes =
                        Files.readAllBytes(
                                context.storage.chunk(request.fileId(), request.chunk()));
            if (bytes.length != length
                    || !Manifest.hash(bytes).equals(entry.manifest.hashes().get(request.chunk())))
                throw new IOException("Chunk nguồn bị hỏng.");
            return bytes;
        }
    }

    public LocalFile localFile(String id) {
        context.peerSessionService.validId(id);
        synchronized (context.storage.monitor()) {
            Entry entry = context.library.findByFileId(id);
            if (entry == null || !entry.complete)
                throw new IllegalArgumentException("File chưa hoàn tất.");
            return new LocalFile(context.storage.blob(id), entry.manifest.name());
        }
    }
}
