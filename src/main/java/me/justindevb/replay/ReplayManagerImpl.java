package me.justindevb.replay;

import me.justindevb.replay.api.ReplayExportQuery;
import me.justindevb.replay.api.ReplayManager;
import me.justindevb.replay.storage.ReplayDeleteResult;
import me.justindevb.replay.storage.ReplayProtectionResult;
import me.justindevb.replay.storage.ReplaySummary;
import me.justindevb.replay.storage.ReplayStorage;
import me.justindevb.replay.util.ReplayCache;
import me.justindevb.replay.util.ReplayMessages;
import me.justindevb.replay.util.ReplayNames;
import me.justindevb.replay.util.VersionUtil;
import org.bukkit.entity.Player;

import java.io.File;
import java.time.Instant;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Level;

public class ReplayManagerImpl implements ReplayManager {

    private static final long REPLAY_LIST_CACHE_TTL_MILLIS = 5_000L;

    private final Replay replay;
    private final RecorderManager recorderManager;

    public ReplayManagerImpl(Replay replay, RecorderManager recorderManager) {
        this.replay = replay;
        this.recorderManager = recorderManager;
    }

    @Override
    public boolean startRecording(String name, Collection<Player> players, int durationSeconds) {
        if (!ReplayNames.isValidRecordingName(name)) {
            return false;
        }
        return recorderManager.startSession(name, players, durationSeconds);
    }

    @Override
    public boolean stopRecording(String name, boolean save) {
        if (!ReplayNames.isValidRecordingName(name)) {
            return false;
        }

        boolean stopped = recorderManager.stopSession(name, save);

        if (stopped && save) {
            ReplayStorage storage = replay.getReplayStorage();
            if (storage == null) {
                replay.getLogger().warning("Storage is not initialized yet; skipping replay list refresh.");
                return stopped;
            }

            refreshReplayNames(storage).exceptionally(ex -> {
                replay.getLogger().log(Level.SEVERE, "Failed to refresh replay cache", ex);
                return null;
            });
        }

        return stopped;
    }


    @Override
    public Collection<String> getActiveRecordings() {
        return recorderManager.getActiveSessions().keySet();
    }

    @Override
    public CompletableFuture<Optional<ReplaySession>> startReplay(String replayName, Player viewer) {
        if (viewer == null || replayName == null || replayName.isEmpty()) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        Optional<String> invalidName = ReplayNames.validateReplayName(replayName);
        if (invalidName.isPresent()) {
        	runForPlayer(viewer,(() -> ReplayMessages.send(viewer, "§c" + invalidName.get())));
            return CompletableFuture.completedFuture(Optional.empty());
        }

        return replay.getReplayStorage().replayExists(replayName)
                .thenCompose(exists -> {
                    if (!exists) {
                    	runForPlayer(viewer,(() -> ReplayMessages.send(viewer, "§cReplay not found: " + replayName)));
                        return CompletableFuture.completedFuture(Optional.<ReplaySession>empty());
                    }

                    return replay.getReplayStorage().loadReplayData(replayName)
                            .thenApply(replayData -> {
                                if (replayData == null || replayData.timeline().isEmpty()) {
                                	runForPlayer(viewer,(() -> ReplayMessages.send(viewer, "§cReplay is empty or corrupted: " + replayName)));
                                    return Optional.<ReplaySession>empty();
                                }

                                ReplaySession session = new ReplaySession(replayData, viewer, replay);

                                runForPlayer(viewer,(session::start));

                                return Optional.of(session);
                            });
                })
                .exceptionally(ex -> {
                    var mismatch = findVersionMismatch(ex);
                    if (mismatch != null) {
                        runForPlayer(viewer, () -> ReplayMessages.send(viewer, "§cThis recording requires BetterReplay v"
                                + mismatch.getRequiredVersion() + "+. You are running v"
                                + mismatch.getRunningVersion() + "."));
                    } else {
                        replay.getLogger().log(Level.SEVERE, "Failed to start replay: " + replayName, ex);
                        runForPlayer(viewer, () -> ReplayMessages.send(viewer, "§cFailed to start replay: " + replayName));
                    }
                    return Optional.empty();
                });
    }

