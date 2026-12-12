package com.jvs.together;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class RoomServiceTest {
    @Test void emptyRoomHasEmptyPausedState() {
        var state = new RoomService().snapshot("empty");
        assertEquals("", state.videoId()); assertFalse(state.playing()); assertEquals(0, state.position());
    }
    @Test void playbackPositionAdvancesAndPauseFreezesIt() throws Exception {
        var service = new RoomService();
        service.setVideo("r", new RoomService.HistoryEntry("url", "v", "title"));
        service.update("r", 120.0, true, null); Thread.sleep(30);
        var moving = service.snapshot("r"); assertTrue(moving.position() >= 120);
        var paused = service.update("r", moving.position(), false, null); Thread.sleep(30);
        assertEquals(paused.position(), service.snapshot("r").position());
    }
    @Test void lateJoinReadsCurrentStateAndHistoryDeduplicates() {
        var service = new RoomService(); var participant = new RoomService.Participant("u");
        service.setVideo("r", new RoomService.HistoryEntry("url", "v", "title"));
        service.update("r", 50.0, true, null); service.join("r", participant);
        assertEquals(1, service.clients("r").size()); assertTrue(service.snapshot("r").position() >= 50);
        service.setVideo("r", new RoomService.HistoryEntry("url", "v", "title"));
        assertEquals(1, service.history("r").size());
    }
    @Test void simultaneousUpdatesAreSerializedAndVersioned() throws Exception {
        var service = new RoomService(); service.setVideo("r", new RoomService.HistoryEntry("url", "v", "title"));
        var a = new Thread(() -> service.update("r", 10.0, true, null));
        var b = new Thread(() -> service.update("r", 20.0, false, null));
        a.start(); b.start(); a.join(); b.join();
        assertEquals(3, service.snapshot("r").version());
    }
    @Test void staleVersionCannotOverwriteNewerPlaybackState() {
        var service = new RoomService(); service.setVideo("r", new RoomService.HistoryEntry("url", "v", "title"));
        var current = service.update("r", 80.0, true, null);
        var rejected = service.update("r", 4.0, false, null, current.version() - 1);
        assertEquals(current.version(), rejected.version());
        assertTrue(rejected.playing()); assertTrue(rejected.position() >= 80);
    }
    @Test void roomResetsToDefaultStateWhenLastParticipantLeaves() {
        var service = new RoomService(); var participant = new RoomService.Participant("u");
        service.setVideo("r", new RoomService.HistoryEntry("url", "v", "title"));
        service.update("r", 31.25, true, 1.5); service.join("r", participant);
        assertEquals("v", service.snapshot("r").videoId());
        assertTrue(service.snapshot("r").position() >= 31.25); assertTrue(service.snapshot("r").playing());
        service.leave("u");
        var reset = service.snapshot("r");
        assertEquals("", reset.videoId());
        assertEquals("", reset.videoUrl());
        assertEquals(0.0, reset.position());
        assertFalse(reset.playing());
        assertEquals(1.0, reset.playbackRate());
        assertEquals(0L, reset.version());
        assertTrue(service.history("r").isEmpty());
    }
    @Test void selectingAnotherVideoResetsPlaybackAndIncrementsVersion() {
        var service = new RoomService();
        service.setVideo("r", new RoomService.HistoryEntry("first", "one", "First"));
        service.update("r", 90.0, true, null); long version = service.snapshot("r").version();
        var switched = service.setVideo("r", new RoomService.HistoryEntry("second", "two", "Second"));
        assertEquals("two", switched.videoId()); assertEquals(0, switched.position());
        assertFalse(switched.playing()); assertTrue(switched.version() > version);
        assertEquals(2, service.history("r").size());
    }
    @Test void youtubeUrlsAreValidatedAndParsed() {
        assertEquals("abc", RoomWebSocketHandler.youtubeId("https://youtu.be/abc"));
        assertEquals("xyz", RoomWebSocketHandler.youtubeId("https://www.youtube.com/watch?v=xyz"));
        assertEquals("short", RoomWebSocketHandler.youtubeId("https://youtube.com/shorts/short"));
        assertNull(RoomWebSocketHandler.youtubeId("https://example.com/watch?v=no"));
    }
    @Test void participantsShareOneVideoAndOneAuthoritativePosition() {
        var service = new RoomService();
        service.setVideo("shared", new RoomService.HistoryEntry("url", "v", "title"));
        service.join("shared", new RoomService.Participant("a")); service.join("shared", new RoomService.Participant("b"));
        service.update("shared", 15.0, true, null);
        assertEquals(2, service.clients("shared").size());
        assertEquals("v", service.snapshot("shared").videoId()); assertTrue(service.snapshot("shared").position() >= 15);
    }
    @Test void roomBecomesPlayingOnlyAfterAllJoinedParticipantsAreReady() {
        var service = new RoomService(); service.join("ready", new RoomService.Participant("a"));
        service.join("ready", new RoomService.Participant("b"));
        assertFalse(service.ready("ready")); assertFalse(service.snapshot("ready").playing());
        assertTrue(service.ready("ready")); service.update("ready", null, true, null);
        assertTrue(service.snapshot("ready").playing());
    }
    @Test void playbackRateScalesServerPositionEstimate() throws Exception {
        var service = new RoomService();
        service.setVideo("rate", new RoomService.HistoryEntry("url", "v", "title"));
        service.update("rate", 10.0, true, 4.0); Thread.sleep(60);
        assertTrue(service.snapshot("rate").position() >= 10.15);
    }
    @Test void disconnectRemovesParticipantButKeepsRoomPlaybackForRecovery() {
        var service = new RoomService(); service.setVideo("rejoin", new RoomService.HistoryEntry("url", "v", "title"));
        service.join("rejoin", new RoomService.Participant("a")); service.join("rejoin", new RoomService.Participant("b"));
        service.update("rejoin", 22.0, false, null);
        assertEquals("rejoin", service.leave("b")); assertEquals(1, service.clients("rejoin").size());
        assertEquals(22.0, service.snapshot("rejoin").position());
    }
}
