package io.photon.schedule;

import io.photon.engine.ReActAgentEngine;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import java.nio.file.Path;
import java.time.Instant;

import static org.assertj.core.api.Assertions.*;

class DelegatedTaskSchedulerTest {

    @TempDir
    Path tempTasks;

    private DelegatedTaskScheduler scheduler;
    private ReActAgentEngine mockEngine;
    private Path storageFile;

    @BeforeEach
    void setUp() {
        mockEngine = Mockito.mock(ReActAgentEngine.class);
        storageFile = tempTasks.resolve("tasks.json");
        scheduler = new DelegatedTaskScheduler(mockEngine, storageFile);
    }

    @AfterEach
    void tearDown() {
        scheduler.shutdown();
    }

    @Test
    void scheduleOneOff_registersAndReturnsId() {
        Instant future = Instant.now().plusSeconds(60);
        String taskId = scheduler.scheduleOneOff("Generate weekly audit", future);

        assertThat(taskId).startsWith("task-");
        var taskOpt = scheduler.getTask(taskId);
        assertThat(taskOpt).isPresent();
        assertThat(taskOpt.get().prompt()).isEqualTo("Generate weekly audit");
        assertThat(taskOpt.get().isOneOff()).isTrue();
    }

    @Test
    void schedulePeriodic_registersCronTask() {
        String cronId = scheduler.schedulePeriodic("Health check", "* * * * *");
        assertThat(cronId).startsWith("cron-");

        var taskOpt = scheduler.getTask(cronId);
        assertThat(taskOpt).isPresent();
        assertThat(taskOpt.get().scheduleExpr()).isEqualTo("* * * * *");
    }

    @Test
    void cancelTask_removesTask() {
        String taskId = scheduler.scheduleOneOff("Cancel me", Instant.now().plusSeconds(120));
        assertThat(scheduler.getTask(taskId)).isPresent();

        boolean cancelled = scheduler.cancelTask(taskId);
        assertThat(cancelled).isTrue();
        assertThat(scheduler.getTask(taskId)).isEmpty();
    }

    @Test
    void persistence_survivesReload() {
        Instant future = Instant.now().plusSeconds(300);
        String taskId = scheduler.scheduleOneOff("Persistent Task", future);

        DelegatedTaskScheduler reloaded = new DelegatedTaskScheduler(mockEngine, storageFile);
        try {
            assertThat(reloaded.getTask(taskId)).isPresent();
            assertThat(reloaded.getTask(taskId).get().prompt()).isEqualTo("Persistent Task");
        } finally {
            reloaded.shutdown();
        }
    }

    @Test
    void cancelTask_cancelsOneOffExecution() {
        Instant future = Instant.now().plusSeconds(10);
        String taskId = scheduler.scheduleOneOff("Immediate cancel", future);
        assertThat(scheduler.getTask(taskId)).isPresent();

        boolean cancelled = scheduler.cancelTask(taskId);
        assertThat(cancelled).isTrue();
        assertThat(scheduler.getTask(taskId)).isEmpty();
    }

    @Test
    void parseCronOrRecurrence_naturalLanguageFormats() {
        String cron1 = DelegatedTaskScheduler.parseCronOrRecurrence("from 13.00 every 4 hours");
        assertThat(cron1).isEqualTo("0 1,5,9,13,17,21 * * *");

        String cron2 = DelegatedTaskScheduler.parseCronOrRecurrence("from 13:00 every 4 hours");
        assertThat(cron2).isEqualTo("0 1,5,9,13,17,21 * * *");

        String cron3 = DelegatedTaskScheduler.parseCronOrRecurrence("every 4 hours");
        assertThat(cron3).isEqualTo("0 */4 * * *");

        String cron4 = DelegatedTaskScheduler.parseCronOrRecurrence("daily at 09:30");
        assertThat(cron4).isEqualTo("30 9 * * *");
    }

