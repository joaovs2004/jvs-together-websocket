package com.jvs.together;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

class RoomWebSocketHandlerTest {

    private final ObjectMapper mapper = new ObjectMapper();

    private static final class MutableClock extends Clock {
        private final AtomicLong millis;

        MutableClock(long initialMillis) {
            this.millis = new AtomicLong(initialMillis);
        }

        void advanceMillis(long delta) {
            millis.addAndGet(delta);
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis.get());
        }

        @Override
        public long millis() {
            return millis.get();
        }
    }

    private WebSocketSession mockSession(String id, List<JsonNode> sentMessages) throws Exception {
        WebSocketSession session = Mockito.mock(WebSocketSession.class);
        when(session.getId()).thenReturn(id);
        when(session.isOpen()).thenReturn(true);
        doAnswer(invocation -> {
            TextMessage msg = invocation.getArgument(0);
            sentMessages.add(mapper.readTree(msg.getPayload()));
            return null;
        }).when(session).sendMessage(any(TextMessage.class));
        return session;
    }

    @Test
    void lateJoinReceivesAuthoritativeSyncStateWithElapsedTime() throws Exception {
        MutableClock clock = new MutableClock(1_000_000L);
        RoomService service = new RoomService(clock);
        RoomWebSocketHandler handler = new RoomWebSocketHandler(service, mapper);

        List<JsonNode> aliceMsgs = new ArrayList<>();
        List<JsonNode> bobMsgs = new ArrayList<>();
        WebSocketSession alice = mockSession("alice", aliceMsgs);
        WebSocketSession bob = mockSession("bob", bobMsgs);

        handler.afterConnectionEstablished(alice);
        handler.handleTextMessage(alice, new TextMessage("{\"type\":\"sendToRoom\",\"roomId\":\"sala1\"}"));
        handler.handleTextMessage(alice, new TextMessage("{\"type\":\"setVideo\",\"roomId\":\"sala1\",\"url\":\"https://youtu.be/dQw4w9WgXcQ\"}"));
        handler.handleTextMessage(alice, new TextMessage("{\"type\":\"PLAY\",\"roomId\":\"sala1\",\"videoTime\":10.0,\"playbackRate\":1.5}"));

        // 4 seconds pass while playing at 1.5x => expected time is 10.0 + 4.0 * 1.5 = 16.0
        clock.advanceMillis(4_000L);

        handler.afterConnectionEstablished(bob);
        handler.handleTextMessage(bob, new TextMessage("{\"type\":\"sendToRoom\",\"roomId\":\"sala1\"}"));

        JsonNode bobSync = bobMsgs.stream()
                .filter(n -> "SYNC_STATE".equals(n.path("type").asText()))
                .reduce((first, second) -> second)
                .orElseThrow();

        assertEquals("dQw4w9WgXcQ", bobSync.path("videoId").asText());
        assertEquals("PLAYING", bobSync.path("status").asText());
        assertEquals(16.0, bobSync.path("videoTime").asDouble(), 0.001);
        assertEquals(1.5, bobSync.path("playbackRate").asDouble(), 0.001);
        assertEquals(1_004_000L, bobSync.path("lastUpdatedAt").asLong());
        assertTrue(bobSync.path("forceSync").asBoolean());
        assertEquals("JOIN", bobSync.path("reason").asText());
    }

    @Test
    void pauseSeekAndPeriodicSyncBroadcastAuthoritativeState() throws Exception {
        MutableClock clock = new MutableClock(2_000_000L);
        RoomService service = new RoomService(clock);
        RoomWebSocketHandler handler = new RoomWebSocketHandler(service, mapper);

        List<JsonNode> msgs = new ArrayList<>();
        WebSocketSession session = mockSession("u1", msgs);
        handler.afterConnectionEstablished(session);
        handler.handleTextMessage(session, new TextMessage("{\"type\":\"sendToRoom\",\"roomId\":\"r1\"}"));
        handler.handleTextMessage(session, new TextMessage("{\"type\":\"setVideo\",\"roomId\":\"r1\",\"url\":\"https://www.youtube.com/watch?v=LXb3EKWsInQ\"}"));
        handler.handleTextMessage(session, new TextMessage("{\"type\":\"PLAY\",\"roomId\":\"r1\",\"videoTime\":30.0}"));

        clock.advanceMillis(5_000L);
        msgs.clear();
        handler.periodicSync();

        assertEquals(1, msgs.size());
        JsonNode periodic = msgs.get(0);
        assertEquals("SYNC_STATE", periodic.path("type").asText());
        assertEquals("PERIODIC", periodic.path("reason").asText());
        assertFalse(periodic.path("forceSync").asBoolean());
        assertEquals(35.0, periodic.path("videoTime").asDouble(), 0.001);

        msgs.clear();
        handler.handleTextMessage(session, new TextMessage("{\"type\":\"PAUSE\",\"roomId\":\"r1\",\"videoTime\":36.5}"));
        JsonNode paused = msgs.get(0);
        assertEquals("PAUSED", paused.path("status").asText());
        assertEquals(36.5, paused.path("videoTime").asDouble(), 0.001);
        assertTrue(paused.path("forceSync").asBoolean());

        clock.advanceMillis(10_000L);
        msgs.clear();
        handler.handleTextMessage(session, new TextMessage("{\"type\":\"REQUEST_SYNC\",\"roomId\":\"r1\"}"));
        JsonNode requested = msgs.get(0);
        assertEquals("PAUSED", requested.path("status").asText());
        assertEquals(36.5, requested.path("videoTime").asDouble(), 0.001);
        assertEquals("REQUEST_SYNC", requested.path("reason").asText());

        msgs.clear();
        handler.handleTextMessage(session, new TextMessage("{\"type\":\"SEEK\",\"roomId\":\"r1\",\"videoTime\":120.25}"));
        JsonNode seeked = msgs.get(0);
        assertEquals("SEEK", seeked.path("reason").asText());
        assertEquals(120.25, seeked.path("videoTime").asDouble(), 0.001);
        assertTrue(seeked.path("forceSync").asBoolean());
    }

    @Test
    void pingReturnsPongWithClientAndServerTimestamps() throws Exception {
        RoomService service = new RoomService();
        RoomWebSocketHandler handler = new RoomWebSocketHandler(service, mapper);

        List<JsonNode> msgs = new ArrayList<>();
        WebSocketSession session = mockSession("u1", msgs);
        handler.afterConnectionEstablished(session);
        handler.handleTextMessage(session, new TextMessage("{\"type\":\"PING\",\"clientTime\":123456}"));

        assertEquals(1, msgs.size());
        assertEquals("PONG", msgs.get(0).path("type").asText());
        assertEquals(123456L, msgs.get(0).path("clientTime").asLong());
        assertTrue(msgs.get(0).path("serverTime").asLong() > 0);
    }

    @Test
    void playEventInitializesDefaultVideoWhenRoomHasNoVideoYet() throws Exception {
        RoomService service = new RoomService();
        RoomWebSocketHandler handler = new RoomWebSocketHandler(service, mapper);

        List<JsonNode> msgs = new ArrayList<>();
        WebSocketSession session = mockSession("u1", msgs);
        handler.afterConnectionEstablished(session);
        handler.handleTextMessage(session, new TextMessage("{\"type\":\"sendToRoom\",\"roomId\":\"r2\"}"));
        msgs.clear();

        handler.handleTextMessage(session, new TextMessage("{\"type\":\"PLAY\",\"roomId\":\"r2\",\"videoId\":\"LXb3EKWsInQ\",\"videoTime\":5.0}"));

        assertEquals(1, msgs.size());
        assertEquals("SYNC_STATE", msgs.get(0).path("type").asText());
        assertEquals("LXb3EKWsInQ", msgs.get(0).path("videoId").asText());
        assertEquals("PLAYING", msgs.get(0).path("status").asText());
        assertEquals(5.0, msgs.get(0).path("videoTime").asDouble(), 0.05);
    }

    @Test
    void roomResetsToDefaultStateWhenAllUsersDisconnect() throws Exception {
        MutableClock clock = new MutableClock(5_000_000L);
        RoomService service = new RoomService(clock);
        RoomWebSocketHandler handler = new RoomWebSocketHandler(service, mapper);

        List<JsonNode> aliceMsgs = new ArrayList<>();
        List<JsonNode> bobMsgs = new ArrayList<>();
        List<JsonNode> charlieMsgs = new ArrayList<>();
        WebSocketSession alice = mockSession("alice", aliceMsgs);
        WebSocketSession bob = mockSession("bob", bobMsgs);
        WebSocketSession charlie = mockSession("charlie", charlieMsgs);

        handler.afterConnectionEstablished(alice);
        handler.handleTextMessage(alice, new TextMessage("{\"type\":\"sendToRoom\",\"roomId\":\"sala1\"}"));
        handler.afterConnectionEstablished(bob);
        handler.handleTextMessage(bob, new TextMessage("{\"type\":\"sendToRoom\",\"roomId\":\"sala1\"}"));

        handler.handleTextMessage(alice, new TextMessage("{\"type\":\"setVideo\",\"roomId\":\"sala1\",\"url\":\"https://youtu.be/dQw4w9WgXcQ\"}"));
        handler.handleTextMessage(alice, new TextMessage("{\"type\":\"PLAY\",\"roomId\":\"sala1\",\"videoTime\":45.0,\"playbackRate\":1.5}"));
        clock.advanceMillis(4_000L);

        // Alice disconnects while Bob is still in the room: state must remain preserved
        handler.afterConnectionClosed(alice, CloseStatus.NORMAL);
        var withBob = service.snapshot("sala1");
        assertEquals("dQw4w9WgXcQ", withBob.videoId());
        assertEquals(RoomService.PlaybackStatus.PLAYING, withBob.status());
        assertEquals(51.0, withBob.videoTime(), 0.001);
        assertEquals(1, service.history("sala1").size());

        // Bob (last user) disconnects: room must reset to default state
        handler.afterConnectionClosed(bob, CloseStatus.NORMAL);

        // Charlie joins later and must receive empty default video, zero time, PAUSED, and empty history
        handler.afterConnectionEstablished(charlie);
        handler.handleTextMessage(charlie, new TextMessage("{\"type\":\"sendToRoom\",\"roomId\":\"sala1\"}"));

        JsonNode charlieHistory = charlieMsgs.stream()
                .filter(n -> "updateHistory".equals(n.path("type").asText()))
                .findFirst()
                .orElseThrow();
        assertEquals(0, charlieHistory.path("history").size());

        JsonNode charlieSync = charlieMsgs.stream()
                .filter(n -> "SYNC_STATE".equals(n.path("type").asText()))
                .findFirst()
                .orElseThrow();
        assertEquals("", charlieSync.path("videoId").asText());
        assertEquals("PAUSED", charlieSync.path("status").asText());
        assertEquals(0.0, charlieSync.path("videoTime").asDouble(), 0.001);
        assertEquals(1.0, charlieSync.path("playbackRate").asDouble(), 0.001);
        assertEquals(0L, charlieSync.path("version").asLong());
    }

    @Test
    void roomResetsWhenLastUserSwitchesToAnotherRoom() throws Exception {
        RoomService service = new RoomService();
        RoomWebSocketHandler handler = new RoomWebSocketHandler(service, mapper);

        List<JsonNode> aliceMsgs = new ArrayList<>();
        WebSocketSession alice = mockSession("alice", aliceMsgs);

        handler.afterConnectionEstablished(alice);
        handler.handleTextMessage(alice, new TextMessage("{\"type\":\"sendToRoom\",\"roomId\":\"salaA\"}"));
        handler.handleTextMessage(alice, new TextMessage("{\"type\":\"setVideo\",\"roomId\":\"salaA\",\"url\":\"https://youtu.be/dQw4w9WgXcQ\"}"));
        handler.handleTextMessage(alice, new TextMessage("{\"type\":\"PLAY\",\"roomId\":\"salaA\",\"videoTime\":60.0}"));

        // Alice switches to salaB -> salaA is now empty and must reset
        handler.handleTextMessage(alice, new TextMessage("{\"type\":\"sendToRoom\",\"roomId\":\"salaB\"}"));

        var reset = service.snapshot("salaA");
        assertEquals("", reset.videoId());
        assertEquals(0.0, reset.videoTime(), 0.001);
        assertEquals(RoomService.PlaybackStatus.PAUSED, reset.status());
        assertEquals(1.0, reset.playbackRate(), 0.001);
        assertTrue(service.history("salaA").isEmpty());
    }
}
