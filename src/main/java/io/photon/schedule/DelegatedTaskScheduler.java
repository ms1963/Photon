package io.photon.schedule;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.photon.engine.ReActAgentEngine;
import it.sauronsoftware.cron4j.Scheduler;

import java.io.IOException;
import java.nio.file.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Manages one-off and periodic agent task scheduling.
 * Supports user-defined specific datetimes as well as flexible natural language
 * and cron recurring schedules (e.g. "from 13.00 every 4 hours").
 */
public class DelegatedTaskScheduler {

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ScheduledTask(
            @JsonProperty("id") String id,
            @JsonProperty("prompt") String prompt,
            @JsonProperty("scheduleExpr") String scheduleExpr,
            @JsonProperty("isOneOff") boolean isOneOff,
            @JsonProperty("runAt") Instant runAt,
            @JsonProperty("executed") boolean executed,
            @JsonProperty("description") String description,
            @JsonProperty("status") String status,
            @JsonProperty("lastRunTime") Instant lastRunTime,
            @JsonProperty("lastOutput") String lastOutput,
            @JsonProperty("lastError") String lastError,
            @JsonProperty("executionCount") int executionCount
    ) {
        public ScheduledTask(String id, String prompt, String scheduleExpr, boolean isOneOff, Instant runAt, boolean executed, String description) {
            this(id, prompt, scheduleExpr, isOneOff, runAt, executed, description,
                    executed ? "COMPLETED" : "PENDING", null, null, null, executed ? 1 : 0);
        }

        public ScheduledTask(String id, String prompt, String scheduleExpr, boolean isOneOff, Instant runAt, boolean executed) {
            this(id, prompt, scheduleExpr, isOneOff, runAt, executed, null);
        }

        public ScheduledTask withRunning() {
            return new ScheduledTask(id, prompt, scheduleExpr, isOneOff, runAt, executed, description,
                    "RUNNING", Instant.now(), lastOutput, null, executionCount);
        }

        public ScheduledTask withExecuted(boolean done) {
            return new ScheduledTask(id, prompt, scheduleExpr, isOneOff, runAt, done, description,
                    done ? "COMPLETED" : status, lastRunTime, lastOutput, lastError, executionCount);
        }

        public ScheduledTask withSuccess(String output) {
            return new ScheduledTask(id, prompt, scheduleExpr, isOneOff, runAt, true, description,
                    "COMPLETED", Instant.now(), output, null, executionCount + 1);
        }

        public ScheduledTask withFailure(String error) {
            return new ScheduledTask(id, prompt, scheduleExpr, isOneOff, runAt, isOneOff, description,
                    "FAILED", Instant.now(), lastOutput, error, executionCount + 1);
        }
    }

    private final Scheduler cronScheduler = new Scheduler();
    private final ScheduledExecutorService oneOffExecutor = Executors.newScheduledThreadPool(2);
    private final ReActAgentEngine agentEngine;
    private final Path storageFile;
    private final ObjectMapper mapper;
    private final Map<String, ScheduledTask> tasks = new ConcurrentHashMap<>();
    private final Map<String, String> cronJobIds = new ConcurrentHashMap<>();
    private final Map<String, ScheduledFuture<?>> oneOffFutures = new ConcurrentHashMap<>();

    public DelegatedTaskScheduler(ReActAgentEngine agentEngine, Path storageFile) {
        this.agentEngine = agentEngine;
        this.storageFile = storageFile;
        this.mapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        this.cronScheduler.setDaemon(true);
        this.cronScheduler.start();
        loadAndRecover();
    }

    public DelegatedTaskScheduler(ReActAgentEngine agentEngine) {
        this(agentEngine, null);
    }

    public synchronized String scheduleOneOff(String prompt, Instant runAt, String description) {
        String id = "task-" + UUID.randomUUID().toString().substring(0, 6);
        ScheduledTask task = new ScheduledTask(id, prompt, null, true, runAt, false, description);
        tasks.put(id, task);
        persist();

        scheduleOneOffExecution(task);
        return id;
    }

    public synchronized String scheduleOneOff(String prompt, Instant runAt) {
        return scheduleOneOff(prompt, runAt, null);
    }

    public synchronized String schedulePeriodic(String prompt, String cronExpression, String description) {
        String id = "cron-" + UUID.randomUUID().toString().substring(0, 6);
        ScheduledTask task = new ScheduledTask(id, prompt, cronExpression, false, null, false, description);
        tasks.put(id, task);
        persist();

        schedulePeriodicExecution(task);
        return id;
    }

