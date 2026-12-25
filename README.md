# Araisan Meme Server

A lightweight, high-performance WebSocket pub/sub event bridge built using Kotlin Multiplatform and Ktor (CIO engine).
Any service can subscribe to topics and publish messages to them.

## Features

- **Topic-based Pub/Sub**: Clients subscribe to named topics and only receive messages published to those topics.
- **HTTP Publishing**: Services that don't keep a WebSocket open can `POST` the same JSON publish frame.
- **Native Performance**: Compiles to native executables for Linux, macOS, and Windows using Kotlin/Native.
- **Code Quality**: Enforced code style using [Spotless](https://github.com/diffplug/spotless)
  and [Ktlint](https://pinterest.github.io/ktlint/).

## Getting Started

### Prerequisites

- JDK 25 (the current LTS) to run Gradle. [Nix](https://nixos.org) with flakes brings it (pinned in `flake.lock`),
  or use your own. `gradle/gradle-daemon-jvm.properties` makes Gradle run on a JDK 25 it finds and fail without one.
  The bridge itself is a native binary and needs no JVM.

### Building with Nix

CI and the server build the release binary the same way:

```bash
nix run .#build                                  # build/bin/host/releaseExecutable/araisan-meme-server.kexe
nix run .#build -- linkReleaseExecutableHost hostTest   # any Gradle tasks
nix develop                                      # a shell with the same JDK, for ./gradlew (or direnv: .envrc)
```

Nix pins only the toolchain. Gradle still resolves the dependencies from `gradle/libs.versions.toml`, so
Dependabot's Gradle updates need nothing extra, and its `nix` updates bump `flake.lock`. Both merge by themselves
once the `build` check passes (`.github/workflows/dependabot-automerge.yml`).

### Deployment

dhole runs the bridge as the nanoda app `meme-bridge`. Every night `meme-bridge-update.timer` runs
`deploy/dhole/update.sh`, which fast-forwards dhole's checkout to `master`, builds it with `nix run .#build` when
that commit isn't live yet, and deploys it with `nanoda deploy meme-bridge --id <commit>`. Back:
`nanoda rollback meme-bridge`. See the comments in `deploy/dhole/` for details.

### Building the Project

To build the native executable and run all checks (including linting):

```bash
./gradlew build
```

### Running the Server

You can run the server directly using Gradle:

```bash
./gradlew runDebugExecutableHost
```

The server starts by default on `0.0.0.0:8080`.

#### Command Line Arguments

The server accepts the following optional arguments:

- `-port=XXXX`: Specify the port to listen on (default: 8080).
- `-host=X.X.X.X`: Specify the host address (default: 0.0.0.0).
- `-max-message-bytes=N`: Largest message accepted from a client, in bytes (default: 1048576, which is 1 MiB).

Example:

```bash
./gradlew runDebugExecutableHost --args="-port=9090 -host=127.0.0.1"
```

### Code Style & Formatting

This project uses Spotless for code formatting. Formatting is automatically applied during the build process, but you
can also run it manually:

```bash
./gradlew spotlessApply
```

## API

### `WS /ws`

Every frame is a JSON object with an `op` field. Topics are any non-blank string of at most 256 characters; using
`/` to namespace them per service (e.g. `araisan-meme/control`) is a convention, not a requirement.

Client → bridge:

```json
{"op": "subscribe",   "topic": "araisan-meme/control"}
{"op": "unsubscribe", "topic": "araisan-meme/control"}
{"op": "publish",     "topic": "araisan-meme/control", "data": {"any": "json"}}
{"op": "publish",     "topic": "araisan-meme/control", "data": {"any": "json"}, "echo": false}
```

Bridge → client:

```json
{"op": "message", "topic": "araisan-meme/control", "seq": 42, "data": {"any": "json"}}
{"op": "error",   "message": "Invalid topic"}
```

- **Ordering:** the bridge numbers every message with a per-topic `seq`, starting at 1 and increasing by one.
  Every subscriber receives a topic's messages in increasing `seq` order, so all subscribers see the same sequence.
  Clients can keep the last `seq` they applied and ignore anything that is not newer. A gap in `seq` only means
  messages were published while the client wasn't subscribed.
- **Restarts:** `seq` starts over from 1 when the bridge restarts. That closes every connection, so clients should
  reset their last-seen `seq` whenever they reconnect.
- **Echo:** a publisher that is subscribed to the topic receives its own message too, with the same `seq` as everyone
  else. Send `"echo": false` to opt out.
- **Slow clients:** each connection has its own outbox of up to 1024 messages, so a slow client never delays anyone
  else. A client whose outbox overflows is disconnected with close code 1013 (try again later).
- **Dead clients:** the bridge pings every connection every 15 seconds and drops it if no pong arrives within
  60 seconds. Browsers answer by themselves, but some libraries only do so while the program is reading, so keep
  reading even if you only publish, or use `POST /publish`.
- **Message size:** a message over `-max-message-bytes` is not published, and the bridge closes the connection.
- Delivery is fire-and-forget; nothing is stored for subscribers that connect later.

### `POST /publish`

Publishes without holding a WebSocket open. The body is the same `publish` frame used over the WebSocket.
Responds `202 Accepted` with `{"op":"published","topic":"…","seq":42}`, or `400 Bad Request` if the body is not a
valid publish frame or the topic is invalid, or `413 Payload Too Large` if it is over `-max-message-bytes`.

```bash
curl -X POST localhost:8080/publish \
  -d '{"op":"publish","topic":"araisan-meme/control","data":{"type":"playback_control","action":"pause"}}'
```

## Project Structure

- `src/commonMain/kotlin`: Contains the core logic (Main, Routing, WebSocket handling, Protocol and TopicBroker).
- `src/commonTest/kotlin`: Integration tests running against a real CIO server.
- `build.gradle.kts`: Build configuration and target definitions.
- `.editorconfig`: Ktlint and IntelliJ IDEA configuration.
