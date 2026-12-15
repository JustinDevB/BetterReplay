package me.justindevb.replay.storage;

import com.tcoded.folialib.FoliaLib;
import com.tcoded.folialib.impl.PlatformScheduler;
import com.tcoded.folialib.wrapper.task.WrappedTask;
import io.papermc.paper.plugin.configuration.PluginMeta;
import me.justindevb.replay.Replay;
import me.justindevb.replay.api.ReplayExportQuery;
import me.justindevb.replay.chunk.CapturedChunkBaseline;
import me.justindevb.replay.chunk.ChunkCoordinate;
import me.justindevb.replay.debug.ReplayDumpQuery;
import me.justindevb.replay.recording.TimelineEvent;
import me.justindevb.replay.storage.binary.BinaryReplayReadLimits;
import me.justindevb.replay.storage.binary.BinaryReplayStorageCodec;
import me.justindevb.replay.storage.binary.BinaryChunkTempRegionFileWriter;
import me.justindevb.replay.util.VersionUtil;
import org.bukkit.configuration.file.FileConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import javax.sql.DataSource;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class MySQLReplayStorageTest {

    @Mock private DataSource dataSource;
    @Mock private Connection connection;
    @Mock private Statement statement;
    @Mock private PreparedStatement saveStatement;
    @Mock private PreparedStatement selectStatement;
    @Mock private PreparedStatement showColumnsStatement;
    @Mock private PreparedStatement protectionStateStatement;
    @Mock private PreparedStatement protectStatement;
    @Mock private PreparedStatement unprotectStatement;
    @Mock private PreparedStatement deleteStatement;
    @Mock private PreparedStatement summaryStatement;
    @Mock private ResultSet selectResultSet;
    @Mock private ResultSet showColumnsResultSet;
    @Mock private ResultSet protectionStateResultSet;
    @Mock private ResultSet summaryResultSet;
    @Mock private Replay plugin;
    @Mock private FileConfiguration config;
    @Mock private PluginMeta pluginMeta;
    @Mock private FoliaLib foliaLib;
    @Mock private PlatformScheduler scheduler;

    @TempDir
    File tempDir;

    private MySQLReplayStorage storage;
    private byte[] storedBytes;

    @BeforeEach
    void setUp() throws Exception {
        when(plugin.getDataFolder()).thenReturn(tempDir);
        when(plugin.getPluginMeta()).thenReturn(pluginMeta);
        when(pluginMeta.getVersion()).thenReturn(VersionUtil.MIN_RECORDING_VERSION);
        when(plugin.getFoliaLib()).thenReturn(foliaLib);
        when(foliaLib.getScheduler()).thenReturn(scheduler);
        when(plugin.getLogger()).thenReturn(Logger.getLogger("MySQLReplayStorageTest"));

        doAnswer(invocation -> {
            java.util.function.Consumer<WrappedTask> consumer = invocation.getArgument(0);
            WrappedTask task = mock(WrappedTask.class);
            consumer.accept(task);
            return CompletableFuture.completedFuture(null);
        }).when(scheduler).runAsync(any());

        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.createStatement()).thenReturn(statement);
        when(connection.prepareStatement(anyString())).thenAnswer(invocation -> {
            String sql = invocation.getArgument(0, String.class).trim();
            if (sql.startsWith("INSERT INTO replays")) {
                return saveStatement;
            }
            if (sql.startsWith("SELECT data FROM replays WHERE name=?")
                    || (sql.contains("FROM replays WHERE name=?") && sql.contains(" AS data"))) {
                return selectStatement;
            }
            if (sql.startsWith("SHOW COLUMNS FROM replays LIKE ?")) {
                return showColumnsStatement;
            }
            if (sql.startsWith("SELECT is_protected FROM replays WHERE name=?")) {
                return protectionStateStatement;
            }
            if (sql.startsWith("UPDATE replays SET is_protected = TRUE")) {
                return protectStatement;
            }
            if (sql.startsWith("UPDATE replays SET is_protected = FALSE")) {
                return unprotectStatement;
            }
            if (sql.startsWith("DELETE FROM replays WHERE name=?")) {
                return deleteStatement;
            }
            if (sql.startsWith("SELECT name, created_at, OCTET_LENGTH(data) AS data_size, is_protected")) {
                return summaryStatement;
            }
            return mock(PreparedStatement.class);
        });

        when(selectStatement.executeQuery()).thenReturn(selectResultSet);
        when(showColumnsStatement.executeQuery()).thenReturn(showColumnsResultSet);
        when(protectionStateStatement.executeQuery()).thenReturn(protectionStateResultSet);
        when(summaryStatement.executeQuery()).thenReturn(summaryResultSet);
        when(showColumnsResultSet.next()).thenReturn(false);
        when(saveStatement.executeUpdate()).thenAnswer(invocation -> {
            return 1;
        });
        when(protectStatement.executeUpdate()).thenReturn(1);
        when(unprotectStatement.executeUpdate()).thenReturn(1);
        when(deleteStatement.executeUpdate()).thenReturn(1);
        storage = new MySQLReplayStorage(dataSource, plugin);
    }

    @Test
    void initCreatesOrWidensReplayBlobColumn() throws Exception {
        verify(statement, atLeastOnce()).executeUpdate(contains("CREATE TABLE IF NOT EXISTS replays"));
        verify(statement).executeUpdate("ALTER TABLE replays ADD COLUMN is_protected BOOLEAN NOT NULL DEFAULT FALSE");
        verify(statement).executeUpdate("ALTER TABLE replays ADD COLUMN protected_at TIMESTAMP NULL");
        verify(statement).executeUpdate("ALTER TABLE replays ADD COLUMN protected_by VARCHAR(64) NULL");
        verify(statement).executeUpdate("ALTER TABLE replays MODIFY COLUMN data LONGBLOB NOT NULL");
    }

    @Test
    void saveReplayStoresBinaryArchiveAndLoadReplayReadsItBack() throws Exception {
        List<TimelineEvent> timeline = sampleTimeline();

        storage.saveReplay("binary", timeline).get();

        ArgumentCaptor<byte[]> dataCaptor = ArgumentCaptor.forClass(byte[].class);
        verify(saveStatement).setBytes(org.mockito.ArgumentMatchers.eq(2), dataCaptor.capture());
        storedBytes = dataCaptor.getValue();
        assertTrue(new BinaryReplayStorageCodec().canDecode("binary", storedBytes));

        when(selectResultSet.next()).thenReturn(true);
        givenReplayData(storedBytes);

        List<TimelineEvent> loaded = storage.loadReplay("binary").get();

        assertNotNull(loaded);
        assertEquals(3, loaded.size());
    }

    @Test
    void saveReplay_refreshesCreatedAtWhenReplacingExistingReplay() throws Exception {
        storage.saveReplay("binary", sampleTimeline()).get();

        verify(connection).prepareStatement(contains(
                "ON DUPLICATE KEY UPDATE data = VALUES(data), created_at = CURRENT_TIMESTAMP"));
    }

    @Test
    void saveReplay_withInvalidReplayName_failsFast() {
        java.util.concurrent.CompletionException thrown = assertThrows(java.util.concurrent.CompletionException.class,
                () -> storage.saveReplay("bad/name", sampleTimeline()).join());

        assertTrue(thrown.getCause() instanceof IllegalArgumentException);
        assertEquals("Replay names may not contain any of \\ / : * ? \" < > | or §", thrown.getCause().getMessage());
    }

    @Test
    void saveReplay_withChunkArtifacts_roundTripsChunkPlaybackData() throws Exception {
        try (BinaryChunkTempRegionFileWriter writer = new BinaryChunkTempRegionFileWriter(tempDir.toPath().resolve("chunk-artifacts"))) {
            writer.append(new CapturedChunkBaseline(new ChunkCoordinate("world", 0, 0), new byte[] { 'B', 'R', 'C', 'S', 1 }));
            storage.saveReplay("binary-chunks", new ReplaySaveRequest(sampleTimeline(), 1_700_000_000_000L, writer.snapshotArtifacts())).get();
        }

        ArgumentCaptor<byte[]> dataCaptor = ArgumentCaptor.forClass(byte[].class);
        verify(saveStatement).setBytes(org.mockito.ArgumentMatchers.eq(2), dataCaptor.capture());
        storedBytes = dataCaptor.getValue();
        when(selectResultSet.next()).thenReturn(true);
        givenReplayData(storedBytes);

        ReplayPlaybackData replayData = storage.loadReplayData("binary-chunks").get();

        assertNotNull(replayData);
        assertEquals(3, replayData.timeline().size());
        assertTrue(replayData.chunkData().hasChunkData());
        assertTrue(replayData.chunkData().regionEntries().containsKey("chunks/world/r.0.0.brregion"));
    }

    @Test
    void saveReplay_whenMySqlPacketIsTooLarge_throwsFriendlyLimitException() throws Exception {
        when(saveStatement.executeUpdate()).thenThrow(new SQLException(
                "Packet for query is too large (17,704,403 > 16,777,216). You can change this value on the server by setting the 'max_allowed_packet' variable."));

        java.util.concurrent.CompletionException thrown = assertThrows(java.util.concurrent.CompletionException.class,
                () -> storage.saveReplay("oversized", sampleTimeline()).join());

        assertTrue(thrown.getCause() instanceof ReplayStoragePacketLimitException);
        assertEquals(
                "replay archive size 16.88 MiB exceeds the MySQL max_allowed_packet limit of 16.00 MiB. Increase max_allowed_packet on the database server or use file storage.",
                thrown.getCause().getMessage());
    }

    @Test
    void getReplayFileExportsSameBinaryArchiveBytes() throws Exception {
        byte[] archive = new BinaryReplayStorageCodec().finalizeReplay("export", sampleTimeline(), "1.4.0");
        when(selectResultSet.next()).thenReturn(true);
        givenReplayData(archive);

        File exported = storage.getReplayFile("export").get();

        assertNotNull(exported);
        assertArrayEquals(archive, Files.readAllBytes(exported.toPath()));
    }

    @Test
    void loadReplayKeepsLegacyJsonCompatibility() throws Exception {
        byte[] legacyJson = new JsonReplayStorageCodec().encodeTimeline(sampleTimeline(), VersionUtil.MIN_RECORDING_VERSION);
        when(selectResultSet.next()).thenReturn(true);
        givenReplayData(legacyJson);

        List<TimelineEvent> loaded = storage.loadReplay("legacy").get();

        assertNotNull(loaded);
        assertEquals(3, loaded.size());
    }

    @Test
    void filteredExportUsesReplayQuery() throws Exception {
        byte[] archive = new BinaryReplayStorageCodec().finalizeReplay("export-filtered", sampleTimeline(), "1.4.0");
        when(selectResultSet.next()).thenReturn(true);
        givenReplayData(archive);

        File exported = storage.getReplayFile("export-filtered", new ReplayExportQuery(null, 5, 10)).get();
        assertEquals(new File(tempDir, "exports").getCanonicalFile(), exported.getParentFile().getCanonicalFile());
        List<TimelineEvent> filtered = new BinaryReplayStorageCodec().decodeTimeline(Files.readAllBytes(exported.toPath()), VersionUtil.MIN_RECORDING_VERSION);

        assertEquals(2, filtered.size());
        assertEquals(5, filtered.get(0).tick());
        assertEquals(10, filtered.get(1).tick());
    }

    @Test
    void filteredExportPreservesMatchingChunkData() throws Exception {
        byte[] archive;
        try (BinaryChunkTempRegionFileWriter writer = new BinaryChunkTempRegionFileWriter(tempDir.toPath().resolve("chunk-export-artifacts"))) {
            writer.append(new CapturedChunkBaseline(new ChunkCoordinate("world", 0, 0), new byte[] { 'B', 'R', 'C', 'S', 1 }));
            archive = new BinaryReplayStorageCodec().finalizeReplay(
                    "chunk-export",
                    new ReplaySaveRequest(
                            List.of(new TimelineEvent.PlayerMove(0, "uuid-1", "Steve", "world", 1, 64, 1, 0, 0, "STANDING")),
                            1_700_000_000_000L,
                            writer.snapshotArtifacts()),
                    VersionUtil.MIN_RECORDING_VERSION);
        }
        when(selectResultSet.next()).thenReturn(true);
        givenReplayData(archive);

        File exported = storage.getReplayFile("chunk-export", new ReplayExportQuery("Steve", null, null)).get();
        assertNotNull(exported);
        ReplayPlaybackData replayData = new BinaryReplayStorageCodec()
                .decodeReplayData(Files.readAllBytes(exported.toPath()), VersionUtil.MIN_RECORDING_VERSION);

        assertTrue(replayData.chunkData().hasChunkData());
        assertEquals(1, replayData.chunkData().metadata().chunkEntryCount());
    }

    @Test
    void getReplayInfo_returnsTimestampCountsAndSizes() throws Exception {
        byte[] archive = new BinaryReplayStorageCodec().finalizeReplay("info", sampleTimeline(), "1.4.0", 123456789L);
        when(selectResultSet.next()).thenReturn(true);
        givenReplayData(archive);

        ReplayInspection info = storage.getReplayInfo("info").get();

        assertNotNull(info);
        assertEquals(3, info.recordCount());
        assertEquals(0, info.startTick());
        assertEquals(10, info.endTick());
        assertEquals(10, info.durationTicks());
        assertEquals(123456789L, info.recordingStartedAtEpochMillis());
        assertTrue(info.storedBytes() > 0);
        assertTrue(info.compressedPayloadBytes() > 0);
        assertTrue(info.decompressedPayloadBytes() > info.compressedPayloadBytes());
        assertTrue(info.indexedPayload());
    }

    @Test
    void getReplayDumpFile_propagatesDecodeFailures() throws Exception {
        byte[] archive = "{\"createdBy\":\"9.0.0\",\"minVersion\":\"9.0.0\",\"timeline\":[]}".getBytes(StandardCharsets.UTF_8);
        when(selectResultSet.next()).thenReturn(true);
        givenReplayData(archive);

        RuntimeException exception = assertThrows(RuntimeException.class,
                () -> storage.getReplayDumpFile("dump-versioned", new ReplayDumpQuery(null, null)).join());

        assertTrue(exception.getMessage().contains("Failed to dump replay file: dump-versioned"));
    }

    @Test
    void dumpUsesTickRangeAndWritesToPluginDumpFolder() throws Exception {
        byte[] archive = new BinaryReplayStorageCodec().finalizeReplay("dump-filtered", sampleTimeline(), "1.4.0");
        when(selectResultSet.next()).thenReturn(true);
        givenReplayData(archive);

        File dumped = storage.getReplayDumpFile("dump-filtered", new ReplayDumpQuery(5, 10)).get();
        String dumpText = Files.readString(dumped.toPath());

        assertEquals(new File(tempDir, "dumps").getCanonicalFile(), dumped.getParentFile().getCanonicalFile());
        assertTrue(dumpText.contains("[tick=5]"));
        assertTrue(dumpText.contains("[tick=10]"));
        assertFalse(dumpText.contains("[tick=0]"));
    }

    @Test
    void loadReplayData_readsThroughBoundedBinaryStream() throws Exception {
        byte[] archive = new BinaryReplayStorageCodec().finalizeReplay("streamed", sampleTimeline(), "1.4.0");
        when(selectResultSet.next()).thenReturn(true);
        givenReplayData(archive);

        assertNotNull(storage.loadReplayData("streamed").get());

        verify(selectResultSet).getBinaryStream("data");
        verify(selectResultSet, never()).getBytes("data");
    }

    @Test
    void replayDataQueries_boundDataInSqlForEveryReadPath() throws Exception {
        when(selectResultSet.next()).thenReturn(false);

        assertNull(storage.loadReplayData("load").get());
        assertNull(storage.getReplayFile("file").get());
        assertNull(storage.getReplayFile("export", new ReplayExportQuery(null, null, null)).get());
        assertNull(storage.getReplayInfo("info").get());
        assertNull(storage.getReplayDumpFile("dump", new ReplayDumpQuery(null, null)).get());

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(connection, atLeastOnce()).prepareStatement(sqlCaptor.capture());
        List<String> replayDataQueries = sqlCaptor.getAllValues().stream()
                .map(sql -> sql.trim().replaceAll("\\s+", " "))
                .filter(sql -> sql.contains("FROM replays WHERE name=?") && sql.contains(" AS data"))
                .toList();
        assertEquals(5, replayDataQueries.size());
        assertTrue(replayDataQueries.stream().allMatch(sql -> sql.equals(
                "SELECT OCTET_LENGTH(data) AS data_size, "
                        + "CASE WHEN OCTET_LENGTH(data) <= ? THEN data ELSE NULL END AS data "
                        + "FROM replays WHERE name=?")));
        verify(selectStatement, times(5)).setLong(1, BinaryReplayReadLimits.MAX_STORED_ARCHIVE_BYTES);
        verify(selectStatement).setString(2, "load");
        verify(selectStatement).setString(2, "file");
        verify(selectStatement).setString(2, "export");
        verify(selectStatement).setString(2, "info");
        verify(selectStatement).setString(2, "dump");
    }

    @Test
    void loadReplayData_rejectsOversizedRowBeforeReadingNullableData() throws Exception {
        when(selectResultSet.next()).thenReturn(true);
        when(selectResultSet.getLong("data_size"))
                .thenReturn((long) BinaryReplayReadLimits.MAX_STORED_ARCHIVE_BYTES + 1);

        CompletionException exception = assertThrows(CompletionException.class,
                () -> storage.loadReplayData("oversized").join());

        assertInstanceOf(IOException.class, rootCause(exception));
        assertTrue(rootCause(exception).getMessage().contains("exceeds the limit"));
        verify(selectResultSet, never()).getBlob("data");
        verify(selectResultSet, never()).getBinaryStream("data");
    }

    @Test
    void loadReplayData_nullDataFailsClearly() throws Exception {
        when(selectResultSet.next()).thenReturn(true);
        when(selectResultSet.getBlob("data")).thenReturn(null);
        when(selectResultSet.getBinaryStream("data")).thenReturn(null);

        CompletionException exception = assertThrows(CompletionException.class,
                () -> storage.loadReplayData("null-data").join());

        assertInstanceOf(IOException.class, rootCause(exception));
        assertEquals("Replay data is NULL", rootCause(exception).getMessage());
    }

    @Test
    void deleteReplay_noRow_returnsNotFound() throws Exception {
        when(protectionStateResultSet.next()).thenReturn(false);

        assertEquals(ReplayDeleteResult.NOT_FOUND, storage.deleteReplay("missing").get());
    }

    @Test
    void deleteReplay_rowDeleted_returnsDeleted() throws Exception {
        when(protectionStateResultSet.next()).thenReturn(true);
        when(protectionStateResultSet.getBoolean("is_protected")).thenReturn(false);

        assertEquals(ReplayDeleteResult.DELETED, storage.deleteReplay("present").get());
    }

    @Test
    void deleteReplay_protectedRow_returnsProtected() throws Exception {
        when(protectionStateResultSet.next()).thenReturn(true);
        when(protectionStateResultSet.getBoolean("is_protected")).thenReturn(true);

        assertEquals(ReplayDeleteResult.PROTECTED, storage.deleteReplay("protected").get());
    }

    @Test
    void protectReplay_updatesProtectionColumns() throws Exception {
        when(protectionStateResultSet.next()).thenReturn(true);
        when(protectionStateResultSet.getBoolean("is_protected")).thenReturn(false);

        ReplayProtectionResult result = storage.protectReplay("demo", Instant.parse("2026-04-29T17:00:00Z"), "console").get();

        assertEquals(ReplayProtectionResult.UPDATED, result);
        verify(protectStatement).setTimestamp(eq(1), eq(Timestamp.from(Instant.parse("2026-04-29T17:00:00Z"))));
        verify(protectStatement).setString(2, "console");
        verify(protectStatement).setString(3, "demo");
    }

    @Test
    void unprotectReplay_clearsOnlyBooleanFlag() throws Exception {
        when(protectionStateResultSet.next()).thenReturn(true);
        when(protectionStateResultSet.getBoolean("is_protected")).thenReturn(true);

        ReplayProtectionResult result = storage.unprotectReplay("demo").get();

        assertEquals(ReplayProtectionResult.UPDATED, result);
        verify(unprotectStatement).setString(1, "demo");
    }

    @Test
    void listReplaySummaries_includesProtectionMetadata() throws Exception {
        when(summaryResultSet.next()).thenReturn(true, false);
        when(summaryResultSet.getString("name")).thenReturn("demo");
        when(summaryResultSet.getTimestamp("created_at")).thenReturn(Timestamp.from(Instant.parse("2026-04-29T17:00:00Z")));
        when(summaryResultSet.getLong("data_size")).thenReturn(42L);
        when(summaryResultSet.getBoolean("is_protected")).thenReturn(true);
        when(summaryResultSet.getTimestamp("protected_at")).thenReturn(Timestamp.from(Instant.parse("2026-04-29T18:00:00Z")));
        when(summaryResultSet.getString("protected_by")).thenReturn("console");

        ReplaySummary summary = storage.listReplaySummaries().get().getFirst();

        assertEquals("demo", summary.name());
        assertTrue(summary.protectedFromDeletion());
        assertEquals(Instant.parse("2026-04-29T18:00:00Z"), summary.protectedAt());
        assertEquals("console", summary.protectedBy());
        assertEquals(ReplayStorageType.MYSQL, summary.storageType());
    }

    private static List<TimelineEvent> sampleTimeline() {
        return List.of(
                new TimelineEvent.PlayerMove(0, "uuid-1", "Steve", "world", 1, 64, 3, 0, 0, "STANDING"),
                new TimelineEvent.BlockBreak(5, "uuid-1", "world", 10, 64, 20, "minecraft:stone"),
                new TimelineEvent.PlayerQuit(10, "uuid-1")
        );
    }
    private void givenReplayData(byte[] data) throws Exception {
        when(selectResultSet.getLong("data_size")).thenReturn((long) data.length);
        when(selectResultSet.getBlob("data")).thenReturn(null);
        when(selectResultSet.getBinaryStream("data")).thenAnswer(invocation -> new ByteArrayInputStream(data));
    }

    private static Throwable rootCause(Throwable throwable) {
        while (throwable.getCause() != null) {
            throwable = throwable.getCause();
        }
        return throwable;
    }

}
