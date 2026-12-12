package com.jvs.together;

import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * In-memory, authoritative room state manager.
 * All mutations to a room are linearized per room instance.
 */
@Service
public class RoomService {

    public enum PlaybackStatus {
        PLAYING,
        PAUSED
    }

    public record HistoryEntry(String url, String videoId, String title) {}

    public record Snapshot(
            String roomId,
            String videoId,
            String videoUrl,
            PlaybackStatus status,
            double videoTime,
            double playbackRate,
            long lastUpdatedAt,
            long version
    ) {
        public boolean playing() {
            return status == PlaybackStatus.PLAYING;
        }

        public double position() {
            return videoTime;
        }

        public long updatedAt() {
            return lastUpdatedAt;
        }
    }

    public static final class Participant {
        public final String id;
        public String name;

        public Participant(String id) {
            this.id = id;
            this.name = id;
        }
    }

    public static final class Room {
        final String id;
        final Map<String, Participant> participants = new LinkedHashMap<>();
        final List<HistoryEntry> history = new ArrayList<>();
        final Clock clock;

        String videoId = "";
        String videoUrl = "";
        PlaybackStatus status = PlaybackStatus.PAUSED;
        double videoTime = 0.0;
        double playbackRate = 1.0;
        long lastUpdatedAt;
        long version = 0L;
        int readyCount = 0;
        boolean rewindAnnounced = false;

        Room(String id, Clock clock) {
            this.id = id;
            this.clock = clock;
            this.lastUpdatedAt = clock.millis();
        }

        synchronized Snapshot snapshot() {
            long now = clock.millis();
            double currentVideoTime = computeCurrentTime(now);
            return new Snapshot(
                    id,
                    videoId,
                    videoUrl,
                    status,
                    currentVideoTime,
                    playbackRate,
                    now,
                    version
            );
        }

        synchronized Snapshot update(Double newVideoTime, PlaybackStatus newStatus, Double newRate) {
            long now = clock.millis();
            double currentVideoTime = computeCurrentTime(now);

            this.videoTime = (newVideoTime == null || !Double.isFinite(newVideoTime))
                    ? currentVideoTime
                    : Math.max(0.0, newVideoTime);
            if (newStatus != null) {
                this.status = newStatus;
            }
            if (newRate != null && Double.isFinite(newRate)) {
                this.playbackRate = Math.max(0.25, Math.min(4.0, newRate));
            }
            this.lastUpdatedAt = now;
            this.version++;
            return snapshot();
        }

        synchronized void reset() {
            this.history.clear();
            this.videoId = "";
            this.videoUrl = "";
            this.status = PlaybackStatus.PAUSED;
            this.videoTime = 0.0;
            this.playbackRate = 1.0;
            this.lastUpdatedAt = clock.millis();
            this.version = 0L;
            this.readyCount = 0;
            this.rewindAnnounced = false;
        }

        private double computeCurrentTime(long now) {
            if (status != PlaybackStatus.PLAYING) {
                return videoTime;
            }
            double elapsedSeconds = Math.max(0L, now - lastUpdatedAt) / 1000.0;
            return videoTime + elapsedSeconds * playbackRate;
        }
    }

    private final Map<String, Room> rooms = new ConcurrentHashMap<>();
    private final Clock clock;

    @Autowired
    public RoomService() {
        this(Clock.systemUTC());
    }

    public RoomService(Clock clock) {
        this.clock = clock;
    }

    public Room room(String id) {
        return rooms.computeIfAbsent(id, roomId -> new Room(roomId, clock));
    }

    public void join(String roomId, Participant participant) {
        rooms.compute(roomId, (id, existing) -> {
            Room target = existing != null ? existing : new Room(id, clock);
            synchronized (target) {
                target.participants.putIfAbsent(participant.id, participant);
            }
            return target;
        });
    }

    public void setParticipantName(String roomId, String userId, String name) {
        Room target = rooms.get(roomId);
        if (target == null) {
            return;
        }
        synchronized (target) {
            Participant participant = target.participants.get(userId);
            if (participant != null) {
                participant.name = name;
            }
        }
    }

