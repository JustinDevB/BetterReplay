package me.justindevb.replay;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.event.PacketListener;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientInteractEntity;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerDestroyEntities;
import com.tcoded.folialib.wrapper.task.WrappedTask;
import me.justindevb.replay.entity.RecordedEntity;
import me.justindevb.replay.entity.RecordedEntityFactory;
import me.justindevb.replay.entity.RecordedPlayer;
import me.justindevb.replay.api.events.ReplayStartEvent;
import me.justindevb.replay.api.events.ReplayStopEvent;
import me.justindevb.replay.chunk.ReplayChunkData;
import me.justindevb.replay.config.ReplayConfigSetting;
import me.justindevb.replay.playback.PlaybackEngine;
import me.justindevb.replay.playback.ReplayBlockManager;
import me.justindevb.replay.playback.ReplayInventoryUI;
import me.justindevb.replay.playback.ReplayViewerState;
import me.justindevb.replay.playback.ReplayViewerStateManager;
import me.justindevb.replay.recording.TimelineEvent;
import me.justindevb.replay.storage.ReplayPlaybackData;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.*;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerInteractAtEntityEvent;
import org.bukkit.event.player.PlayerQuitEvent;

import java.util.*;
import java.util.concurrent.CompletableFuture;

/**
 * Coordinator for a single replay viewing session.
 * Delegates block state management to {@link ReplayBlockManager},
 * event dispatch to {@link PlaybackEngine}, and UI/inventory to {@link ReplayInventoryUI}.
 */
public class ReplaySession implements Listener, PacketListener {

    private final Player viewer;
    private final Replay replay;

    private WrappedTask replayTask = null;
    private List<TimelineEvent> timeline;
    private final ReplayChunkData chunkData;
    private final Set<Integer> trackedEntityIds = new HashSet<>();
    private Map<UUID, ReplayEntityState> entityStates = new HashMap<>();
    private final Map<UUID, RecordedEntity> recordedEntities = new HashMap<>();
    private int tick = 0;
    private int currentRecordedTick = 0;
    private boolean paused = false;
    private boolean stopped = false;
    private double playbackSpeed;
    private final double speedStep;
    private final double maxSpeed;
    private double accumulatedTicks = 0.0;
    private ReplayViewerState savedViewerState;
    private boolean suppressInventoryRestore = false;
    private boolean suppressViewerStateRestore = false;
    private boolean suppressStopMessage = false;
    private boolean queueViewerStateRestoreOnRejoin = false;
    private CompletableFuture<Boolean> initialReplayTeleportFuture = CompletableFuture.completedFuture(true);

    // Delegates
    private final ReplayBlockManager blockManager;
    private final PlaybackEngine playbackEngine;
    private final ReplayInventoryUI inventoryUI;
    private final ReplayViewerStateManager viewerStateManager;

    public ReplaySession(List<TimelineEvent> timeline, Player viewer, Replay replay) {
        this(new ReplayPlaybackData(timeline), viewer, replay);
    }

    public ReplaySession(ReplayPlaybackData replayData, Player viewer, Replay replay) {
        this.viewer = viewer;
        this.replay = replay;
        this.timeline = replayData.timeline();
        this.chunkData = replayData.chunkData();

        this.speedStep = ReplayConfigSetting.PLAYBACK_SPEED_STEP.getDouble(replay.getConfig());
        this.maxSpeed = Math.max(1.0D, ReplayConfigSetting.PLAYBACK_MAX_SPEED.getDouble(replay.getConfig()));
        this.playbackSpeed = 1.0D;
        this.viewerStateManager = replay.getReplayViewerStateManager();

        this.blockManager = new ReplayBlockManager(viewer, replay, chunkData);
        this.playbackEngine = new PlaybackEngine(viewer, trackedEntityIds, recordedEntities, blockManager);
        this.inventoryUI = new ReplayInventoryUI(replay, viewer, () -> recordedEntities, new ReplayInventoryUI.SessionControl() {
            @Override public void togglePause() {
                paused = !paused;
                if (paused) {
                    inventoryUI.showStepControls();
                } else {
                    inventoryUI.showSpeedControls(playbackSpeed);
                }
            }
            @Override public void skipSeconds(int seconds) { ReplaySession.this.skipSeconds(seconds); }
            @Override public void stepTick(int direction) { ReplaySession.this.stepTick(direction); }
            @Override public void changeSpeed(int direction) { ReplaySession.this.changeSpeed(direction); }
            @Override public void stop() { ReplaySession.this.stop(); }
            @Override public boolean isActive() { return ReplaySession.this.isActive(); }
        });

        Bukkit.getPluginManager().registerEvents(this, replay);
        Bukkit.getPluginManager().registerEvents(inventoryUI, replay);
    }