    private static VersionUtil.ReplayVersionMismatchException findVersionMismatch(Throwable failure) {
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable cause = failure; cause != null && visited.add(cause); cause = cause.getCause()) {
            if (cause instanceof VersionUtil.ReplayVersionMismatchException mismatch) {
                return mismatch;
            }
        }
        return null;
    }

    private void runForPlayer(Player player, Runnable task) {
        if (player == null || task == null) return;

        if (replay.getFoliaLib() != null) {
            replay.getFoliaLib().getScheduler().runAtEntity(
                    player,
                    ignored -> task.run()
            );
            return;
        }

        task.run();
    }

    @Override
    public boolean stopReplay(Object replaySession) {
        if (!(replaySession instanceof ReplaySession session))
            return false;

        session.stop();
        return true;
    }

    @Override
    public Collection<?> getActiveReplays() {
        return ReplayRegistry.getActiveSessions();
    }

    @Override
    public CompletableFuture<List<String>> listSavedReplays() {
        ReplayStorage storage = replay.getReplayStorage();
        if (storage == null) {
            return CompletableFuture.completedFuture(List.of());
        }
        ReplayCache cache = replay.getReplayCache();
        if (cache.hasFreshReplays(REPLAY_LIST_CACHE_TTL_MILLIS)) {
            return CompletableFuture.completedFuture(cache.getReplays());
        }
        return refreshReplayNames(storage);
    }

    @Override
    public CompletableFuture<List<ReplaySummary>> listSavedReplaySummaries() {
        ReplayStorage storage = replay.getReplayStorage();
        if (storage == null) {
            return CompletableFuture.completedFuture(List.of());
        }
        ReplayCache cache = replay.getReplayCache();
        if (cache.hasFreshReplaySummaries(REPLAY_LIST_CACHE_TTL_MILLIS)) {
            return CompletableFuture.completedFuture(cache.getReplaySummaries());
        }
        return refreshReplaySummaries(storage);
    }

    @Override
    public CompletableFuture<ReplayDeleteResult> deleteSavedReplay(String name) {
        if (!ReplayNames.isValidReplayName(name)) {
            return CompletableFuture.completedFuture(ReplayDeleteResult.NOT_FOUND);
        }

        ReplayStorage storage = replay.getReplayStorage();
        if (storage == null) {
            return CompletableFuture.completedFuture(ReplayDeleteResult.NOT_FOUND);
        }

        return storage.deleteReplay(name)
                .thenCompose(result -> {
                    if (result != ReplayDeleteResult.DELETED) {
                        return CompletableFuture.completedFuture(result);
                    }
                    return refreshReplayNames(storage)
                            .thenApply(names -> {
                                return result;
                            });
                })
                .exceptionally(ex -> {
                    replay.getLogger().log(Level.SEVERE, "Failed to delete replay: " + name, ex);
                    return ReplayDeleteResult.NOT_FOUND;
                });
    }

    @Override
    public CompletableFuture<ReplayProtectionResult> protectSavedReplay(String name, String protectedBy) {
        if (!ReplayNames.isValidReplayName(name) || protectedBy == null || protectedBy.isBlank()) {
            return CompletableFuture.completedFuture(ReplayProtectionResult.NOT_FOUND);
        }

        ReplayStorage storage = replay.getReplayStorage();
        if (storage == null) {
            return CompletableFuture.completedFuture(ReplayProtectionResult.NOT_FOUND);
        }

        return storage.protectReplay(name, Instant.now(), protectedBy)
                .thenCompose(result -> refreshReplaySummariesAfterProtectionChange(storage, result))
                .exceptionally(ex -> {
                    replay.getLogger().log(Level.SEVERE, "Failed to protect replay: " + name, ex);
                    return ReplayProtectionResult.NOT_FOUND;
                });
    }

    @Override
    public CompletableFuture<ReplayProtectionResult> unprotectSavedReplay(String name) {
        if (!ReplayNames.isValidReplayName(name)) {
            return CompletableFuture.completedFuture(ReplayProtectionResult.NOT_FOUND);
        }

        ReplayStorage storage = replay.getReplayStorage();
        if (storage == null) {
            return CompletableFuture.completedFuture(ReplayProtectionResult.NOT_FOUND);
        }

        return storage.unprotectReplay(name)
                .thenCompose(result -> refreshReplaySummariesAfterProtectionChange(storage, result))
                .exceptionally(ex -> {
                    replay.getLogger().log(Level.SEVERE, "Failed to unprotect replay: " + name, ex);
                    return ReplayProtectionResult.NOT_FOUND;
                });
    }

    @Override
    public List<String> getCachedReplayNames() {
        ReplayCache cache = replay.getReplayCache();
        ReplayStorage storage = replay.getReplayStorage();
        if (storage != null && !cache.hasFreshReplays(REPLAY_LIST_CACHE_TTL_MILLIS)) {
            refreshReplayNames(storage).exceptionally(ex -> {
                replay.getLogger().log(Level.WARNING, "Failed to refresh replay cache for tab completion", ex);
                return null;
            });
        }
        return cache.getReplays();
    }

    private CompletableFuture<List<String>> refreshReplayNames(ReplayStorage storage) {
        return storage.listReplays().thenApply(names -> {
            replay.getReplayCache().setReplays(names);
            return names;
        });
    }

    private CompletableFuture<List<ReplaySummary>> refreshReplaySummaries(ReplayStorage storage) {
        return storage.listReplaySummaries().thenApply(summaries -> {
            replay.getReplayCache().setReplaySummaries(summaries);
            return summaries;
        });
    }

    private CompletableFuture<ReplayProtectionResult> refreshReplaySummariesAfterProtectionChange(
            ReplayStorage storage,
            ReplayProtectionResult result
    ) {
        if (result != ReplayProtectionResult.UPDATED) {
            return CompletableFuture.completedFuture(result);
        }
        return refreshReplaySummaries(storage)
                .handle((ignored, ex) -> {
                    if (ex != null) {
                        replay.getLogger().log(Level.WARNING, "Failed to refresh replay summary cache", ex);
                    }
                    return result;
                });
    }

    @Override
    public CompletableFuture<Optional<File>> getSavedReplayFile(String name) {
        if (!ReplayNames.isValidReplayName(name)) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        return replay.getReplayStorage().getReplayFile(name)
                .thenApply(file -> {
                    if (file == null || !file.exists()) {
                        return Optional.<File>empty();
                    }
                    return Optional.of(file);
                })
                .exceptionally(ex -> {
                    replay.getLogger().log(java.util.logging.Level.SEVERE, "Failed to get replay file: " + name, ex);
                    return Optional.empty();
                });
    }

    @Override
    public CompletableFuture<Optional<File>> getSavedReplayFile(String name, ReplayExportQuery query) {
        if (!ReplayNames.isValidReplayName(name)) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        return replay.getReplayStorage().getReplayFile(name, query)
                .thenApply(file -> {
                    if (file == null || !file.exists()) {
                        return Optional.<File>empty();
                    }
                    return Optional.of(file);
                })
                .exceptionally(ex -> {
                    replay.getLogger().log(java.util.logging.Level.SEVERE, "Failed to export replay file: " + name, ex);
                    return Optional.empty();
                });
    }
}
