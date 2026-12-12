# Photon – Setup Guide

This guide explains how to build and run Photon, either from the command line or in IntelliJ IDEA, and how to connect it to an LLM. It covers two examples: **Ollama** (a local model) and **OpenRouter** (a cloud model).

> **Do I need Python?**
> No. Photon is a **Java / Maven** project, so you don't need Python to build or run it.
> Python 3 is **optional**. You only need it if you want the agent to use the `execute_python` tool. That tool runs `python3`, so a `python3` command must be on your `PATH`. Without it, everything else works as normal.

---

## 1. Prerequisites

| Tool | Version | Required? |
|---|---|---|
| JDK | **21 (exactly 21, see below)** | yes |
| Maven | 3.9+ (or the Maven bundled with IntelliJ IDEA) | yes |
| Git | any | to clone the repository |
| IntelliJ IDEA | 2023.3 or newer (Community or Ultimate) | optional |
| Ollama | current | only for the local-LLM example |
| Python 3 | 3.9+ | optional, only for the `execute_python` tool |

### 1.1 JDK requirements (important)

`pom.xml` compiles with `<release>21</release>` **and** `--enable-preview`.
Preview features are tied to one specific JDK version. As a result, **the project builds only with JDK 21**.
Newer JDKs (22, 25, …) fail with:

```
[ERROR] invalid source release 21 with --enable-preview
```

Any JDK 21 distribution works: Eclipse Temurin, Oracle, Amazon Corretto, Azul Zulu, and so on.

**Check your JDK:**

```bash
java -version      # must report version "21.x"
mvn -v             # "Java version: 21.x" – this is the JDK Maven uses
```

**Set `JAVA_HOME`** if `mvn -v` reports a different JDK:

```bash
# macOS
export JAVA_HOME=$(/usr/libexec/java_home -v 21)

# Linux (adjust the path)
export JAVA_HOME=/usr/lib/jvm/temurin-21-jdk
export PATH="$JAVA_HOME/bin:$PATH"
```

```powershell
# Windows (PowerShell, current session; adjust the path)
$env:JAVA_HOME = "C:\Program Files\Eclipse Adoptium\jdk-21"
$env:Path = "$env:JAVA_HOME\bin;$env:Path"
```

To make the setting permanent, add the `export` lines to `~/.zshrc` / `~/.bashrc`. On Windows, set it under *System Properties → Environment Variables*.

---

## 2. Get the code

```bash
git clone https://github.com/ms1963/Photon.git
cd Photon
```

---

## 3. Build and run from the command line

```bash
# Build the executable "fat" JAR (runs all unit tests; see note below)
mvn clean package

# Run it (from the project root!)
java --enable-preview -jar target/photon-agent-1.0.0-SNAPSHOT.jar
```

When you see this line, open **http://localhost:8080** in your browser:

```
Photon Agent Platform online -> http://localhost:8080
```

Press `Ctrl+C` to stop the server.

> **Always start Photon from the project root.** It reads `./.env`, `./workspace` and `./plugins`
> relative to the **current working directory**.
> It stores its own data (memory, sessions, scheduled tasks, learned skills) in `~/.photon/`.

> **About tests:** `mvn package` also runs all unit tests; all tests pass. For a faster build you
> can add `-DskipTests`. (The JaCoCo coverage rule in `pom.xml` currently does not run, because the
> surefire `argLine` replaces the JaCoCo agent, so you will see "Skipping JaCoCo execution".)
> To run only the tests: `mvn test`. (`SearchServiceTest` makes real web requests and can take
> about 20 seconds without internet access.)

---

## 4. Build and run in IntelliJ IDEA

### 4.1 Open the project

1. **File → Open…** → select the `Photon` folder (the one that contains `pom.xml`) → **Open**.
2. If asked, choose **Trust Project**. IntelliJ detects `pom.xml` and imports it as a Maven project.
   If it doesn't, right-click `pom.xml` → **Add as Maven Project**.

### 4.2 JDK settings in IntelliJ

The JDK must be 21 in **three** places:

1. **Project SDK and language level**: **File → Project Structure… → Project**
   - **SDK:** select a JDK 21. If none is listed, use *Add SDK → Download JDK…* and pick version 21,
     for example Eclipse Temurin.
   - **Language level:** `21 (Preview) – …` (or "SDK default").
   - Under **Modules → photon-agent → Dependencies**, the *Module SDK* should be "Project SDK (21)".
2. **Maven runner JDK**: **Settings / Preferences → Build, Execution, Deployment → Build Tools → Maven → Runner**
   - **JRE:** `Use Project JDK` (or select your JDK 21 explicitly).