    public void start() {
        if (timeline == null || timeline.isEmpty()) {
            if (replay.getMessages() != null) {
                viewer.sendMessage(replay.getMessages().component("replay.empty", "<red>Replay is empty!"));
            } else {
                viewer.sendMessage("Replay is empty!");
            }
            return;
        }

        ReplaySession existingSession = ReplayRegistry.getSessionForViewer(viewer);
        if (existingSession != null) {
            inventoryUI.transferSavedInventory(existingSession.getInventoryUI());
            transferSavedViewerState(existingSession);
            existingSession.prepareForHandoff();
            existingSession.stop();
        } else {
            inventoryUI.copyInventory();
            captureViewerState();
        }

        ReplayRegistry.add(this);
        timeline = blockManager.enrichBlockBreakStageTimeline(timeline);
        blockManager.configureChunkReplayContext(timeline, () -> tick);
        applyReplayViewerSafety();

        Location viewerLocation = viewer.getLocation();
        String preferredWorld = viewerLocation != null && viewerLocation.getWorld() != null
                ? viewerLocation.getWorld().getName()
                : null;
        TimelineEvent firstLocationEvent = findInitialReplayTeleportEvent(
                timeline,
                preferredWorld,
                viewerLocation != null ? viewerLocation.getX() : 0.0D,
                viewerLocation != null ? viewerLocation.getY() : 0.0D,
                viewerLocation != null ? viewerLocation.getZ() : 0.0D);

        if (firstLocationEvent != null) {
            Location teleportLoc = locationFromEvent(firstLocationEvent);
            if (teleportLoc != null && teleportLoc.getWorld() != null) {
                initialReplayTeleportFuture = replay.getFoliaLib().getScheduler().teleportAsync(viewer, teleportLoc);
            }
        }

        inventoryUI.giveReplayControls();
        inventoryUI.showSpeedControls(playbackSpeed);
        blockManager.primeInitialBrokenBlockStates(timeline);

        Bukkit.getPluginManager().callEvent(new ReplayStartEvent(viewer, this));

        replay.getFoliaLib().getScheduler().runTimer(task -> {
            if (paused) {
                blockManager.refreshVisibleChunkBaselines();
                sendActionBar();
                return;
            }
            replayTask = task;

            if (tick >= timeline.size()) {
                task.cancel();
                stop();
                return;
            }

            if (viewer == null || !viewer.isOnline()) {
                task.cancel();
                replayTask = null;
                stop();
                return;
            }

            blockManager.refreshVisibleChunkBaselines();

            accumulatedTicks += playbackSpeed;
            int tickGroupsToProcess = (int) accumulatedTicks;
            accumulatedTicks -= tickGroupsToProcess;

            for (int g = 0; g < tickGroupsToProcess && tick < timeline.size(); g++) {
                playNextTick();
            }
            sendActionBar();
        }, 1L, 1L);
    }

    void playNextTick() {
        if (tick >= timeline.size()) return;
        int recordedTick = timeline.get(tick).tick();
        if (recordedTick > currentRecordedTick + (tick == 0 ? 0 : 1)) {
            currentRecordedTick++;
            return;
        }
        currentRecordedTick = recordedTick;
        while (tick < timeline.size() && timeline.get(tick).tick() == recordedTick) {
            switch (timeline.get(tick)) {
                case TimelineEvent.BlockBreakStage stage -> blockManager.showGlobalBlockBreakStage(stage);
                case TimelineEvent.SoundEffect sound -> playbackEngine.playSound(sound);
                case TimelineEvent.SplashPotionImpact impact -> playbackEngine.playSplashPotionImpact(impact);
                default -> playEntityEvent(timeline.get(tick));
            }
            tick++;
        }
    }

