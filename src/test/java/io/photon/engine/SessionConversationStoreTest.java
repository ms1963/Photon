package io.photon.engine;

import io.photon.llm.LlmClient.Message;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.*;

class SessionConversationStoreTest {

    @TempDir
    Path tempDir;

    private SessionConversationStore store;

    @BeforeEach
    void setUp() {
        store = new SessionConversationStore(tempDir, 5);
    }

    @Test
    void appendAndRetrieveHistory() {
        store.append("session-1", Message.user("Hello"));
        store.append("session-1", Message.assistant("Hi there"));

        List<Message> history = store.getHistory("session-1");
        assertThat(history).hasSize(2);
        assertThat(history.get(0).role()).isEqualTo("user");
        assertThat(history.get(0).textContent()).isEqualTo("Hello");
        assertThat(history.get(1).role()).isEqualTo("assistant");
    }

    @Test
    void slidingWindow_evictsOldestMessages() {
        for (int i = 0; i < 7; i++) {
            store.append("session-window", Message.user("Msg " + i));
        }

        List<Message> history = store.getHistory("session-window");
        assertThat(history).hasSize(5);
        assertThat(history.get(0).textContent()).isEqualTo("Msg 2");
        assertThat(history.get(4).textContent()).isEqualTo("Msg 6");
    }

    @Test
    void createSession_andListSessions() {
        String id1 = store.createSession("Project Alpha");
        String id2 = store.createSession("Project Beta");

        store.append(id1, Message.user("Analyze architecture"));

        var sessions = store.listSessions();
        assertThat(sessions).isNotEmpty();
        assertThat(sessions).anyMatch(s -> s.id().equals(id1) && s.title().equals("Project Alpha"));
        assertThat(sessions).anyMatch(s -> s.id().equals(id2) && s.title().equals("Project Beta"));
    }

    @Test
    void autoTitling_fromFirstUserPrompt() {
        String id = store.createSession(null);
        store.append(id, Message.user("Inspect system vulnerabilities"));

        var sessions = store.listSessions();
        var session = sessions.stream().filter(s -> s.id().equals(id)).findFirst().orElseThrow();
        assertThat(session.title()).contains("Inspect system vulnerabilities");
    }

    @Test
    void deleteSession_removesFromMemoryAndDisk() {
        String id = store.createSession("To Be Deleted");
        store.append(id, Message.user("Hello"));

        boolean deleted = store.clearSession(id);
        assertThat(deleted).isTrue();

        List<Message> history = store.getHistory(id);
        assertThat(history).isEmpty();
    }

    @Test
    void persistence_reloadsAcrossInstances() {
        store.append("persist-sess", Message.user("Persistent message"));

        SessionConversationStore newStoreInstance = new SessionConversationStore(tempDir, 5);
        List<Message> history = newStoreInstance.getHistory("persist-sess");
        assertThat(history).hasSize(1);
        assertThat(history.get(0).textContent()).isEqualTo("Persistent message");
    }

    @Test
    void concurrentAppendsAcrossMultipleSessions_noDeadlockOrLoss() throws InterruptedException {
        int threadCount = 8;
        int messagesPerThread = 20;
        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        CountDownLatch latch = new CountDownLatch(threadCount);

        for (int t = 0; t < threadCount; t++) {
            final String sessId = "concurrent-sess-" + (t % 3);
            final int threadIdx = t;
            executor.submit(() -> {
                try {
                    for (int m = 0; m < messagesPerThread; m++) {
                        store.append(sessId, Message.user("T" + threadIdx + "-M" + m));
                    }
                } finally {
                    latch.countDown();
                }
            });
        }

        boolean completed = latch.await(10, TimeUnit.SECONDS);
        executor.shutdown();
        assertThat(completed).isTrue();

        for (int i = 0; i < 3; i++) {
            List<Message> hist = store.getHistory("concurrent-sess-" + i);
            assertThat(hist).isNotEmpty();
            assertThat(hist.size()).isLessThanOrEqualTo(5); // sliding window limit
        }
    }

    @Test
    void deletedSession_isNotResurrectedByReads() {
        store.append("session-del", Message.user("Hello"));
        assertThat(store.clearSession("session-del")).isTrue();

        assertThat(store.getHistory("session-del")).isEmpty();
        assertThat(store.listSessions()).noneMatch(s -> s.id().equals("session-del"));
        assertThat(new SessionConversationStore(tempDir, 5).listSessions()).noneMatch(s -> s.id().equals("session-del"));
    }

    @Test
    void deletedSession_isNotResurrectedByInFlightRun() {
        long runStarted = System.currentTimeMillis() - 1000;
        store.append("session-run", Message.user("Start a long task"));
        store.clearSession("session-run");

        boolean written = store.appendAll("session-run", List.of(Message.assistant("late answer")), runStarted);
        assertThat(written).isFalse();
        assertThat(store.listSessions()).noneMatch(s -> s.id().equals("session-run"));
        assertThat(tempDir.resolve("session-run.json")).doesNotExist();

        // A run that starts after the deletion may use the id again
        assertThat(store.appendAll("session-run", List.of(Message.user("new")), System.currentTimeMillis() + 1)).isTrue();
        assertThat(store.listSessions()).anyMatch(s -> s.id().equals("session-run"));
    }

    @Test
    void sessionWithSpecialCharacters_canBeDeleted() {
        store.append("telegram:12345", Message.user("hi"));
        SessionConversationStore reopened = new SessionConversationStore(tempDir, 5);
        var listed = reopened.listSessions();
        assertThat(listed).hasSize(1);
        assertThat(reopened.clearSession(listed.get(0).id())).isTrue();
        assertThat(reopened.listSessions()).isEmpty();
    }

    @Test
    void appendAll_autoTitlesFromFirstUserMessage() {
        store.appendAll("session-title", List.of(Message.user("Plan my trip to Berlin"), Message.assistant("ok")));
        assertThat(store.listSessions().get(0).title()).isEqualTo("Plan my trip to Berlin");
    }
}