3. **Maven importer JDK**: **… → Build Tools → Maven → Importing**
   - **JDK for importer:** `Use Project JDK` (or JDK 21).

Optional check: **Settings → Build, Execution, Deployment → Compiler → Java Compiler** should show
target bytecode `21` for `photon-agent`, with the additional parameter `--enable-preview` (the repository's `.idea` files already set this up).

Then open the **Maven** tool window (right sidebar) → click **Reload All Maven Projects** (🔄).

### 4.3 Run configuration

The repository ships with a ready-made run configuration called **PhotonServer**. Select it in the toolbar's
run-configuration dropdown and click ▶ **Run**.

To create one yourself (or to check the existing one): **Run → Edit Configurations… → + → Application**

| Field | Value |
|---|---|
| Name | `PhotonServer` |
| JDK / JRE | Java 21 (Project SDK) |
| Module (`-cp`) | `photon-agent` |
| Main class | `io.photon.PhotonServer` |
| VM options | `--enable-preview` (*Modify options → Add VM options*) |
| Working directory | `$PROJECT_DIR$` (the project root, **important** for `.env`, `workspace/`, `plugins/`) |
| Environment variables | optional, see section 5 (*Modify options → Environment variables*) |

Click **Run** and open http://localhost:8080.

You can also build the JAR from the **Maven** tool window: *photon-agent → Lifecycle → package*.
To skip tests there, toggle the "Skip Tests" button (⚡ / crossed circle icon) first.

---

## 5. Configure the LLM provider and model

Photon reads four variables:

| Variable | Meaning | Default if not set |
|---|---|---|
| `LLM_PROVIDER` | `openai`, `openrouter`, `ollama` (any OpenAI-compatible server works) | `openai` |
| `LLM_MODEL` | model name as the provider expects it | `gpt-4o` |
| `LLM_BASE_URL` | base URL of the provider's API | `https://api.openai.com` |
| `LLM_API_KEY` | API key (sent as `Authorization: Bearer …`; leave empty for Ollama) | *(empty)* |

All providers use the **OpenAI-compatible Chat Completions API** (`…/v1/chat/completions`).
**Tip:** include `/v1` at the end of `LLM_BASE_URL`. That way the right endpoint is always used.

You can set these values in **two ways**:

### Option A: a `.env` file (recommended)

1. Copy the template in the project root:
   ```bash
   cp .env.example .env          # Windows: copy .env.example .env
   ```
2. Edit `.env` (examples below).

How Photon reads `.env`:
- It looks for the file **only in the current working directory** (`./.env`). That is the project root when you
  follow sections 3 or 4.
- The format is one `KEY=value` per line. Lines starting with `#` are ignored. Values may be wrapped in double quotes (`"…"`).
  Don't use an `export ` prefix, and don't put comments at the end of a line.
- **Real environment variables take precedence** over values in `.env`.
- `.env` is listed in `.gitignore`, so your API key won't be committed. Never commit real keys.

### Option B: environment variables in the IntelliJ run configuration

**Run → Edit Configurations… → PhotonServer → Environment variables** → click the 📝 icon and add the
variables one by one, or paste them as a single line separated by semicolons:

```
LLM_PROVIDER=openrouter;LLM_MODEL=openai/gpt-4o-mini;LLM_BASE_URL=https://openrouter.ai/api/v1;LLM_API_KEY=sk-or-v1-YOUR_KEY_HERE
```

Values set here override the ones in `.env`. On the command line you can do the same with
`export LLM_MODEL=…` (macOS/Linux) or `$env:LLM_MODEL="…"` (PowerShell) before you run `java -jar …`.

---

### Example 1: Ollama with `gemma4:12b` (local, free, no API key)

1. Install Ollama from https://ollama.com/download.
2. Download the model and make sure the Ollama server is running:
   ```bash
   ollama pull gemma4:12b
   ollama serve          # not needed if the Ollama desktop app is already running
   ```
   Quick check: `curl http://localhost:11434/v1/models` should list `gemma4:12b`.
3. `.env`:
   ```dotenv
   LLM_PROVIDER=ollama
   LLM_MODEL=gemma4:12b
   LLM_BASE_URL=http://localhost:11434/v1
   LLM_API_KEY=
   ```
   (`LLM_BASE_URL=http://localhost:11434` also works. With provider `ollama`, Photon adds `/v1` itself.)

   Or as an IntelliJ environment-variable line:
   ```
   LLM_PROVIDER=ollama;LLM_MODEL=gemma4:12b;LLM_BASE_URL=http://localhost:11434/v1
   ```

With `ollama`, Photon uses its built-in local embedding model for memory, so no embeddings endpoint is needed.

### Example 2: OpenRouter with `openai/gpt-4o-mini` (cloud)

1. Create an account at https://openrouter.ai, add credits, and create a key under **Keys**.
   The key starts with `sk-or-v1-…`.
2. `.env`:
   ```dotenv
   LLM_PROVIDER=openrouter
   LLM_MODEL=openai/gpt-4o-mini
   LLM_BASE_URL=https://openrouter.ai/api/v1
   LLM_API_KEY=sk-or-v1-YOUR_KEY_HERE
   ```
   Or as an IntelliJ environment-variable line:
   ```
   LLM_PROVIDER=openrouter;LLM_MODEL=openai/gpt-4o-mini;LLM_BASE_URL=https://openrouter.ai/api/v1;LLM_API_KEY=sk-or-v1-YOUR_KEY_HERE
   ```

On OpenRouter, model names always include the vendor prefix (`openai/…`, `anthropic/…`, `google/…`).

---

## 6. Optional settings

| Variable | Purpose | Works in `.env`? |
|---|---|---|
| `TELEGRAM_BOT_TOKEN` | Telegram channel | yes |
| `EMAIL_HOST`, `EMAIL_USER`, `EMAIL_PASS` | E-mail (IMAP/SMTP) channel | yes |
| `DISCORD_BOT_TOKEN`, `SLACK_BOT_TOKEN` | Discord / Slack channels | yes |
| `DISCORD_CHANNEL_ID`, `DISCORD_WEBHOOK_URL`, `SLACK_CHANNEL_ID`, `SLACK_WEBHOOK_URL` | Discord / Slack target | **no**, real environment variable only |
| `PHOTON_API_KEY` | protects `/api/*` with a token (Bearer / `X-API-Key`) | **no**, real environment variable only (or VM option `-Dphoton.api.key=…`) |
| `BRAVE_SEARCH_API_KEY`, `TAVILY_API_KEY` | better web search (otherwise DuckDuckGo) | **no**, real environment variable only |

"Real environment variable" means: set it in the IntelliJ run configuration (section 5, option B) or with `export`
in your shell. Any channel without its credentials simply stays in *STANDBY*.

---

## 7. Troubleshooting

| Problem | Fix |
|---|---|
| `invalid source release 21 with --enable-preview` | You are building with a JDK other than 21. Fix `JAVA_HOME` (`mvn -v`) or the Project SDK / Maven Runner JRE in IntelliJ (section 4.2). |
| `release version 21 not supported` / `UnsupportedClassVersionError` | The JDK is older than 21. Install JDK 21. |
| `mvn: command not found` | Install Maven (`brew install maven`, `sdk install maven`, `apt install maven`) or use the Maven tool window in IntelliJ. |
| Build fails with test failures or a JaCoCo coverage error | Check that you use JDK 21 and run from the project root. To get a runnable JAR anyway, build with `mvn clean package -DskipTests` (see the note in section 3). |
| `Address already in use` / port 8080 busy | Another program is using port 8080. Stop it; the port is fixed in `PhotonServer.java`. |
| Agent answers `LLM call failed [401]` | `LLM_API_KEY` is missing or wrong (OpenRouter), or the key has no credits. |
| `LLM call failed [404]` or a model-not-found error | Check `LLM_MODEL` (OpenRouter: `openai/gpt-4o-mini`; Ollama: run `ollama list`) and make sure `LLM_BASE_URL` ends with `/v1`. |
| `Connection refused` to `localhost:11434` | Ollama isn't running. Run `ollama serve` or start the Ollama app. |
| Ollama: `… does not support tools` | Photon sends tool definitions, so use a model with tool support (for example `gemma4:12b`, `qwen3`, `llama3.1`). Update Ollama if needed. |
| Ollama is very slow or runs out of memory | A 12B model needs roughly 8–10 GB of free RAM/VRAM. Try a smaller model. |
| My `.env` values are ignored | Start Photon from the project root (IntelliJ: working directory `$PROJECT_DIR$`). Check that no environment variable with the same name overrides it. Write lines as `KEY=value` without `export`. |
| `execute_python` fails | Install Python 3 and make sure the `python3` command is on your `PATH`. |
| IntelliJ shows red imports | Click **Reload All Maven Projects** in the Maven tool window, and check that the Project SDK is 21. |
