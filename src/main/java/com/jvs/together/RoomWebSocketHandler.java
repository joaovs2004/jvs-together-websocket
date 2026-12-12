package com.jvs.together;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

@Component
public class RoomWebSocketHandler extends TextWebSocketHandler {

    private static final Pattern YOUTUBE_ID_PATTERN = Pattern.compile("^[a-zA-Z0-9_-]{6,20}$");

    private final RoomService rooms;
    private final ObjectMapper json;
    private final Map<String, WebSocketSession> sessions = new ConcurrentHashMap<>();
    private final Map<String, String> userRooms = new ConcurrentHashMap<>();
    private final Map<String, Object> roomLocks = new ConcurrentHashMap<>();

    @Value("${youtube.api-key:}")
    private String youtubeApiKey = "";

    public RoomWebSocketHandler(RoomService rooms, ObjectMapper json) {
        this.rooms = rooms;
        this.json = json;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        sessions.put(session.getId(), session);
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        try {
            JsonNode msg = json.readTree(message.getPayload());
            String type = text(msg, "type", "");
            String userId = session.getId();
            String roomId = text(msg, "roomId", userRooms.getOrDefault(userId, ""));

            switch (type) {
                case "PING", "ping" -> handlePing(session, msg);
                case "PONG", "pong" -> {
                    // Client heartbeat acknowledgement
                }
                case "sendToRoom", "JOIN" -> join(session, roomId);
                case "setName" -> handleSetName(session, roomId, text(msg, "name", userId));
                case "REQUEST_SYNC", "requestSync" -> handleRequestSync(session, roomId);
                case "setVideo", "CHANGE_VIDEO" -> changeVideo(roomId, msg);
                case "PLAY" -> handlePlaybackEvent(
                        roomId,
                        msg,
                        optionalDouble(msg, "videoTime", "time"),
                        RoomService.PlaybackStatus.PLAYING,
                        optionalDouble(msg, "playbackRate", "rate"),
                        "PLAY"
                );
                case "PAUSE" -> handlePlaybackEvent(
                        roomId,
                        msg,
                        optionalDouble(msg, "videoTime", "time"),
                        RoomService.PlaybackStatus.PAUSED,
                        null,
                        "PAUSE"
                );
                case "SEEK", "seeked" -> handlePlaybackEvent(
                        roomId,
                        msg,
                        optionalDouble(msg, "videoTime", "time"),
                        optionalStatus(msg),
                        null,
                        "SEEK"
                );
                case "SET_PLAYBACK_RATE", "setPlaybackRate" -> handlePlaybackEvent(
                        roomId,
                        msg,
                        optionalDouble(msg, "videoTime", "time"),
                        null,
                        optionalDouble(msg, "playbackRate", "rate"),
                        "RATE_CHANGE"
                );
                case "setPlaying" -> {
                    boolean playing = msg.path("status").asBoolean(false);
                    handlePlaybackEvent(
                            roomId,
                            msg,
                            optionalDouble(msg, "videoTime", "time"),
                            playing ? RoomService.PlaybackStatus.PLAYING : RoomService.PlaybackStatus.PAUSED,
                            optionalDouble(msg, "playbackRate", "rate"),
                            playing ? "PLAY" : "PAUSE"
                    );
                }
                case "setReady" -> handleSetReady(session, roomId);
                case "rewind" -> {
                    if (!roomId.isBlank()) {
                        broadcast(roomId, Map.of(
                                "type", "rewind",
                                "seconds", msg.path("seconds").asInt(),
                                "shouldAnnounce", rooms.announceRewind(roomId)
                        ));
                    }
                }
                default -> {
                    // Ignore unknown message types safely
                }
            }
        } catch (Exception ignored) {
            // Malformed messages should never tear down the active WebSocket connection
        }
    }

    private void handlePing(WebSocketSession session, JsonNode msg) throws Exception {
        Map<String, Object> pong = new LinkedHashMap<>();
        pong.put("type", "PONG");
        if (msg.has("clientTime") && msg.path("clientTime").canConvertToLong()) {
            pong.put("clientTime", msg.path("clientTime").asLong());
        }
        pong.put("serverTime", System.currentTimeMillis());
        send(session, pong);
    }

    private void handleSetName(WebSocketSession session, String roomId, String name) throws Exception {
        if (roomId.isBlank()) {
            return;
        }
        String userId = session.getId();
        String priorRoom = userRooms.get(userId);
        if (priorRoom == null || !priorRoom.equals(roomId)) {
            join(session, roomId);
        }
        rooms.setParticipantName(roomId, userId, name);
        broadcast(roomId, Map.of("type", "connectedClients", "clients", rooms.clients(roomId)));
    }

    private void handleRequestSync(WebSocketSession session, String roomId) throws Exception {
        if (roomId.isBlank()) {
            return;
        }
        synchronized (roomLock(roomId)) {
            RoomService.Snapshot state = rooms.snapshot(roomId);
            send(session, syncStatePayload(state, true, "REQUEST_SYNC"));
        }
    }