    private void playEntityEvent(TimelineEvent event) {
        UUID uuid = parseUuid(event.uuid());
        if (uuid == null) return;

        ReplayEntityState state = entityStates.computeIfAbsent(uuid, ignored -> new ReplayEntityState());
        boolean wasDead = state.isDead();
        if (!state.apply(event)) return;
        if (event instanceof TimelineEvent.PlayerQuit) {
            sendLifecycleMessagesForCurrentEvent(tick);
            removeEntity(uuid);
            return;
        }

        RecordedEntity recorded = recordedEntities.get(uuid);
        if (recorded == null) {
            if (!isEntityCreationEvent(event)) return;
            recorded = spawnEntity(uuid, state);
            if (recorded == null) return;
            if (recorded instanceof RecordedPlayer && !wasDead) sendLifecycleMessagesForCurrentEvent(tick);
            restoreEntityState(recorded, state);
        }
        playbackEngine.handleEvent(recorded, event);
    }

    private RecordedEntity spawnEntity(UUID uuid, ReplayEntityState state) {
        Location loc = locationFromEvent(state.location());
        if (loc == null) return null;
        RecordedEntity entity = RecordedEntityFactory.create(state.creation(), viewer);
        if (entity == null) return null;
        entity.spawn(loc);
        recordedEntities.put(uuid, entity);
        trackedEntityIds.add(entity.getFakeEntityId());
        return entity;
    }

    private void restoreEntityState(RecordedEntity entity, ReplayEntityState state) {
        if (entity instanceof RecordedPlayer player) {
            if (state.storage() != null) player.updateStorage(state.storage());
            if (state.equipment() != null) player.updateEquipment(state.equipment());
            player.updateHealth(state.health() != null ? state.health() : 20.0);
        } else if (state.health() != null) {
            entity.updateHealth(state.health());
        }
    }

    private void removeEntity(UUID uuid) {
        RecordedEntity entity = recordedEntities.remove(uuid);
        if (entity != null) {
            entity.destroy();
            trackedEntityIds.remove(entity.getFakeEntityId());
        }
    }

    public void stop() {
        if (stopped) return;
        stopped = true;

        try {
            viewer.sendActionBar(Component.empty());

            Bukkit.getPluginManager().callEvent(new ReplayStopEvent(viewer, this));
            recordedEntities.values().forEach(RecordedEntity::destroy);
            recordedEntities.clear();

            clearFakeItems();
            blockManager.incrementEpoch();
            blockManager.clearAllVisibleBreakStages();
            blockManager.restoreSessionBaseline();
            if (!suppressInventoryRestore) {
                inventoryUI.restoreInventory();
            }
            if (!suppressViewerStateRestore) {
                restoreViewerState();
            }
            if (replayTask != null) {
                replay.getFoliaLib().getScheduler().cancelTask(replayTask);
                replayTask = null;
            }

            if (!suppressStopMessage && viewer.isOnline()) {
                if (replay.getMessages() != null) {
                    viewer.sendMessage(replay.getMessages().component("replay.finished", "<green>Replay finished"));
                } else {
                    viewer.sendMessage("Replay finished");
                }
            }
        } finally {
            ReplayRegistry.remove(this);
            HandlerList.unregisterAll(this);
            HandlerList.unregisterAll(inventoryUI);
        }
    }

    // -- Speed --

    private void changeSpeed(int direction) {
        double newSpeed = playbackSpeed + (direction * speedStep);
        // Round to avoid floating point drift
        newSpeed = Math.round(newSpeed * 100.0) / 100.0;
        if (newSpeed < speedStep) newSpeed = speedStep;
        if (newSpeed > maxSpeed) newSpeed = maxSpeed;
        playbackSpeed = newSpeed;
        accumulatedTicks = 0.0;
        inventoryUI.showSpeedControls(playbackSpeed);
        sendActionBar();
    }

    // -- Skip / Seek --