    public String leave(String userId) {
        for (String roomId : List.copyOf(rooms.keySet())) {
            boolean[] removed = {false};
            rooms.computeIfPresent(roomId, (id, target) -> {
                synchronized (target) {
                    if (target.participants.remove(userId) != null) {
                        removed[0] = true;
                        if (target.participants.isEmpty()) {
                            target.reset();
                            return null;
                        }
                    }
                }
                return target;
            });
            if (removed[0]) {
                return roomId;
            }
        }
        return null;
    }

    public void leave(String roomId, String userId) {
        rooms.computeIfPresent(roomId, (id, target) -> {
            synchronized (target) {
                if (target.participants.remove(userId) != null && target.participants.isEmpty()) {
                    target.reset();
                    return null;
                }
            }
            return target;
        });
    }

    public List<String> clients(String roomId) {
        Room target = rooms.get(roomId);
        if (target == null) {
            return List.of();
        }
        synchronized (target) {
            return target.participants.values().stream().map(p -> p.name).toList();
        }
    }

    public List<HistoryEntry> history(String roomId) {
        Room target = rooms.get(roomId);
        if (target == null) {
            return List.of();
        }
        synchronized (target) {
            return List.copyOf(target.history);
        }
    }

    public Snapshot snapshot(String roomId) {
        Room target = rooms.get(roomId);
        if (target == null) {
            return new Snapshot(roomId, "", "", PlaybackStatus.PAUSED, 0.0, 1.0, clock.millis(), 0L);
        }
        return target.snapshot();
    }

    public Snapshot update(String roomId, Double position, Boolean playing, Double rate) {
        PlaybackStatus nextStatus = playing == null ? null : (playing ? PlaybackStatus.PLAYING : PlaybackStatus.PAUSED);
        return room(roomId).update(position, nextStatus, rate);
    }

    public Snapshot update(String roomId, Double position, Boolean playing, Double rate, Long expectedVersion) {
        PlaybackStatus nextStatus = playing == null ? null : (playing ? PlaybackStatus.PLAYING : PlaybackStatus.PAUSED);
        return updateState(roomId, position, nextStatus, rate, expectedVersion);
    }

    public Snapshot updateState(
            String roomId,
            Double videoTime,
            PlaybackStatus status,
            Double playbackRate,
            Long expectedVersion
    ) {
        Room target = room(roomId);
        synchronized (target) {
            if (expectedVersion != null && expectedVersion != target.version) {
                return target.snapshot();
            }
            return target.update(videoTime, status, playbackRate);
        }
    }

    /**
     * Initializes the room's videoId if the room does not have one yet (e.g., when a user starts
     * playing the client's default video before explicitly adding a URL).
     */
    public void ensureVideo(String roomId, String videoId) {
        if (videoId == null || videoId.isBlank()) {
            return;
        }
        Room target = room(roomId);
        synchronized (target) {
            if (target.videoId.isBlank()) {
                target.videoId = videoId;
                target.videoUrl = "https://www.youtube.com/watch?v=" + videoId;
            }
        }
    }

    public Snapshot setVideo(String roomId, HistoryEntry entry) {
        Room target = room(roomId);
        synchronized (target) {
            target.videoId = entry.videoId();
            target.videoUrl = entry.url();
            target.videoTime = 0.0;
            target.status = PlaybackStatus.PAUSED;
            target.playbackRate = 1.0;
            target.lastUpdatedAt = clock.millis();
            target.version++;
            target.readyCount = 0;
            if (target.history.stream().noneMatch(h -> h.videoId().equals(entry.videoId()))) {
                target.history.add(entry);
            }
            return target.snapshot();
        }
    }

    public boolean ready(String roomId) {
        Room target = room(roomId);
        synchronized (target) {
            target.readyCount++;
            if (!target.participants.isEmpty() && target.readyCount >= target.participants.size()) {
                target.readyCount = 0;
                return true;
            }
            return false;
        }
    }

    public boolean announceRewind(String roomId) {
        Room target = room(roomId);
        synchronized (target) {
            boolean first = !target.rewindAnnounced;
            target.rewindAnnounced = true;
            return first;
        }
    }
}