    private void handleSetReady(WebSocketSession session, String roomId) throws Exception {
        if (roomId.isBlank()) {
            return;
        }
        synchronized (roomLock(roomId)) {
            send(session, syncStatePayload(rooms.snapshot(roomId), true, "REQUEST_SYNC"));
            if (rooms.ready(roomId)) {
                RoomService.Snapshot playingState = rooms.updateState(
                        roomId,
                        null,
                        RoomService.PlaybackStatus.PLAYING,
                        null,
                        null
                );
                broadcastSyncState(roomId, playingState, true, "PLAY");
            }
        }
    }

    private void join(WebSocketSession session, String roomId) throws Exception {
        if (roomId.isBlank()) {
            return;
        }
        String userId = session.getId();
        String oldRoom = userRooms.put(userId, roomId);
        if (oldRoom != null && !oldRoom.equals(roomId)) {
            synchronized (roomLock(oldRoom)) {
                rooms.leave(oldRoom, userId);
                var remainingClients = rooms.clients(oldRoom);
                if (!remainingClients.isEmpty()) {
                    broadcast(oldRoom, Map.of("type", "connectedClients", "clients", remainingClients));
                }
            }
        }

        synchronized (roomLock(roomId)) {
            rooms.join(roomId, new RoomService.Participant(userId));
            send(session, Map.of("type", "updateHistory", "history", rooms.history(roomId)));
            broadcast(roomId, Map.of("type", "connectedClients", "clients", rooms.clients(roomId)));

            RoomService.Snapshot state = rooms.snapshot(roomId);
            send(session, syncStatePayload(state, true, "JOIN"));
        }
    }

    private void changeVideo(String roomId, JsonNode msg) throws Exception {
        if (roomId.isBlank()) {
            return;
        }
        String url = text(msg, "url", "");
        String rawVideoId = text(msg, "videoId", "");
        String videoId = !url.isBlank() ? youtubeId(url) : validVideoId(rawVideoId);
        if (videoId == null) {
            return;
        }
        String canonicalUrl = url.isBlank() ? "https://www.youtube.com/watch?v=" + videoId : url;

        String title = videoId;
        boolean restricted = false;
        if (youtubeApiKey != null && !youtubeApiKey.isBlank()) {
            String endpoint = "https://www.googleapis.com/youtube/v3/videos?part=contentDetails,snippet&id="
                    + videoId + "&key=" + youtubeApiKey;
            var response = HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(URI.create(endpoint)).GET().build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            JsonNode item = json.readTree(response.body()).path("items").path(0);
            if (item.isMissingNode()) {
                return;
            }
            title = item.path("snippet").path("title").asText(videoId);
            restricted = !item.path("contentDetails").path("contentRating").path("ytRating").isMissingNode();
        }
        if (restricted) {
            return;
        }

        synchronized (roomLock(roomId)) {
            RoomService.Snapshot state = rooms.setVideo(roomId, new RoomService.HistoryEntry(canonicalUrl, videoId, title));
            broadcast(roomId, Map.of("type", "updateHistory", "history", rooms.history(roomId)));
            broadcastSyncState(roomId, state, true, "VIDEO_CHANGE");
        }
    }

    private void handlePlaybackEvent(
            String roomId,
            JsonNode msg,
            Double videoTime,
            RoomService.PlaybackStatus status,
            Double playbackRate,
            String reason
    ) throws Exception {
        if (roomId.isBlank()) {
            return;
        }
        Long expectedVersion = optionalVersion(msg);
        String clientVideoId = validVideoId(text(msg, "videoId", ""));

        synchronized (roomLock(roomId)) {
            if (clientVideoId != null) {
                rooms.ensureVideo(roomId, clientVideoId);
            }
            RoomService.Snapshot before = rooms.snapshot(roomId);
            RoomService.Snapshot after = rooms.updateState(roomId, videoTime, status, playbackRate, expectedVersion);
            if (after.version() > before.version()) {
                broadcastSyncState(roomId, after, true, reason);
            }
        }
    }

    @Scheduled(fixedDelayString = "${sync.interval-ms:4000}")
    public void periodicSync() {
        userRooms.values().stream().distinct().forEach(roomId -> {
            try {
                synchronized (roomLock(roomId)) {
                    RoomService.Snapshot state = rooms.snapshot(roomId);
                    if (!state.videoId().isBlank()) {
                        broadcastSyncState(roomId, state, false, "PERIODIC");
                    }
                }
            } catch (Exception ignored) {
                // Keep scheduled sync resilient across rooms
            }
        });
    }

    private void broadcastSyncState(
            String roomId,
            RoomService.Snapshot snapshot,
            boolean forceSync,
            String reason
    ) throws Exception {
        if (snapshot.videoId().isBlank()) {
            return;
        }
        broadcast(roomId, syncStatePayload(snapshot, forceSync, reason));
    }

