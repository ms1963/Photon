# ⚡ Photon Agent Platform (v2.5 Enterprise)

[![CI](https://github.com/ms1963/Photon/actions/workflows/ci.yml/badge.svg)](https://github.com/ms1963/Photon/actions/workflows/ci.yml)

> 📘 **New here? Start with [SETUP.md](SETUP.md)**: JDK 21 setup, building with Maven or IntelliJ IDEA, and configuring an LLM (Ollama / OpenRouter).

> **Autonomous Agentic AI Platform** built on **Modern Java (JDK 21 with Preview Features)**, **Virtual Threads (Project Loom)**, and a resilient, sandboxed **ReACT (Reason + Act)** architecture with **Multimodal Document Attachments**, **Voice I/O (STT/TTS)**, and **Multi-Session Concurrency**.

---

## 🏛 Architecture Overview

```mermaid
flowchart TD
    subgraph Clients [Channels & Clients]
        UI[Web UI / SSE Browser Console
+ Voice STT/TTS + Multi-Session Switcher]
        DROP[Multimodal Dropzone
Text / Audio / Image / Video]
        TG[Telegram Channel]
        DISC[Discord Gateway / Webhook]
        SLK[Slack Events / Webhook]
        MAIL[Email IMAP / SMTP Agent]
    end

    subgraph SecurityLayer [Security & Gateway]
        AUTH[AuthSecurityFilter
Bearer / X-API-Key / Query Token]
        GUARD[SecurityGuardrails
Path Traversal & Prompt Injection Defense]
    end

    subgraph CoreEngine [Photon Execution Engine - Virtual Threads]
        SERVER[PhotonServer
Sun HttpServer on Thread.ofVirtual]
        REACT[ReActAgentEngine
Token Streaming & Multi-Turn]
        SESS[SessionConversationStore
Concurrent Multi-Session Storage]
        ATT[AttachmentManager
workspace/attachments/]
    end

    subgraph MemoryLayer [Memory Subsystem]
        VEC[VectorStore
Cosine Similarity DB]
        EMB[EmbeddingModel
128-D Local & Remote Providers]
        WIKI[Wiki Topics & Episodic Logs]
    end

    subgraph ToolsAndExecution [Execution & Tools]
        REG[ToolRegistry
Built-in FS Tools & Groovy Plugins]
        SANDBOX[PythonSandboxRunner
Subprocess AST & Path Isolation]
        SRCH[SearchService
Brave, Tavily, DuckDuckGo Fallback]
        SCHED[DelegatedTaskScheduler
Cron4j & Durable tasks.json]
        LEARN[SelfEvolutionLearner
Post-Session Meta-Synthesis]
    end

    UI --> AUTH
    DROP --> AUTH
    TG --> REACT
    DISC --> REACT
    SLK --> REACT
    MAIL --> REACT

    AUTH --> SERVER
    SERVER --> REACT
    SERVER --> ATT
    REACT --> SESS
    REACT --> ATT
    REACT --> GUARD
    REACT --> REG
    REG --> SANDBOX
    REG --> SRCH
    REACT --> VEC
    VEC --> EMB
    REACT --> SCHED
    REACT --> LEARN
```

---

## 🚀 Key Features

### 1. Multimodal Document Attachments (Text, Audio, Images, Video)
- **`AttachmentManager`**: Automatically detects MIME categories (`TEXT`, `DOCUMENT`, `IMAGE`, `AUDIO`, `VIDEO`).
- **Vision Integration**: Converts images (`.png`, `.jpg`, `.jpeg`, `.webp`, `.gif`) into Base64 data URIs and transmits them directly via OpenAI vision multi-part payloads.
- **Document Previews**: Extracts and formats up to 100 KB from `.txt`, `.md`, `.json`, `.csv`, `.pdf`, `.docx`, and source code directly into the agent's reasoning prompt.
- **Audio & Video Ingestion**: Media files (`.mp3`, `.wav`, `.mp4`, etc.) are placed directly in the agent's workspace, allowing inspection, transcription, and processing via Python sandbox scripts (`execute_python`).

### 2. Voice Prompts (STT) & Spoken Answers (TTS)
- **Speech-to-Text (Voice Input)**: Utilizes the browser's native Web Speech API (`SpeechRecognition`). Click the microphone button (🎙) to dictate prompts in real time.
- **Text-to-Speech (Voice Output)**: Native Speech Synthesis API (`window.speechSynthesis`). Completed responses include a "🔊 Speak / ⏹ Stop" button. Toggle **Voice Mode** in the header to have answers read automatically.

### 3. Concurrent Multi-Session Management (Virtual Threads)
- **Lightweight Virtual Threads (`Thread.ofVirtual()`)**: Each session's reasoning loop runs on an isolated virtual thread via `Executors.newVirtualThreadPerTaskExecutor()`.
- **Dynamic Session Switcher**: Create (`+ New Session`), switch, rename, and delete sessions on the fly without page reloads.
- **Conversation State**: Managed by `SessionConversationStore` with automatic session auto-titling from initial user prompts.

### 4. ReACT Reasoning Loop with Token-Level Streaming
- **SSE Token Streaming**: Intermediate thoughts stream token-by-token (`THOUGHT_DELTA`) directly to the Web UI via Server-Sent Events.
- **Human-in-the-Loop (HITL)**: Restricted actions (e.g. `execute_python`) require approval through the UI before proceeding.

### 5. Enterprise Web Security & Authentication
- **`AuthSecurityFilter`**: Secures `/api/*` endpoints while keeping static UI assets public.
- **Flexible Auth**: Validates `Authorization: Bearer <token>`, `X-API-Key: <token>`, or `?token=<token>` against `PHOTON_API_KEY`.

### 6. Vector Database & Semantic Memory
- **`VectorStore`**: Cosine similarity vector index stored durably in `vectors.json`.
- **Dual Embeddings**: Calls remote `/v1/embeddings` when configured or falls back to a deterministic 128-dimensional local semantic n-gram vectorizer.
- **LLM Wiki**: The agent maintains a persistent Markdown wiki (`~/.photon/memory/memory/wiki/`) through the tools `wiki_write`, `wiki_read`, `wiki_list` and `memory_search`. It writes pages when asked to remember something and, after each interaction, the self-evolution learner files durable knowledge automatically. Pages can be viewed, added, edited and deleted in the **Wiki / Memory** panel.

---

## 🛠 REST API Reference

| Method | Endpoint | Description |
|---|---|---|
| `GET` | `/` | Serves the single-page Cyber-Minimalist Web UI console. |
| `GET` | `/api/auth/status` | Checks if authentication is required. |
| `GET` | `/api/sessions` | Lists all active and persisted agent sessions. |
| `POST` | `/api/sessions` | Creates a new session (`{"title": "..."}`). |
| `GET` | `/api/sessions/{id}` | Fetches conversation history for a specific session. |
| `DELETE` | `/api/sessions/{id}` | Deletes session history and frees memory. |
| `POST` | `/api/upload` | Uploads Base64-encoded files (images, audio, video, documents). |
| `GET` | `/api/attachments/{id}` | Streams the stored attachment with the correct MIME type. |
| `POST` | `/api/agent/stream` | Initiates SSE stream for ReACT reasoning (`prompt`, `sessionId`, `attachmentIds`). |
| `POST` | `/api/approval` | Resolves a pending HITL approval decision (`approvalId`, `approved`). |
| `GET` / `POST` | `/api/tools` | Inspects tool registry or toggles tool permissions. |
| `GET` | `/api/wiki` | Lists wiki topics, recent episodes and working memory; `?topic=<name>` returns a page. |
| `POST` | `/api/wiki` | Adds to a wiki page (`{"topic", "content", "mode": "append"\|"replace"}`). |
| `DELETE` | `/api/wiki?topic=<name>` | Deletes a wiki page. |
| `GET` / `POST` / `DELETE` | `/api/tasks` | Lists, creates/triggers, or cancels scheduled tasks (persisted in `~/.photon/tasks.json`). |
| `GET` | `/api/channels/status` | Returns real-time connectivity status across Telegram, Slack, Discord, Email, and Web. |

---

## 🧪 Comprehensive Unit Testing (19 Test Classes)

| Package | Test Class | Focus Areas |
|---|---|---|
| `io.photon.multimodal` | `AttachmentManagerTest` | Image Base64 generation, text preview extraction, audio/video detection, session filtering. |
| `io.photon.engine` | `SessionConversationStoreTest`| Multi-session creation, auto-titling, sliding-window FIFO eviction, reload. |
| `io.photon.engine` | `ReActAgentEngineTest` | ReACT loop, multimodal image attachment passing, HITL approval. |
| `io.photon.security` | `AuthSecurityFilterTest` | Bearer, X-API-Key, query parameters, public route bypass, 401 handling. |
| `io.photon.security` | `SecurityGuardrailsTest` | Path traversal protection, dangerous command blacklist, prompt injection defense. |
| `io.photon.security` | `PythonSandboxRunnerTest` | Process sandboxing, import blacklisting, execution timeouts. |
| `io.photon.channels` | `DiscordChannelTest` | Discord message dispatch, standby mode, webhook posts. |
| `io.photon.channels` | `SlackChannelTest` | Slack events dispatch, standby mode, webhook posts. |
| `io.photon.channels` | `TelegramChannelTest` | Telegram long-polling dispatcher, reply sender. |
| `io.photon.channels` | `EmailChannelTest` | IMAP inbox poller, SMTP reply dispatcher. |
| `io.photon.memory` | `VectorStoreTest` | Cosine similarity, persistence, vector deletion, zero-vector edge cases. |
| `io.photon.memory` | `EmbeddingModelTest` | 128-D local semantic n-gram embeddings, L2 normalization. |
| `io.photon.memory` | `MemorySubsystemTest` | Working memory snapshots, episodic memory, hybrid search. |
| `io.photon.schedule`| `DelegatedTaskSchedulerTest` | One-off and cron task scheduling, cancellation, startup reload. |
| `io.photon.skills` | `SkillEngineTest` | Built-in Code Reviewer, `.skill.md` loading from disk, permission gating. |
| `io.photon.learn` | `SelfEvolutionLearnerTest` | Asynchronous meta-reflection, candidate skill synthesis. |
| `io.photon.tools` | `ToolRegistryTest` | Tool execution, Groovy plugin loader, permission gating. |
| `io.photon.tools` | `SearchServiceTest` | Multi-provider fallback (Brave, Tavily, DuckDuckGo). |
| `io.photon.llm` | `LlmClientTest` | Multi-part message payloads, tool definitions, request builders. |

---

## 💻 Running the Platform

See **[SETUP.md](SETUP.md)** for the full guide (prerequisites, JDK settings, `.env` / run-configuration examples, troubleshooting).

### Quick start (command line, JDK 21 + Maven):
```bash
cp .env.example .env        # then set LLM_PROVIDER, LLM_MODEL, LLM_BASE_URL, LLM_API_KEY
mvn clean package
java --enable-preview -jar target/photon-agent-1.0.0-SNAPSHOT.jar
```
Open `http://localhost:8080`.

### In IntelliJ IDEA:
1. Open the project directory (the one containing `pom.xml`) in IntelliJ IDEA.
2. Set **Project SDK** to **Java 21** under `File > Project Structure` (the build requires exactly JDK 21 because of `--enable-preview`).
3. Select the pre-configured run configuration **PhotonServer** (working directory = project root) and click **Run**.
4. Open `http://localhost:8080`.

---

## 📄 License

Photon is released under the [MIT License](LICENSE). Copyright (c) 2026 Michael Stal (ms1963).