    public synchronized String schedulePeriodic(String prompt, String cronExpression) {
        return schedulePeriodic(prompt, cronExpression, null);
    }

    public synchronized boolean triggerNow(String id) {
        ScheduledTask task = tasks.get(id);
        if (task == null) return false;
        CompletableFuture.runAsync(() -> executeTask(task, task.isOneOff()));
        return true;
    }

    public synchronized boolean cancelTask(String id) {
        ScheduledTask task = tasks.remove(id);
        if (task != null) {
            String cronId = cronJobIds.remove(id);
            if (cronId != null) {
                try {
                    cronScheduler.deschedule(cronId);
                } catch (Exception ignored) {}
            }
            ScheduledFuture<?> future = oneOffFutures.remove(id);
            if (future != null) {
                future.cancel(true);
            }
            persist();
            return true;
        }
        return false;
    }

    public Collection<ScheduledTask> listTasks() {
        return List.copyOf(tasks.values());
    }

    public Optional<ScheduledTask> getTask(String id) {
        return Optional.ofNullable(tasks.get(id));
    }

    public void shutdown() {
        try {
            cronScheduler.stop();
        } catch (Exception ignored) {}
        oneOffExecutor.shutdownNow();
    }

    public void executeTask(ScheduledTask task, boolean isOneOff) {
        ScheduledTask current = tasks.get(task.id());
        if (current != null) {
            tasks.put(task.id(), current.withRunning());
            persist();
        }

        try {
            System.out.println("Executing Delegated Task [" + task.id() + "]: " + task.prompt());
            var res = agentEngine.run("schedule-" + task.id(), task.prompt(), step -> {});
            String answer = (res != null && res.finalAnswer() != null) ? res.finalAnswer() : "Task completed.";
            ScheduledTask updated = tasks.get(task.id());
            if (updated != null) {
                tasks.put(task.id(), updated.withSuccess(answer));
            }
        } catch (Exception e) {
            System.err.println("Delegated task execution failed [" + task.id() + "]: " + e.getMessage());
            ScheduledTask updated = tasks.get(task.id());
            if (updated != null) {
                tasks.put(task.id(), updated.withFailure(e.getMessage()));
            }
        } finally {
            if (isOneOff) {
                oneOffFutures.remove(task.id());
            }
            persist();
        }
    }

    private void scheduleOneOffExecution(ScheduledTask task) {
        long delayMillis = Math.max(0, task.runAt().toEpochMilli() - Instant.now().toEpochMilli());
        ScheduledFuture<?> future = oneOffExecutor.schedule(() -> {
            executeTask(task, true);
        }, delayMillis, TimeUnit.MILLISECONDS);

        oneOffFutures.put(task.id(), future);
    }

    private void schedulePeriodicExecution(ScheduledTask task) {
        try {
            String cronId = cronScheduler.schedule(task.scheduleExpr(), () -> {
                executeTask(task, false);
            });
            cronJobIds.put(task.id(), cronId);
        } catch (Exception e) {
            System.err.println("Failed to schedule cron task [" + task.id() + "]: " + e.getMessage());
        }
    }