    Map<String, Object> syncStatePayload(RoomService.Snapshot snapshot, boolean forceSync, String reason) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", "SYNC_STATE");
        payload.put("roomId", snapshot.roomId());
        payload.put("videoId", snapshot.videoId());
        payload.put("videoUrl", snapshot.videoUrl());
        payload.put("status", snapshot.status().name());
        payload.put("videoTime", snapshot.videoTime());
        payload.put("lastUpdatedAt", snapshot.lastUpdatedAt());
        payload.put("serverTime", snapshot.lastUpdatedAt());
        payload.put("playbackRate", snapshot.playbackRate());
        payload.put("version", snapshot.version());
        payload.put("forceSync", forceSync);
        payload.put("reason", reason);
        return payload;
    }

    private void broadcast(String roomId, Object payload) throws Exception {
        String data = json.writeValueAsString(payload);
        for (var entry : userRooms.entrySet()) {
            if (entry.getValue().equals(roomId)) {
                WebSocketSession target = sessions.get(entry.getKey());
                if (target != null && target.isOpen()) {
                    synchronized (target) {
                        if (target.isOpen()) {
                            target.sendMessage(new TextMessage(data));
                        }
                    }
                }
            }
        }
    }

    private void send(WebSocketSession session, Object payload) throws Exception {
        String data = json.writeValueAsString(payload);
        synchronized (session) {
            if (session.isOpen()) {
                session.sendMessage(new TextMessage(data));
            }
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) throws Exception {
        String userId = session.getId();
        sessions.remove(userId);
        String roomId = userRooms.remove(userId);
        if (roomId != null) {
            synchronized (roomLock(roomId)) {
                rooms.leave(roomId, userId);
                if (!rooms.clients(roomId).isEmpty()) {
                    broadcast(roomId, Map.of("type", "connectedClients", "clients", rooms.clients(roomId)));
                }
            }
        } else {
            rooms.leave(userId);
        }
    }

    private Object roomLock(String roomId) {
        return roomLocks.computeIfAbsent(roomId, ignored -> new Object());
    }

    private static String text(JsonNode node, String key, String fallback) {
        JsonNode child = node.path(key);
        return child.isMissingNode() || child.isNull() ? fallback : child.asText(fallback);
    }

    private static Double optionalDouble(JsonNode node, String primaryKey, String fallbackKey) {
        if (node.has(primaryKey) && node.path(primaryKey).isNumber()) {
            return node.path(primaryKey).asDouble();
        }
        if (fallbackKey != null && node.has(fallbackKey) && node.path(fallbackKey).isNumber()) {
            return node.path(fallbackKey).asDouble();
        }
        return null;
    }

    private static RoomService.PlaybackStatus optionalStatus(JsonNode node) {
        if (!node.has("status")) {
            return null;
        }
        JsonNode statusNode = node.path("status");
        if (statusNode.isBoolean()) {
            return statusNode.asBoolean() ? RoomService.PlaybackStatus.PLAYING : RoomService.PlaybackStatus.PAUSED;
        }
        String raw = statusNode.asText("");
        if ("PLAYING".equalsIgnoreCase(raw)) {
            return RoomService.PlaybackStatus.PLAYING;
        }
        if ("PAUSED".equalsIgnoreCase(raw)) {
            return RoomService.PlaybackStatus.PAUSED;
        }
        return null;
    }

    private static Long optionalVersion(JsonNode node) {
        return node.has("version") && node.path("version").canConvertToLong()
                ? node.path("version").asLong()
                : null;
    }

    static String validVideoId(String candidate) {
        if (candidate == null || candidate.isBlank()) {
            return null;
        }
        String trimmed = candidate.trim();
        return YOUTUBE_ID_PATTERN.matcher(trimmed).matches() ? trimmed : null;
    }

    static String youtubeId(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            URI uri = URI.create(value.trim());
            String host = uri.getHost();
            if (host == null) {
                return null;
            }
            if (host.equals("youtu.be")) {
                String id = uri.getPath().replaceFirst("^/", "").split("/")[0];
                return id.isBlank() ? null : id;
            }
            if (!host.equals("youtube.com") && !host.equals("www.youtube.com") && !host.equals("m.youtube.com")) {
                return null;
            }
            String path = Optional.ofNullable(uri.getPath()).orElse("");
            for (String prefix : new String[]{"/shorts/", "/embed/", "/live/"}) {
                if (path.startsWith(prefix)) {
                    String id = path.substring(prefix.length()).split("/")[0];
                    return id.isBlank() ? null : id;
                }
            }
            for (String pair : Optional.ofNullable(uri.getQuery()).orElse("").split("&")) {
                String[] kv = pair.split("=", 2);
                if (kv[0].equals("v") && kv.length > 1 && !kv[1].isBlank()) {
                    return kv[1];
                }
            }
        } catch (Exception ignored) {
            return null;
        }
        return null;
    }
}
