# BetterReplay API Documentation

BetterReplay exposes a public API that other plugins can use to start/stop recordings, manage replays, and react to lifecycle events.

## Table of Contents

- [Getting the API Instance](#getting-the-api-instance)
  - [Hard Dependency](#hard-dependency)
  - [Soft Dependency](#soft-dependency)
- [Build Tool Setup](#build-tool-setup)
  - [Maven](#maven)
  - [Gradle (Groovy DSL)](#gradle-groovy-dsl)
  - [Gradle (Kotlin DSL)](#gradle-kotlin-dsl)
- [Replay Export Queries](#replay-export-queries)
- [ReplayManager Methods](#replaymanager-methods)
  - [startRecording](#startrecording)
  - [stopRecording](#stoprecording)
  - [getActiveRecordings](#getactiverecordings)
  - [startReplay](#startreplay)
  - [stopReplay](#stopreplay)
  - [getActiveReplays](#getactivereplays)
  - [listSavedReplays](#listsavedreplays)
    - [listSavedReplaySummaries](#listsavedreplaysummaries)
  - [deleteSavedReplay](#deletesavedreplay)
    - [protectSavedReplay](#protectsavedreplay)
    - [unprotectSavedReplay](#unprotectsavedreplay)
  - [getSavedReplayFile](#getsavedreplayfile)
- [Events](#events)
  - [RecordingStartEvent](#recordingstartevent)
  - [RecordingStopEvent](#recordingstopevent)
  - [RecordingSaveEvent](#recordingsaveevent)
  - [ReplayStartEvent](#replaystartevent)
  - [ReplayStopEvent](#replaystopevent)
- [Full Example Plugin](#full-example-plugin)

---

## Getting the API Instance

All API access starts through `ReplayAPI.get()`, which returns the `ReplayManager` instance. BetterReplay must be loaded before your plugin accesses the API.

### Hard Dependency

If your plugin **requires** BetterReplay to function, add it as a hard dependency in your `plugin.yml`:

```yaml
depend: [BetterReplay]
```

Then access the API directly:

```java
import me.justindevb.replay.api.ReplayAPI;
import me.justindevb.replay.api.ReplayManager;

ReplayManager manager = ReplayAPI.get();
```

### Soft Dependency

If BetterReplay integration is optional, use `softdepend` instead:

```yaml
softdepend: [BetterReplay]
```

Then check for the plugin before accessing the API:

```java
import me.justindevb.replay.api.ReplayAPI;
import me.justindevb.replay.api.ReplayManager;
import org.bukkit.Bukkit;

public class MyPlugin extends JavaPlugin {

    private ReplayManager replayManager;

    @Override
    public void onEnable() {
        if (Bukkit.getPluginManager().getPlugin("BetterReplay") != null) {
            replayManager = ReplayAPI.get();
            getLogger().info("BetterReplay integration enabled.");
        } else {
            getLogger().info("BetterReplay not found, replay features disabled.");
        }
    }

    public boolean isReplayAvailable() {
        return replayManager != null;
    }

    public ReplayManager getReplayManager() {
        return replayManager;
    }
}
```

> **Tip:** Guard all BetterReplay API calls behind an `isReplayAvailable()` check to avoid `NoClassDefFoundError` if the plugin isn't installed.

## Build Tool Setup

> **Note:** BetterReplay is not currently published to Maven Central. You will need to build from source and install it to your local Maven repository (`mvn install`), or use a repository manager that hosts it.

### Maven

Add the following to your `pom.xml`:

```xml
<dependency>
    <groupId>me.justindevb</groupId>
    <artifactId>BetterReplay</artifactId>
    <version>1.4.0</version>
    <scope>provided</scope>
</dependency>
```

### Gradle (Groovy DSL)

```groovy
dependencies {
    compileOnly 'me.justindevb:BetterReplay:1.4.0'
}
```

### Gradle (Kotlin DSL)

```kotlin
dependencies {
    compileOnly("me.justindevb:BetterReplay:1.4.0")
}
```

---

## Replay Export Queries

Filtered replay export uses `ReplayExportQuery`.

```java
ReplayExportQuery query = new ReplayExportQuery("Steve", 200, 400);
```

| Field | Type | Description |
|---|---|---|
| `player` | `String` | Player name or UUID to keep. Use `null`, blank, or `all` for all players |
| `startTick` | `Integer` | Inclusive export start tick, or `null` for the beginning |
| `endTick` | `Integer` | Inclusive export end tick, or `null` for the end |

`ReplayExportQuery.all()` exports the full replay without filters.

---

## ReplayManager Methods

### startRecording

Starts recording a new session that captures player and nearby entity activity.

```java
boolean startRecording(String name, Collection<Player> players, int durationSeconds)
```

| Parameter | Type | Description |
|---|---|---|
| `name` | `String` | Unique name for this recording session |
| `players` | `Collection<Player>` | The players to record |
| `durationSeconds` | `int` | Duration in seconds. Use `-1` for infinite (manual stop) |

Recording names must be 1-64 characters long and may not contain control characters or `\ / : * ? " < > | §`.

**Example:**

```java
ReplayManager manager = ReplayAPI.get();

// Record two players for 5 minutes
List<Player> targets = List.of(player1, player2);
manager.startRecording("pvp-match-42", targets, 300);
```

```java
// Record a single player indefinitely until manually stopped
manager.startRecording("surveillance", List.of(suspect), -1);
```

---

### stopRecording

Stops a running recording session.

```java
boolean stopRecording(String name, boolean save)
```

| Parameter | Type | Description |
|---|---|---|
| `name` | `String` | The session name used when starting |
| `save` | `boolean` | `true` to save the recording, `false` to discard it |

**Returns:** `true` if the session was found and stopped, `false` otherwise.

**Example:**

```java
ReplayManager manager = ReplayAPI.get();

// Stop and save
boolean saved = manager.stopRecording("pvp-match-42", true);
if (saved) {
    player.sendMessage("Recording saved!");
}

// Stop and discard
manager.stopRecording("surveillance", false);
```

---

### getActiveRecordings

Returns all currently running recording session names.

```java
Collection<?> getActiveRecordings()
```

**Returns:** A collection of active recording session identifiers.

**Example:**

```java
ReplayManager manager = ReplayAPI.get();

Collection<?> active = manager.getActiveRecordings();
player.sendMessage("Active recordings: " + active.size());
for (Object session : active) {
    player.sendMessage(" - " + session.toString());
}
```

---

### startReplay

Starts playing back a saved recording for a viewer. This is an asynchronous operation that loads the replay data and then begins playback on the main thread.

```java
CompletableFuture<Optional<ReplaySession>> startReplay(String replayName, Player viewer)
```

| Parameter | Type | Description |
|---|---|---|
| `replayName` | `String` | Name of the saved replay to play |
| `viewer` | `Player` | The player who will watch the replay |

Replay names must be 1-64 characters long and may not contain control characters or `\ / : * ? " < > | §`.

**Returns:** A `CompletableFuture` containing an `Optional<ReplaySession>`. The optional is empty if the replay was not found, was empty/corrupted, the name was invalid, or if the parameters were null.

If the recording requires a newer BetterReplay version, the optional is empty and the viewer sees the required and running versions. This applies to both file and MySQL storage.

**Example:**

```java
ReplayManager manager = ReplayAPI.get();

manager.startReplay("pvp-match-42", viewer).thenAccept(optSession -> {
    if (optSession.isPresent()) {
        ReplaySession session = optSession.get();
        viewer.sendMessage("Replay started!");
    } else {
        viewer.sendMessage("Could not start replay.");
    }
});
```

---

### stopReplay

Stops an active replay session.

```java
boolean stopReplay(Object replaySession)
```

| Parameter | Type | Description |
|---|---|---|
| `replaySession` | `Object` | The `ReplaySession` instance to stop |

**Returns:** `true` if the session was a valid `ReplaySession` and was stopped, `false` otherwise.

**Example:**

```java
ReplayManager manager = ReplayAPI.get();

manager.startReplay("pvp-match-42", viewer).thenAccept(optSession -> {
    optSession.ifPresent(session -> {
        // Stop the replay after some condition
        boolean stopped = manager.stopReplay(session);
    });
});
```

---

### getActiveReplays

Returns all currently active replay sessions.

```java
Collection<?> getActiveReplays()
```

**Returns:** A collection of active `ReplaySession` objects.

**Example:**

```java
ReplayManager manager = ReplayAPI.get();

Collection<?> replays = manager.getActiveReplays();
player.sendMessage("Active replays: " + replays.size());
```

---

### listSavedReplays

Lists the names of all saved replays. Results are served from a shared 5-second replay-list cache when fresh; stale reads refresh from the active storage backend and update the cache.

```java
CompletableFuture<List<String>> listSavedReplays()
```

**Returns:** A `CompletableFuture` containing a list of replay names.

**Example:**

```java
ReplayManager manager = ReplayAPI.get();

manager.listSavedReplays().thenAccept(names -> {
    player.sendMessage("Saved replays (" + names.size() + "):");
    for (String name : names) {
        player.sendMessage(" - " + name);
    }
});
```

---

### listSavedReplaySummaries

Lists replay metadata for administrative, retention, and protection-aware workflows. Results are served from a shared 5-second replay-list cache when fresh; stale reads refresh from the active storage backend and update the cache.

```java
CompletableFuture<List<ReplaySummary>> listSavedReplaySummaries()
```

Each `ReplaySummary` contains:

| Field | Type | Description |
|---|---|---|
| `name` | `String` | Replay name |
| `createdAt` | `Instant` | Replay creation timestamp |
| `sizeBytes` | `long` | Stored replay size |
| `protectedFromDeletion` | `boolean` | Whether delete and retention flows must skip it |
| `protectedAt` | `Instant` | When protection was last enabled |
| `protectedBy` | `String` | Who enabled protection |
| `storageType` | `ReplayStorageType` | Active backing store |

**Example:**

```java
ReplayManager manager = ReplayAPI.get();

manager.listSavedReplaySummaries().thenAccept(summaries -> {
    for (ReplaySummary summary : summaries) {
        player.sendMessage(summary.name() + " protected=" + summary.protectedFromDeletion());
    }
});
```

---

### deleteSavedReplay

Deletes a saved replay from storage.

```java
CompletableFuture<ReplayDeleteResult> deleteSavedReplay(String name)
```

| Parameter | Type | Description |
|---|---|---|
| `name` | `String` | The name of the replay to delete |

Replay names must be 1-64 characters long and may not contain control characters or `\ / : * ? " < > | §`.

**Returns:** A `CompletableFuture<ReplayDeleteResult>`.

Possible results:

| Result | Meaning |
|---|---|
| `DELETED` | Replay was deleted |
| `PROTECTED` | Replay is protected from deletion |
| `NOT_FOUND` | Replay does not exist |

**Migration note:** Older plugin versions returned `CompletableFuture<Boolean>`. Update integrations to branch on `ReplayDeleteResult` instead of treating every `false` outcome the same.

**Example:**

```java
ReplayManager manager = ReplayAPI.get();

manager.deleteSavedReplay("pvp-match-42").thenAccept(result -> {
    switch (result) {
        case DELETED -> player.sendMessage("Replay deleted.");
        case PROTECTED -> player.sendMessage("Replay is protected.");
        case NOT_FOUND -> player.sendMessage("Replay not found.");
    }
});
```

---

### protectSavedReplay

Marks a saved replay as protected from both manual deletion and retention cleanup.

```java
CompletableFuture<ReplayProtectionResult> protectSavedReplay(String name, String protectedBy)
```

| Parameter | Type | Description |
|---|---|---|
| `name` | `String` | The replay to protect |
| `protectedBy` | `String` | Audit value describing who enabled protection |

Replay names must be 1-64 characters long and may not contain control characters or `\ / : * ? " < > | §`.

**Returns:** A `CompletableFuture<ReplayProtectionResult>`.

Possible results:

| Result | Meaning |
|---|---|
| `UPDATED` | Protection was enabled |
| `ALREADY_PROTECTED` | Replay was already protected |
| `NOT_FOUND` | Replay does not exist |

**Example:**

```java
ReplayManager manager = ReplayAPI.get();

manager.protectSavedReplay("pvp-match-42", player.getName()).thenAccept(result -> {
    if (result == ReplayProtectionResult.UPDATED) {
        player.sendMessage("Replay protected.");
    }
});
```

---

### unprotectSavedReplay

Removes deletion protection from a saved replay while preserving the last protection audit metadata.

```java
CompletableFuture<ReplayProtectionResult> unprotectSavedReplay(String name)
```

| Parameter | Type | Description |
|---|---|---|
| `name` | `String` | The replay to unprotect |

Replay names must be 1-64 characters long and may not contain control characters or `\ / : * ? " < > | §`.

**Returns:** A `CompletableFuture<ReplayProtectionResult>`.

Possible results:

| Result | Meaning |
|---|---|
| `UPDATED` | Protection was removed |
| `ALREADY_UNPROTECTED` | Replay was already unprotected |
| `NOT_FOUND` | Replay does not exist |

**Example:**

```java
ReplayManager manager = ReplayAPI.get();

manager.unprotectSavedReplay("pvp-match-42").thenAccept(result -> {
    if (result == ReplayProtectionResult.UPDATED) {
        player.sendMessage("Replay unprotected.");
    }
});
```

---

### getSavedReplayFile

Gets the replay data file on disk, or exports a filtered binary archive when a query is supplied.

```java
CompletableFuture<Optional<File>> getSavedReplayFile(String name)
CompletableFuture<Optional<File>> getSavedReplayFile(String name, ReplayExportQuery query)
```

| Parameter | Type | Description |
|---|---|---|
| `name` | `String` | The name of the replay |
| `query` | `ReplayExportQuery` | Optional export filters for player and tick range |

Replay names must be 1-64 characters long and may not contain control characters or `\ / : * ? " < > | §`.

**Returns:** A `CompletableFuture` containing an `Optional<File>`. Empty if the file doesn't exist or the replay name is invalid. Filtered exports are written as temporary `.br` archives.

**Example:**

```java
ReplayManager manager = ReplayAPI.get();

manager.getSavedReplayFile("pvp-match-42").thenAccept(optFile -> {
    optFile.ifPresent(file -> {
        player.sendMessage("Replay file: " + file.getAbsolutePath());
        player.sendMessage("Size: " + (file.length() / 1024) + " KB");
    });
});

ReplayExportQuery query = new ReplayExportQuery("Steve", 200, 400);
manager.getSavedReplayFile("pvp-match-42", query).thenAccept(optFile -> {
    optFile.ifPresent(file -> player.sendMessage("Filtered replay file: " + file.getAbsolutePath()));
});
```

---

## Events

BetterReplay fires Bukkit events at key points in the recording and replay lifecycle. Register listeners for these in your plugin as you would any Bukkit event.

All events are in the `me.justindevb.replay.api.events` package.

### RecordingStartEvent

Fired when a recording session starts.

| Method | Return Type | Description |
|---|---|---|
| `getRecordingName()` | `String` | The name of the recording |
| `getTargets()` | `Collection<Player>` | The players being recorded |
| `getSession()` | `RecordingSession` | The recording session object |
| `getDurationSeconds()` | `int` | Configured duration (-1 for infinite) |

**Example:**

```java
@EventHandler
public void onRecordingStart(RecordingStartEvent event) {
    String name = event.getRecordingName();
    int playerCount = event.getTargets().size();
    int duration = event.getDurationSeconds();

    Bukkit.getLogger().info("Recording '" + name + "' started with "
            + playerCount + " player(s), duration: "
            + (duration == -1 ? "infinite" : duration + "s"));
}
```

---

### RecordingStopEvent

Fired when a recording session stops.

| Method | Return Type | Description |
|---|---|---|
| `getSession()` | `RecordingSession` | The recording session that stopped |

**Example:**

```java
@EventHandler
public void onRecordingStop(RecordingStopEvent event) {
    RecordingSession session = event.getSession();
    Bukkit.getLogger().info("A recording session has stopped.");
}
```

---

### RecordingSaveEvent

Fired when a recording is about to be saved. This event is **cancellable** — cancelling it prevents the save.

| Method | Return Type | Description |
|---|---|---|
| `getSession()` | `RecordingSession` | The recording session being saved |
| `isCancelled()` | `boolean` | Whether the event has been cancelled |
| `setCancelled(boolean)` | `void` | Cancel or un-cancel the save |

**Example:**

```java
@EventHandler
public void onRecordingSave(RecordingSaveEvent event) {
    // Conditionally prevent saving
    if (shouldBlockSave()) {
        event.setCancelled(true);
        Bukkit.getLogger().info("Recording save was blocked.");
        return;
    }

    Bukkit.getLogger().info("Recording is being saved.");
}
```

---

### ReplayStartEvent

Fired when a replay playback begins for a viewer.

| Method | Return Type | Description |
|---|---|---|
| `getViewer()` | `Player` | The player watching the replay |
| `getSession()` | `ReplaySession` | The replay session |

**Example:**

```java
@EventHandler
public void onReplayStart(ReplayStartEvent event) {
    Player viewer = event.getViewer();
    viewer.sendMessage("§aReplay playback has started!");
}
```

---

### ReplayStopEvent

Fired when a replay playback ends.

| Method | Return Type | Description |
|---|---|---|
| `getViewer()` | `Player` | The player who was watching |
| `getSession()` | `ReplaySession` | The replay session that ended |

**Example:**

```java
@EventHandler
public void onReplayStop(ReplayStopEvent event) {
    Player viewer = event.getViewer();
    viewer.sendMessage("§eReplay playback has ended.");
}
```

---

## Full Example Plugin

A complete example plugin that uses the BetterReplay API to record PvP matches and manage replays:

```java
package com.example.replayintegration;

import me.justindevb.replay.api.ReplayAPI;
import me.justindevb.replay.api.ReplayManager;
import me.justindevb.replay.api.events.*;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.List;

public class ReplayIntegration extends JavaPlugin implements Listener {

    @Override
    public void onEnable() {
        Bukkit.getPluginManager().registerEvents(this, this);

        // Start a recording via the API
        ReplayManager manager = ReplayAPI.get();

        // Example: record all online players for 10 minutes
        List<Player> online = List.copyOf(Bukkit.getOnlinePlayers());
        if (!online.isEmpty()) {
            manager.startRecording("auto-record", online, 600);
        }
    }

    @Override
    public void onDisable() {
        ReplayManager manager = ReplayAPI.get();
        manager.stopRecording("auto-record", true);
    }

    @EventHandler
    public void onRecordingStart(RecordingStartEvent event) {
        getLogger().info("Recording started: " + event.getRecordingName());
    }

    @EventHandler
    public void onRecordingStop(RecordingStopEvent event) {
        getLogger().info("Recording stopped.");
    }

    @EventHandler
    public void onRecordingSave(RecordingSaveEvent event) {
        getLogger().info("Recording saved.");
    }

    @EventHandler
    public void onReplayStart(ReplayStartEvent event) {
        getLogger().info(event.getViewer().getName() + " started watching a replay.");
    }

    @EventHandler
    public void onReplayStop(ReplayStopEvent event) {
        getLogger().info(event.getViewer().getName() + " stopped watching a replay.");
    }
}
```

With a `plugin.yml` for this example plugin:

```yaml
name: ReplayIntegration
version: 1.0.0
main: com.example.replayintegration.ReplayIntegration
api-version: '1.21'
depend: [BetterReplay]
```