    /**
     * Writes all tasks to disk atomically (temp file + move) so that killing the JVM mid-write
     * can never leave a truncated tasks file behind.
     */
    private synchronized void persist() {
        if (storageFile == null) return;
        try {
            if (storageFile.getParent() != null) {
                Files.createDirectories(storageFile.getParent());
            }
            List<ScheduledTask> snapshot = new ArrayList<>(tasks.values());
            snapshot.sort(Comparator.comparing(ScheduledTask::id));
            Path tmp = storageFile.resolveSibling(storageFile.getFileName() + ".tmp");
            Files.writeString(tmp, mapper.writerWithDefaultPrettyPrinter().writeValueAsString(snapshot));
            try {
                Files.move(tmp, storageFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, storageFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            System.err.println("Failed to persist scheduled tasks: " + e.getMessage());
        }
    }

    /**
     * Loads persisted tasks. Each entry is parsed individually so that one malformed entry does not
     * drop all other tasks. If the file cannot be parsed at all it is backed up and never overwritten
     * with an empty list.
     */
    private synchronized void loadAndRecover() {
        if (storageFile == null) return;
        Path source = storageFile;
        Path tmp = storageFile.resolveSibling(storageFile.getFileName() + ".tmp");
        if (!Files.exists(source) && Files.exists(tmp)) {
            source = tmp; // crash happened between write and move
        }
        if (!Files.exists(source)) return;

        JsonNode root;
        try {
            String content = Files.readString(source);
            if (content.isBlank()) return;
            root = mapper.readTree(content);
        } catch (Exception e) {
            backupCorruptFile(source, e);
            return;
        }
        if (root == null || !root.isArray()) {
            backupCorruptFile(source, new IOException("expected a JSON array"));
            return;
        }

        int skipped = 0;
        for (JsonNode node : root) {
            try {
                ScheduledTask task = mapper.treeToValue(node, ScheduledTask.class);
                if (task == null || task.id() == null || task.id().isBlank()) { skipped++; continue; }
                if ("RUNNING".equals(task.status())) {
                    // The previous process was stopped while this task was running
                    task = new ScheduledTask(task.id(), task.prompt(), task.scheduleExpr(), task.isOneOff(), task.runAt(),
                            task.executed(), task.description(), task.executed() ? "COMPLETED" : "PENDING",
                            task.lastRunTime(), task.lastOutput(), "Interrupted by shutdown", task.executionCount());
                }
                tasks.put(task.id(), task);
                if (task.isOneOff()) {
                    if (!task.executed() && task.runAt() != null) {
                        scheduleOneOffExecution(task);
                    }
                } else if (task.scheduleExpr() != null) {
                    schedulePeriodicExecution(task);
                }
            } catch (Exception e) {
                skipped++;
                System.err.println("Skipping unreadable scheduled task entry: " + e.getMessage());
            }
        }
        System.out.println("Recovered " + tasks.size() + " scheduled tasks from persistent storage"
                + (skipped > 0 ? " (" + skipped + " unreadable entries skipped)." : "."));
        if (skipped > 0) {
            backupCorruptFile(source, null); // the original is preserved before the file is rewritten
        }
        if (source != storageFile || skipped > 0) {
            persist(); // normalise the file to the current format
        }
    }

    private void backupCorruptFile(Path source, Exception cause) {
        try {
            Path backup = source.resolveSibling(source.getFileName() + ".corrupt-" + System.currentTimeMillis());
            Files.copy(source, backup, StandardCopyOption.REPLACE_EXISTING);
            if (cause != null) {
                System.err.println("Failed to recover scheduled tasks from " + source + " (" + cause.getMessage()
                        + "). The original content was preserved in " + backup);
            } else {
                System.err.println("Backed up original tasks file to " + backup);
            }
        } catch (IOException e) {
            System.err.println("Failed to back up tasks file: " + e.getMessage());
        }
    }

    /**
     * Parses natural language recurrence expressions or standard 5-part cron syntax.
     * Examples:
     * - "from 13.00 every 4 hours" -> "0 1,5,9,13,17,21 * * *"
     * - "every 4 hours from 13:00" -> "0 1,5,9,13,17,21 * * *"
     * - "every 4 hours" -> "0 *&#47;4 * * *"
     * - "every 30 minutes" -> "*&#47;30 * * * *"
     * - "daily at 09:30" -> "30 9 * * *"
     */
    public static String parseCronOrRecurrence(String input) {
        if (input == null || input.isBlank()) {
            throw new IllegalArgumentException("Recurrence expression cannot be empty.");
        }
        String s = input.trim();

        // Pattern: from 13.00 every 4 hours OR every 4 hours from 13:00
        Pattern p1 = Pattern.compile("(?i)(?:from\\s+)?(\\d{1,2})(?:[:\\.](\\d{2}))?\\s+every\\s+(\\d+)\\s+hours?");
        Pattern p2 = Pattern.compile("(?i)every\\s+(\\d+)\\s+hours?\\s+(?:from|starting\\s+at)\\s+(\\d{1,2})(?:[:\\.](\\d{2}))?");

        Matcher m1 = p1.matcher(s);
        Matcher m2 = p2.matcher(s);

        if (m1.find()) {
            int startH = Integer.parseInt(m1.group(1));
            int startM = m1.group(2) != null ? Integer.parseInt(m1.group(2)) : 0;
            int interval = Integer.parseInt(m1.group(3));
            return buildPeriodicHoursCron(startH, startM, interval);
        } else if (m2.find()) {
            int interval = Integer.parseInt(m2.group(1));
            int startH = Integer.parseInt(m2.group(2));
            int startM = m2.group(3) != null ? Integer.parseInt(m2.group(3)) : 0;
            return buildPeriodicHoursCron(startH, startM, interval);
        }

        Pattern pEveryHours = Pattern.compile("(?i)every\\s+(\\d+)\\s+hours?");
        Matcher mEH = pEveryHours.matcher(s);
        if (mEH.find()) {
            int n = Integer.parseInt(mEH.group(1));
            return "0 */" + n + " * * *";
        }

        Pattern pEveryMins = Pattern.compile("(?i)every\\s+(\\d+)\\s+minutes?");
        Matcher mEM = pEveryMins.matcher(s);
        if (mEM.find()) {
            int n = Integer.parseInt(mEM.group(1));
            return "*/" + n + " * * * *";
        }

        Pattern pDaily = Pattern.compile("(?i)(?:daily|every\\s+day)\\s+at\\s+(\\d{1,2})(?:[:\\.](\\d{2}))?");
        Matcher mDaily = pDaily.matcher(s);
        if (mDaily.find()) {
            int h = Integer.parseInt(mDaily.group(1));
            int m = mDaily.group(2) != null ? Integer.parseInt(mDaily.group(2)) : 0;
            return m + " " + h + " * * *";
        }

        // Direct 5-part cron pattern check
        String[] parts = s.split("\\s+");
        if (parts.length == 5) {
            return s;
        }

        throw new IllegalArgumentException("Unsupported recurrence or cron format: '" + input +
                "'. Supported formats include: 'from 13.00 every 4 hours', 'every 2 hours', 'every 30 minutes', 'daily at 08:00', or 5-part cron syntax (e.g. '0 */2 * * *').");
    }

    private static String buildPeriodicHoursCron(int startH, int startM, int intervalHours) {
        if (intervalHours <= 0) intervalHours = 1;
        Set<Integer> hours = new TreeSet<>();
        int h = startH % 24;
        for (int i = 0; i < 24; i++) {
            hours.add(h);
            h = (h + intervalHours) % 24;
        }
        StringBuilder sb = new StringBuilder();
        for (int hour : hours) {
            if (!sb.isEmpty()) sb.append(",");
            sb.append(hour);
        }
        return startM + " " + sb + " * * *";
    }

    public static Instant parseDatetime(String input) {
        if (input == null || input.isBlank()) {
            throw new IllegalArgumentException("Datetime string cannot be empty.");
        }
        String s = input.trim();

        // Relative syntax: +30m, +2h, +1d, +45s
        if (s.startsWith("+") && s.length() >= 3) {
            char unit = Character.toLowerCase(s.charAt(s.length() - 1));
            long val = Long.parseLong(s.substring(1, s.length() - 1).trim());
            Instant now = Instant.now();
            return switch (unit) {
                case 's' -> now.plus(val, ChronoUnit.SECONDS);
                case 'm' -> now.plus(val, ChronoUnit.MINUTES);
                case 'h' -> now.plus(val, ChronoUnit.HOURS);
                case 'd' -> now.plus(val, ChronoUnit.DAYS);
                default -> throw new IllegalArgumentException("Unknown relative time unit: " + unit + ". Use s, m, h, or d.");
            };
        }

        // Try standard ISO-8601 Instant format (e.g. 2026-12-15T13:00:00Z)
        try {
            return Instant.parse(s);
        } catch (Exception ignored) {}

        // Try local datetime variations
        String[] patterns = {
                "yyyy-MM-dd'T'HH:mm:ss",
                "yyyy-MM-dd'T'HH:mm",
                "yyyy-MM-dd HH:mm:ss",
                "yyyy-MM-dd HH:mm",
                "yyyy-MM-dd HH.mm",
                "dd.MM.yyyy HH:mm:ss",
                "dd.MM.yyyy HH:mm"
        };
        for (String pattern : patterns) {
            try {
                DateTimeFormatter dtf = DateTimeFormatter.ofPattern(pattern);
                LocalDateTime ldt = LocalDateTime.parse(s, dtf);
                return ldt.atZone(ZoneId.systemDefault()).toInstant();
            } catch (Exception ignored) {}
        }

        throw new IllegalArgumentException("Could not parse datetime: '" + input +
                "'. Supported formats: ISO Instant (e.g. 2026-12-15T13:00:00Z), YYYY-MM-DD HH:mm, or relative (e.g. +30m, +2h, +1d).");
    }
}
