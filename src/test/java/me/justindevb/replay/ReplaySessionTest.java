package me.justindevb.replay;

import me.justindevb.replay.entity.RecordedEntityFactory;
import me.justindevb.replay.entity.RecordedPlayer;
import me.justindevb.replay.playback.ReplayBlockManager;
import me.justindevb.replay.recording.TimelineEvent;
import me.justindevb.replay.util.io.SerializedItemData;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.PluginManager;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ReplaySessionTest {

    @Test
    void collectEntityStatesForSeek_ignoresInventoryEventsForCreation() {
        UUID uuid = UUID.randomUUID();
        String uuidString = uuid.toString();
        TimelineEvent.PlayerMove playerMove = new TimelineEvent.PlayerMove(
                0,
                uuidString,
                "Steve",
                "world",
                1.0,
                64.0,
                1.0,
                0.0f,
                0.0f,
                "STANDING");

        List<TimelineEvent> timeline = List.of(
                new TimelineEvent.EquipmentStateUpdate(
                        0,
                        uuidString,
                        0,
                        SerializedItemData.empty(),
                        SerializedItemData.empty(),
                        List.of(SerializedItemData.empty(), SerializedItemData.empty(), SerializedItemData.empty(), SerializedItemData.empty())),
                new TimelineEvent.InventoryStorageUpdate(
                        0,
                        uuidString,
                        List.of(SerializedItemData.empty())),
                playerMove);

        Map<UUID, ReplayEntityState> states = ReplaySession.collectEntityStatesForSeek(timeline, timeline.size());

        assertSame(playerMove, states.get(uuid).creation());
    }

    @Test
    void collectEntityStatesForSeek_ignoresInvalidUuids() {
        List<TimelineEvent> timeline = List.of(
                new TimelineEvent.PlayerMove(0, "not-a-uuid", "Steve", "world", 0, 64, 0, 0, 0, "STANDING"));

        Map<UUID, ReplayEntityState> states = ReplaySession.collectEntityStatesForSeek(timeline, timeline.size());

        assertTrue(states.isEmpty());
    }

    @Test
    void collectEntityStatesForSeek_usesRejoinMoveAfterQuit() {
        UUID uuid = UUID.randomUUID();
        String uuidString = uuid.toString();
        TimelineEvent.PlayerMove initialJoin = new TimelineEvent.PlayerMove(
                0, uuidString, "Steve", "world", 1.0, 64.0, 1.0, 0.0f, 0.0f, "STANDING");
        TimelineEvent.PlayerMove rejoin = new TimelineEvent.PlayerMove(
                40, uuidString, "Steve", "world", 10.0, 64.0, 10.0, 0.0f, 0.0f, "STANDING");

        List<TimelineEvent> timeline = List.of(
                initialJoin,
                new TimelineEvent.PlayerQuit(20, uuidString),
                rejoin);

        Map<UUID, ReplayEntityState> states = ReplaySession.collectEntityStatesForSeek(timeline, timeline.size());

        assertSame(rejoin, states.get(uuid).creation());
    }

    @Test
    void playbackAndSeeking_restorePlayerAtRespawnWithCurrentGearAndHealth() {
        UUID uuid = UUID.randomUUID();
        String id = uuid.toString();
        var initial = playerMove(0, uuid, "Steve");
        var respawn = playerMove(4, uuid, "Steve");
        var gear = new TimelineEvent.EquipmentStateUpdate(2, id, 3, null, null, List.of());
        var storage = new TimelineEvent.InventoryStorageUpdate(2, id, List.of());
        List<TimelineEvent> timeline = List.of(
                initial,
                new TimelineEvent.Damaged(1, id, "PLAYER", "FALL", 20, 0, false),
                new TimelineEvent.EntityDeath(1, id, "PLAYER", "world", 1, 64, 1),
                gear, storage,
                new TimelineEvent.HealthUpdate(4, id, "PLAYER", 16), respawn,
                playerMove(5, uuid, "Steve", "world", 2, 64, 1));
        Replay plugin = mock(Replay.class);
        when(plugin.getConfig()).thenReturn(mock(FileConfiguration.class));
        Player viewer = mock(Player.class);
        World world = mock(World.class);
        PluginManager manager = mock(PluginManager.class);
        RecordedPlayer first = mock(RecordedPlayer.class);
        RecordedPlayer second = mock(RecordedPlayer.class);
        RecordedPlayer afterSeek = mock(RecordedPlayer.class);
        when(first.getUuid()).thenReturn(uuid);
        try (var bukkit = mockStatic(Bukkit.class);
             var replay = mockStatic(Replay.class);
             var blocks = mockConstruction(ReplayBlockManager.class)) {
            replay.when(Replay::getInstance).thenReturn(plugin);
            bukkit.when(Bukkit::getPluginManager).thenReturn(manager);
            bukkit.when(() -> Bukkit.getWorld("world")).thenReturn(world);
            try (var factory = mockStatic(RecordedEntityFactory.class)) {
                factory.when(() -> RecordedEntityFactory.create(initial, viewer)).thenReturn(first);
                factory.when(() -> RecordedEntityFactory.create(respawn, viewer)).thenReturn(second, afterSeek);
                ReplaySession session = new ReplaySession(timeline, viewer, plugin);
                session.playNextTick();
                verify(first).spawn(any(Location.class));
                verify(first, never()).updateEquipment(gear);
                session.playNextTick();
                verify(first).destroy();
                session.playNextTick();
                session.playNextTick();
                verifyNoInteractions(second);
                session.playNextTick();
                verify(second).spawn(new Location(world, 1, 64, 1));
                verify(second).updateHealth(16);
                verify(second).updateStorage(storage);
                verify(second).updateEquipment(gear);
                session.playNextTick();
                verify(second).moveTo(new Location(world, 2, 64, 1));

                session.seekToRecordedTick(2);
                verify(second).destroy();
                verifyNoInteractions(afterSeek);
                session.seekToRecordedTick(5);
                verify(afterSeek).spawn(new Location(world, 2, 64, 1));
                verify(afterSeek).updateHealth(16);
                verify(afterSeek).updateEquipment(gear);
                verify(viewer, never()).sendMessage("[BetterReplay] Steve joined");
            }
        }
    }

    @Test
    void legacyRespawns_ignoreDeathScreenAndResetHealthAcrossRepeatedDeaths() {
        UUID uuid = UUID.randomUUID();
        String id = uuid.toString();
        var firstRespawn = playerMove(6, uuid, "Steve");
        var secondRespawn = new TimelineEvent.PlayerMove(10, id, "Steve", "arena", 1, 64, 1, 0, 0, null);
        List<TimelineEvent> timeline = List.of(
                playerMove(0, uuid, "Steve"),
                new TimelineEvent.Damaged(1, id, "PLAYER", "FALL", 20, 0, false),
                new TimelineEvent.EntityDeath(1, id, "PLAYER", "world", 1, 64, 1),
                playerMove(2, uuid, "Steve"),
                new TimelineEvent.PlayerMove(3, id, "Steve", "world", 2, 63, 1, 0, 0, "DYING"),
                firstRespawn,
                new TimelineEvent.EntityDeath(7, id, "PLAYER", "world", 1, 64, 1),
                new TimelineEvent.PlayerMove(8, id, "Steve", "world", 1, 64, 1, 0, 0, null),
                secondRespawn);

        ReplayEntityState dead = ReplaySession.collectEntityStatesForSeek(timeline, 5).get(uuid);
        assertNull(dead.location());
        assertNull(dead.creation());
        dead.apply(firstRespawn);
        assertSame(firstRespawn, dead.creation());
        assertNull(dead.health());
        assertNull(ReplaySession.collectEntityStatesForSeek(timeline, 8).get(uuid).creation());
        assertSame(secondRespawn, ReplaySession.collectEntityStatesForSeek(timeline, 9).get(uuid).creation());
    }

    @Test
    void legacyRespawn_requiresNewPositionWhenPoseIsMissing() {
        ReplayEntityState state = new ReplayEntityState();
        String id = UUID.randomUUID().toString();
        state.apply(new TimelineEvent.EntityDeath(1, id, "PLAYER", "world", 1, 64, 1));
        state.apply(new TimelineEvent.PlayerMove(2, id, "Steve", "world", 1, 64, 1, 0, 0, null));
        assertNull(state.location());
        var respawn = new TimelineEvent.PlayerMove(3, id, "Steve", "world", 5, 64, 1, 0, 0, null);
        state.apply(respawn);
        assertSame(respawn, state.location());
    }

    @Test
    void instantRespawnAndQuitWhileDead_bothAllowNewLivesInPlace() {
        UUID uuid = UUID.randomUUID();
        String id = uuid.toString();
        var instant = playerMove(1, uuid, "Steve");
        var rejoin = playerMove(5, uuid, "Steve");
        List<TimelineEvent> timeline = List.of(
                playerMove(0, uuid, "Steve"),
                new TimelineEvent.EntityDeath(1, id, "PLAYER", "world", 1, 64, 1),
                new TimelineEvent.HealthUpdate(1, id, "PLAYER", 20), instant,
                new TimelineEvent.EntityDeath(2, id, "PLAYER", "world", 1, 64, 1),
                new TimelineEvent.PlayerQuit(3, id), rejoin);
        assertSame(instant, ReplaySession.collectEntityStatesForSeek(timeline, 4).get(uuid).creation());
        assertSame(rejoin, ReplaySession.collectEntityStatesForSeek(timeline, 7).get(uuid).creation());
        assertEquals(List.of("[BetterReplay] Steve disconnected", "[BetterReplay] Steve joined"),
                ReplaySession.collectLifecycleMessagesForSeek(timeline, 0, timeline.size()));
    }

    @Test
    void deadMob_requiresExplicitSpawnBeforeMovementCanRestoreIt() {
        ReplayEntityState state = new ReplayEntityState();
        String id = UUID.randomUUID().toString();
        state.apply(new TimelineEvent.EntityDeath(1, id, "ZOMBIE", "world", 1, 64, 1));
        state.apply(new TimelineEvent.EntityMove(2, id, "ZOMBIE", "world", 10, 64, 10, 0, 0));
        assertNull(state.location());
        var spawn = new TimelineEvent.EntitySpawn(3, id, "ZOMBIE", "world", 5, 64, 1);
        state.apply(spawn);
        assertSame(spawn, state.creation());
    }

    @Test
    void findInitialReplayTeleportEvent_prefersNearestPlayerAtFirstPlayerTick() {
        TimelineEvent.EntitySpawn nearbyEntity = new TimelineEvent.EntitySpawn(
                0, UUID.randomUUID().toString(), "ZOMBIE", "world", 1.0, 64.0, 1.0);
        TimelineEvent.PlayerMove farPlayer = playerMove(0, UUID.randomUUID(), "Steve", "world", 100.0, 64.0, 0.0);
        TimelineEvent.PlayerMove nearPlayer = playerMove(0, UUID.randomUUID(), "Alex", "world", 5.0, 64.0, 0.0);
        List<TimelineEvent> timeline = List.of(nearbyEntity, farPlayer, nearPlayer);

        TimelineEvent selected = ReplaySession.findInitialReplayTeleportEvent(timeline, "world", 0.0, 64.0, 0.0);

        assertSame(nearPlayer, selected);
    }

    @Test
    void findInitialReplayTeleportEvent_ignoresLaterJoiners() {
        TimelineEvent.PlayerMove firstPlayer = playerMove(0, UUID.randomUUID(), "Steve", "world", 100.0, 64.0, 0.0);
        TimelineEvent.PlayerMove laterNearPlayer = playerMove(40, UUID.randomUUID(), "Alex", "world", 1.0, 64.0, 0.0);
        List<TimelineEvent> timeline = List.of(firstPlayer, laterNearPlayer);

        TimelineEvent selected = ReplaySession.findInitialReplayTeleportEvent(timeline, "world", 0.0, 64.0, 0.0);

        assertSame(firstPlayer, selected);
    }

    @Test
    void findInitialReplayTeleportEvent_usesFirstPlayerWhenNoPreferredWorldMatch() {
        TimelineEvent.PlayerMove firstPlayer = playerMove(0, UUID.randomUUID(), "Steve", "world_nether", 100.0, 64.0, 0.0);
        TimelineEvent.PlayerMove secondPlayer = playerMove(0, UUID.randomUUID(), "Alex", "world_the_end", 1.0, 64.0, 0.0);
        List<TimelineEvent> timeline = List.of(firstPlayer, secondPlayer);

        TimelineEvent selected = ReplaySession.findInitialReplayTeleportEvent(timeline, "world", 0.0, 64.0, 0.0);

        assertSame(firstPlayer, selected);
    }

    @Test
    void findInitialReplayTeleportEvent_fallsBackToFirstEntityWhenNoPlayersExist() {
        TimelineEvent.EntitySpawn firstEntity = new TimelineEvent.EntitySpawn(
                0, UUID.randomUUID().toString(), "ZOMBIE", "world", 1.0, 64.0, 1.0);
        TimelineEvent.EntityMove secondEntity = new TimelineEvent.EntityMove(
                0, UUID.randomUUID().toString(), "COW", "world", 5.0, 64.0, 5.0, 0.0f, 0.0f);
        List<TimelineEvent> timeline = List.of(firstEntity, secondEntity);

        TimelineEvent selected = ReplaySession.findInitialReplayTeleportEvent(timeline, "world", 0.0, 64.0, 0.0);

        assertSame(firstEntity, selected);
    }

    @Test
    void collectLifecycleMessagesForSeek_reportsLateJoin() {
        UUID initialUuid = UUID.randomUUID();
        UUID lateUuid = UUID.randomUUID();
        List<TimelineEvent> timeline = List.of(
                playerMove(0, initialUuid, "Steve"),
                playerMove(40, lateUuid, "Alex"));

        List<String> messages = ReplaySession.collectLifecycleMessagesForSeek(timeline, 0, timeline.size());

        assertEquals(List.of("[BetterReplay] Alex joined"), messages);
    }

    @Test
    void collectLifecycleMessagesForSeek_reportsLateJoinForSingleEventRange() {
        UUID initialUuid = UUID.randomUUID();
        UUID lateUuid = UUID.randomUUID();
        List<TimelineEvent> timeline = List.of(
                playerMove(0, initialUuid, "Steve"),
                playerMove(40, lateUuid, "Alex"));

        List<String> messages = ReplaySession.collectLifecycleMessagesForSeek(timeline, 1, 2);

        assertEquals(List.of("[BetterReplay] Alex joined"), messages);
    }

    @Test
    void collectLifecycleMessagesForSeek_reportsDisconnectWithLastKnownName() {
        UUID uuid = UUID.randomUUID();
        List<TimelineEvent> timeline = List.of(
                playerMove(0, uuid, "Steve"),
                new TimelineEvent.PlayerQuit(20, uuid.toString()));

        List<String> messages = ReplaySession.collectLifecycleMessagesForSeek(timeline, 1, timeline.size());

        assertEquals(List.of("[BetterReplay] Steve disconnected"), messages);
    }

    @Test
    void collectLifecycleMessagesForSeek_reportsDisconnectForSingleEventRange() {
        UUID uuid = UUID.randomUUID();
        List<TimelineEvent> timeline = List.of(
                playerMove(0, uuid, "Steve"),
                new TimelineEvent.PlayerQuit(20, uuid.toString()));

        List<String> messages = ReplaySession.collectLifecycleMessagesForSeek(timeline, 1, 2);

        assertEquals(List.of("[BetterReplay] Steve disconnected"), messages);
    }

    @Test
    void collectLifecycleMessagesForSeek_ignoresInitialPlayersAtRecordingStart() {
        UUID uuid = UUID.randomUUID();
        List<TimelineEvent> timeline = List.of(playerMove(0, uuid, "Steve"));

        List<String> messages = ReplaySession.collectLifecycleMessagesForSeek(timeline, 0, timeline.size());

        assertTrue(messages.isEmpty());
    }

    @Test
    void collectLifecycleMessagesForSeek_reportsRejoinAfterQuit() {
        UUID uuid = UUID.randomUUID();
        List<TimelineEvent> timeline = List.of(
                playerMove(0, uuid, "Steve"),
                new TimelineEvent.PlayerQuit(20, uuid.toString()),
                playerMove(40, uuid, "Steve"));

        List<String> messages = ReplaySession.collectLifecycleMessagesForSeek(timeline, 1, timeline.size());

        assertEquals(List.of(
                "[BetterReplay] Steve disconnected",
                "[BetterReplay] Steve joined"), messages);
    }

    @Test
    void collectLifecycleMessagesForSeek_reportsRejoinForSingleEventRange() {
        UUID uuid = UUID.randomUUID();
        List<TimelineEvent> timeline = List.of(
                playerMove(0, uuid, "Steve"),
                new TimelineEvent.PlayerQuit(20, uuid.toString()),
                playerMove(40, uuid, "Steve"));

        List<String> messages = ReplaySession.collectLifecycleMessagesForSeek(timeline, 2, 3);

        assertEquals(List.of("[BetterReplay] Steve joined"), messages);
    }

    @Test
    void collectLifecycleMessagesForSeek_ignoresBackwardRanges() {
        UUID uuid = UUID.randomUUID();
        List<TimelineEvent> timeline = List.of(
                playerMove(0, uuid, "Steve"),
                new TimelineEvent.PlayerQuit(20, uuid.toString()));

        List<String> messages = ReplaySession.collectLifecycleMessagesForSeek(timeline, timeline.size(), 0);

        assertTrue(messages.isEmpty());
    }

    private TimelineEvent.PlayerMove playerMove(int tick, UUID uuid, String name) {
        return playerMove(tick, uuid, name, "world", 1.0, 64.0, 1.0);
    }

    private TimelineEvent.PlayerMove playerMove(
            int tick,
            UUID uuid,
            String name,
            String world,
            double x,
            double y,
            double z
    ) {
        return new TimelineEvent.PlayerMove(
                tick,
                uuid.toString(),
                name,
                world,
                x,
                y,
                z,
                0.0f,
                0.0f,
                "STANDING");
    }
}