    private void skipSeconds(int seconds) {
        if (timeline == null || timeline.isEmpty()) return;

        int maxRecordedTick = getRecordedTickAtIndex(timeline.size() - 1);

        int targetRecordedTick = currentRecordedTick + (seconds * 20);
        if (targetRecordedTick < 0) targetRecordedTick = 0;
        if (targetRecordedTick > maxRecordedTick) targetRecordedTick = maxRecordedTick;

        seekToRecordedTick(targetRecordedTick);
    }

    private void stepTick(int direction) {
        if (timeline == null || timeline.isEmpty()) return;

        int currentIndex = Math.max(0, Math.min(tick, timeline.size()));

        if (direction > 0) {
            // Step forward: advance past the next recorded tick group
            if (currentIndex >= timeline.size()) return;
            int recordedTick = timeline.get(currentIndex).tick();
            int targetIndex = findTimelineIndexAfterRecordedTick(recordedTick);
            seekToIndex(targetIndex);
        } else {
            // Step backward: go to the start of the currently displayed tick group
            if (currentIndex <= 0) return;
            int currentRecordedTick = getRecordedTickAtIndex(currentIndex - 1);
            int startOfCurrentGroup = findTimelineIndexAfterRecordedTick(currentRecordedTick - 1);
            seekToIndex(startOfCurrentGroup);
        }
    }

    void seekToRecordedTick(int targetRecordedTick) {
        int targetIndex = findTimelineIndexAfterRecordedTick(targetRecordedTick);
        seekToIndex(targetIndex, targetRecordedTick);
    }

    private void seekToIndex(int targetIndex) {
        int targetRecordedTick = targetIndex > 0 ? getRecordedTickAtIndex(targetIndex - 1) : 0;
        seekToIndex(targetIndex, targetRecordedTick);
    }

    private void seekToIndex(int targetIndex, int targetRecordedTick) {
        int currentIndex = Math.max(0, Math.min(tick, timeline.size()));
        targetIndex = Math.max(0, Math.min(targetIndex, timeline.size()));

        if (targetIndex == currentIndex && targetRecordedTick == currentRecordedTick) return;

        blockManager.incrementEpoch();

        if (targetIndex > currentIndex) {
            sendLifecycleMessagesForSeek(currentIndex, targetIndex);
            blockManager.applyReplayBlockChangesInRange(currentIndex, targetIndex, timeline);
        } else {
            blockManager.rebuildReplayBlockStateUntil(targetIndex, timeline);
        }

        syncEntityStatesAtIndex(targetIndex);
        tick = targetIndex;
        currentRecordedTick = Math.max(0, Math.min(targetRecordedTick, getRecordedTickAtIndex(timeline.size() - 1)));
        sendActionBar();
    }

    private void sendLifecycleMessagesForSeek(int fromIndex, int toIndex) {
        for (String message : collectLifecycleMessagesForSeek(timeline, fromIndex, toIndex)) {
            viewer.sendMessage(message);
        }
    }

    private void sendLifecycleMessagesForCurrentEvent(int eventIndex) {
        sendLifecycleMessagesForSeek(eventIndex, eventIndex + 1);
    }

    static TimelineEvent findInitialReplayTeleportEvent(
            List<TimelineEvent> timeline,
            String preferredWorld,
            double preferredX,
            double preferredY,
            double preferredZ
    ) {
        if (timeline == null || timeline.isEmpty()) return null;

        TimelineEvent firstLocationEvent = null;
        TimelineEvent firstPlayerMoveAtStart = null;
        TimelineEvent nearestPlayerMoveAtStart = null;
        int firstPlayerMoveTick = Integer.MAX_VALUE;
        double nearestDistanceSquared = Double.MAX_VALUE;

        for (TimelineEvent event : timeline) {
            if (firstLocationEvent == null && isEntityCreationEvent(event)) {
                firstLocationEvent = event;
            }

            if (!(event instanceof TimelineEvent.PlayerMove playerMove)) {
                continue;
            }

            if (playerMove.tick() < firstPlayerMoveTick) {
                firstPlayerMoveTick = playerMove.tick();
                firstPlayerMoveAtStart = playerMove;
                nearestPlayerMoveAtStart = null;
                nearestDistanceSquared = Double.MAX_VALUE;
            }

            if (playerMove.tick() != firstPlayerMoveTick) {
                continue;
            }

            if (firstPlayerMoveAtStart == null) {
                firstPlayerMoveAtStart = playerMove;
            }

            if (preferredWorld != null && preferredWorld.equals(playerMove.world())) {
                double distanceSquared = distanceSquared(playerMove, preferredX, preferredY, preferredZ);
                if (distanceSquared < nearestDistanceSquared) {
                    nearestDistanceSquared = distanceSquared;
                    nearestPlayerMoveAtStart = playerMove;
                }
            }
        }

        if (nearestPlayerMoveAtStart != null) return nearestPlayerMoveAtStart;
        if (firstPlayerMoveAtStart != null) return firstPlayerMoveAtStart;
        return firstLocationEvent;
    }