    @Test
    void triggerNow_executesTaskImmediately() throws Exception {
        Mockito.when(mockEngine.run(Mockito.anyString(), Mockito.anyString(), Mockito.any()))
                .thenReturn(new io.photon.engine.ReActAgentEngine.RunResult("Completed output", java.util.List.of()));

        String taskId = scheduler.scheduleOneOff("Trigger test", Instant.now().plusSeconds(3600));
        boolean triggered = scheduler.triggerNow(taskId);
        assertThat(triggered).isTrue();

        // Give virtual thread moment to complete
        Thread.sleep(200);

        var task = scheduler.getTask(taskId).orElseThrow();
        assertThat(task.status()).isEqualTo("COMPLETED");
        assertThat(task.lastOutput()).isEqualTo("Completed output");
    }

    @Test
    void parseDatetime_relativeAndIso() {
        Instant t1 = DelegatedTaskScheduler.parseDatetime("+4h");
        assertThat(t1).isAfter(Instant.now().plusSeconds(3 * 3600));

        Instant t2 = DelegatedTaskScheduler.parseDatetime("2026-12-15 13:00");
        assertThat(t2).isNotNull();
    }

    @Test
    void tasks_surviveRestart() {
        String oneOff = scheduler.scheduleOneOff("Remind me", Instant.now().plusSeconds(3600), "in an hour");
        String cron = scheduler.schedulePeriodic("Daily report", "0 9 * * *", "daily at 09:00");
        scheduler.shutdown();

        DelegatedTaskScheduler restarted = new DelegatedTaskScheduler(mockEngine, storageFile);
        try {
            assertThat(restarted.getTask(oneOff)).isPresent();
            assertThat(restarted.getTask(cron)).isPresent();
            assertThat(restarted.getTask(cron).get().scheduleExpr()).isEqualTo("0 9 * * *");
        } finally {
            restarted.shutdown();
        }
    }

    @Test
    void storage_usesIsoDatesAndNoTempFileRemains() throws Exception {
        scheduler.scheduleOneOff("Iso check", Instant.parse("2030-01-01T10:00:00Z"));
        String json = java.nio.file.Files.readString(storageFile);
        assertThat(json).contains("2030-01-01T10:00:00Z");
        assertThat(tempTasks.resolve("tasks.json.tmp")).doesNotExist();
    }

    @Test
    void legacyEpochFormat_andBadEntries_doNotDropOtherTasks() throws Exception {
        scheduler.shutdown();
        java.nio.file.Files.writeString(storageFile, """
                [ {"id":"task-legacy","prompt":"Old","isOneOff":true,"runAt":1924941600.000000000,"executed":false},
                  {"id":"cron-good","prompt":"Good","scheduleExpr":"0 9 * * *","isOneOff":false,"executed":false},
                  {"id":"task-bad","prompt":"Bad","isOneOff":true,"runAt":"not-a-date"} ]
                """);
        DelegatedTaskScheduler restarted = new DelegatedTaskScheduler(mockEngine, storageFile);
        try {
            assertThat(restarted.getTask("task-legacy")).isPresent();
            assertThat(restarted.getTask("cron-good")).isPresent();
            assertThat(restarted.getTask("task-bad")).isEmpty();
            try (var files = java.nio.file.Files.list(tempTasks)) {
                assertThat(files.map(p -> p.getFileName().toString())).anyMatch(n -> n.startsWith("tasks.json.corrupt-"));
            }
        } finally {
            restarted.shutdown();
        }
        scheduler = new DelegatedTaskScheduler(mockEngine, null); // for tearDown
    }

    @Test
    void corruptFile_isBackedUpInsteadOfSilentlyLost() throws Exception {
        scheduler.shutdown();
        java.nio.file.Files.writeString(storageFile, "[{\"id\":\"task-x\",\"prompt\":\"trunc");
        DelegatedTaskScheduler restarted = new DelegatedTaskScheduler(mockEngine, storageFile);
        try {
            try (var files = java.nio.file.Files.list(tempTasks)) {
                assertThat(files.map(p -> p.getFileName().toString())).anyMatch(n -> n.startsWith("tasks.json.corrupt-"));
            }
        } finally {
            restarted.shutdown();
        }
        scheduler = new DelegatedTaskScheduler(mockEngine, null);
    }
}