    private static double distanceSquared(TimelineEvent.PlayerMove playerMove, double x, double y, double z) {
        double dx = playerMove.x() - x;
        double dy = playerMove.y() - y;
        double dz = playerMove.z() - z;
        return dx * dx + dy * dy + dz * dz;
    }

    static List<String> collectLifecycleMessagesForSeek(List<TimelineEvent> timeline, int fromIndex, int toIndex) {
        if (timeline == null || timeline.isEmpty()) return List.of();

        int from = Math.max(0, Math.min(fromIndex, timeline.size()));
        int to = Math.max(0, Math.min(toIndex, timeline.size()));
        if (to <= from) return List.of();

        int recordingStartTick = timeline.get(0).tick();
        Map<UUID, Boolean> presentPlayers = new HashMap<>();
        Map<UUID, String> playerNames = new HashMap<>();
        Set<UUID> seenPlayers = new HashSet<>();

        for (int i = 0; i < from; i++) {
            TimelineEvent event = timeline.get(i);
            UUID uuid = parseUuid(event.uuid());
            if (uuid == null) continue;

            switch (event) {
                case TimelineEvent.PlayerMove move -> {
                    playerNames.put(uuid, move.name() != null ? move.name() : "Unknown");
                    presentPlayers.put(uuid, true);
                    seenPlayers.add(uuid);
                }
                case TimelineEvent.PlayerQuit ignored -> presentPlayers.put(uuid, false);
                default -> {}
            }
        }

        List<String> messages = new ArrayList<>();
        for (int i = from; i < to; i++) {
            TimelineEvent event = timeline.get(i);
            UUID uuid = parseUuid(event.uuid());
            if (uuid == null) continue;

            switch (event) {
                case TimelineEvent.PlayerMove move -> {
                    String name = move.name() != null ? move.name() : "Unknown";
                    playerNames.put(uuid, name);

                    boolean present = presentPlayers.getOrDefault(uuid, false);
                    boolean rejoin = seenPlayers.contains(uuid) && !present;
                    boolean lateJoin = !seenPlayers.contains(uuid) && move.tick() > recordingStartTick;
                    if (!present && (rejoin || lateJoin)) {
                        messages.add("[BetterReplay] " + name + " joined");
                    }

                    presentPlayers.put(uuid, true);
                    seenPlayers.add(uuid);
                }
                case TimelineEvent.PlayerQuit ignored -> {
                    if (presentPlayers.getOrDefault(uuid, false)) {
                        messages.add("[BetterReplay] " + playerNames.getOrDefault(uuid, uuid.toString()) + " disconnected");
                    }
                    presentPlayers.put(uuid, false);
                }
                default -> {}
            }
        }

        return messages;
    }

    private static UUID parseUuid(String uuidStr) {
        if (uuidStr == null) return null;
        try {
            return UUID.fromString(uuidStr);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private void syncEntityStatesAtIndex(int targetIndex) {
        Map<UUID, ReplayEntityState> target = collectEntityStatesForSeek(timeline, targetIndex);
        for (UUID uuid : new HashSet<>(recordedEntities.keySet())) {
            ReplayEntityState next = target.get(uuid);
            // A seek can jump directly between lives, without displaying the death or quit.
            if (next == null || next.creation() != entityStates.get(uuid).creation()) removeEntity(uuid);
        }
        entityStates = target;

        for (Map.Entry<UUID, ReplayEntityState> entry : target.entrySet()) {
            ReplayEntityState state = entry.getValue();
            if (state.location() == null) continue;
            RecordedEntity entity = recordedEntities.get(entry.getKey());
            if (entity == null) {
                entity = spawnEntity(entry.getKey(), state);
                if (entity == null) continue;
            } else {
                Location loc = locationFromEvent(state.location());
                if (loc != null) entity.moveTo(loc);
            }
            restoreEntityState(entity, state);
        }
    }

    static Map<UUID, ReplayEntityState> collectEntityStatesForSeek(List<TimelineEvent> timeline, int targetIndex) {
        Map<UUID, ReplayEntityState> states = new LinkedHashMap<>();
        int end = Math.min(targetIndex, timeline.size());
        for (int i = 0; i < end; i++) {
            TimelineEvent event = timeline.get(i);
            UUID uuid = parseUuid(event.uuid());
            if (uuid != null) states.computeIfAbsent(uuid, ignored -> new ReplayEntityState()).apply(event);
        }
        return states;
    }

    private static boolean isEntityCreationEvent(TimelineEvent event) {
        return event instanceof TimelineEvent.PlayerMove
                || event instanceof TimelineEvent.EntityMove
                || event instanceof TimelineEvent.EntitySpawn;
    }

    // -- Helpers --

    private void clearFakeItems() {
        for (int id : trackedEntityIds) {
            WrapperPlayServerDestroyEntities destroy = new WrapperPlayServerDestroyEntities(id);
            PacketEvents.getAPI().getPlayerManager().sendPacket(viewer, destroy);
        }
        trackedEntityIds.clear();
    }

    private int getRecordedTickAtIndex(int index) {
        if (timeline == null || timeline.isEmpty()) return 0;
        int safeIndex = Math.max(0, Math.min(index, timeline.size() - 1));
        return timeline.get(safeIndex).tick();
    }

    private Location locationFromEvent(TimelineEvent event) {
        return switch (event) {
            case TimelineEvent.PlayerMove e -> {
                World w = Bukkit.getWorld(e.world());
                yield w != null ? new Location(w, e.x(), e.y(), e.z(), e.yaw(), e.pitch()) : null;
            }
            case TimelineEvent.EntityMove e -> {
                World w = Bukkit.getWorld(e.world());
                yield w != null ? new Location(w, e.x(), e.y(), e.z(), e.yaw(), e.pitch()) : null;
            }
            case TimelineEvent.EntitySpawn e -> {
                World w = Bukkit.getWorld(e.world());
                yield w != null ? new Location(w, e.x(), e.y(), e.z(), 0f, 0f) : null;
            }
            default -> null;
        };
    }

    private int findTimelineIndexAfterRecordedTick(int targetRecordedTick) {
        int low = 0;
        int high = timeline.size() - 1;
        int result = timeline.size();
        while (low <= high) {
            int mid = (low + high) >>> 1;
            int midTick = getRecordedTickAtIndex(mid);
            if (midTick > targetRecordedTick) {
                result = mid;
                high = mid - 1;
            } else {
                low = mid + 1;
            }
        }
        return Math.max(0, Math.min(result, timeline.size()));
    }

    private void prepareForHandoff() {
        suppressInventoryRestore = true;
        suppressViewerStateRestore = true;
        suppressStopMessage = true;
    }

    private void captureViewerState() {
        viewerStateManager.clearPendingRestore(viewer.getUniqueId());
        savedViewerState = viewerStateManager.capture(viewer);
    }

    private void transferSavedViewerState(ReplaySession other) {
        viewerStateManager.clearPendingRestore(viewer.getUniqueId());
        savedViewerState = other.savedViewerState != null
                ? other.savedViewerState
                : viewerStateManager.capture(viewer);
    }

    private void applyReplayViewerSafety() {
        savedViewerState = viewerStateManager.applyReplaySafety(viewer, savedViewerState);
    }

    private void restoreViewerState() {
        if (savedViewerState == null) {
            return;
        }

        if ((queueViewerStateRestoreOnRejoin || !viewer.isOnline())
                && ReplayConfigSetting.PLAYBACK_RESTORE_VIEWER_STATE_ON_REJOIN.getBoolean(replay.getConfig())) {
            viewerStateManager.queuePendingRestore(viewer.getUniqueId(), savedViewerState);
        } else if (!queueViewerStateRestoreOnRejoin) {
            viewerStateManager.restoreViewerStateAfter(viewer, savedViewerState, initialReplayTeleportFuture);
        }

        savedViewerState = null;
        queueViewerStateRestoreOnRejoin = false;
    }

    private boolean isActive() {
        return ReplayRegistry.contains(this);
    }

    public RecordedEntity getRecordedEntity(int entityId) {
        for (RecordedEntity e : recordedEntities.values()) {
            if (e.getFakeEntityId() == entityId)
                return e;
        }
        return null;
    }

    private String formatTime(int ticks) {
        int seconds = ticks / 20;
        int minutes = seconds / 60;
        seconds %= 60;
        return String.format("%02d:%02d", minutes, seconds);
    }

    private void sendActionBar() {
        int totalRecordedTicks = getRecordedTickAtIndex(timeline.size() - 1);
        String current = formatTime(currentRecordedTick);
        String total = formatTime(totalRecordedTicks);
        int percent = totalRecordedTicks > 0 ? (currentRecordedTick * 100 / totalRecordedTicks) : 0;

        Component bar;
        if (paused) {
            bar = replay.getMessages() != null
                    ? replay.getMessages().component("action-bar.paused", "<yellow>\u23F8 Replay paused: <gray>%current% / %total%",
                    "current", current, "total", total)
                    : Component.text("\u23F8 Replay paused: ", NamedTextColor.YELLOW)
                    .append(Component.text(current + " / " + total, NamedTextColor.GRAY));
        } else {
            String speedText = String.format("%.1fx", playbackSpeed);
            bar = replay.getMessages() != null
                    ? replay.getMessages().component("action-bar.playing", "<green>\u25B6 Replay: <gray>%current% / %total% <dark_gray>(%percent%%) <aqua>[%speed%]",
                    "current", current, "total", total, "percent", String.valueOf(percent), "speed", speedText)
                    : Component.text("\u25B6 Replay: ", NamedTextColor.GREEN)
                    .append(Component.text(current + " / " + total, NamedTextColor.GRAY))
                    .append(Component.text(" (" + percent + "%)", NamedTextColor.DARK_GRAY))
                    .append(Component.text(" [" + speedText + "]", NamedTextColor.AQUA));
        }
        viewer.sendActionBar(bar);
    }

    // -- Remaining event handlers that stay on the session --

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        if (event.getPlayer().equals(viewer)) {
            queueViewerStateRestoreOnRejoin = true;
            stop();
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntityInteract(PlayerInteractAtEntityEvent e) {
        Player viewerPlayer = e.getPlayer();
        if (!viewer.equals(viewerPlayer))
            return;
        if (!(e.getRightClicked() instanceof Player fake))
            return;
        RecordedEntity recordedEntity = recordedEntities.get(fake.getUniqueId());
        if (!(recordedEntity instanceof RecordedPlayer rp))
            return;
        rp.openInventoryForViewer(viewerPlayer);
        e.setCancelled(true);
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (!event.getPacketType().equals(PacketType.Play.Client.INTERACT_ENTITY))
            return;
        if (!event.getPlayer().equals(viewer))
            return;
        WrapperPlayClientInteractEntity wrapper = new WrapperPlayClientInteractEntity(event);
        if (trackedEntityIds.contains(wrapper.getEntityId()))
            event.setCancelled(true);
        int entityId = wrapper.getEntityId();
        RecordedEntity recordedEntity = recordedEntities.values()
                .stream()
                .filter(e -> e.getFakeEntityId() == entityId)
                .findFirst()
                .orElse(null);
        if (recordedEntity instanceof RecordedPlayer rp) {
            rp.openInventoryForViewer(viewer);
            event.setCancelled(true);
        }
    }

    public Player getViewer() {
        return viewer;
    }

    public ReplayInventoryUI getInventoryUI() {
        return inventoryUI;
    }
}
