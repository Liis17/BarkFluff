# Service logs and trace context

Hosts using `AddBarkFluffSerilog` configure Console, Seq, and Lognara as independent sinks.
The root-level flags default to Console on, Seq on, and Lognara off. The 15 Settings-backed
services read the flags for their own `ServiceId`; there is no shared/global flag inheritance.
Changes take effect at process startup, so restart the affected host after changing them.

## Configure sinks

The Settings catalog exposes these root-level flags in each of the 15 service scopes:

| Key | Default | Meaning |
| --- | --- | --- |
| `ConsoleOutput` | `true` | Write Information-and-higher events to the console. |
| `SeqEnable` | `true` | Send events to Seq. |
| `LognaraEnable` | `false` | Send events to the Lognara HTTP agent. |

The flags are independent rather than a single backend selector, so any combination can be
configured. For example, `SeqEnable=true` and `LognaraEnable=true` select both remote backends.
Change them through
the existing Settings/AdminPanel configuration API for Settings-backed hosts. Precedence for
logging and agent configuration is command line, environment, matching Settings values, then local
configuration; this applies only to logging flags and Lognara agent URL/executable keys. Container
environment variables use the same root flag names, for example `SeqEnable=false`. `Seq:ServerUrl` continues
to default to `http://seq:5341`.

The 15 Settings-backed scopes are Identity, Users, Beacon, Notifications, Files, Messages,
FastAuth, Updates, Onliner, CloudMessaging, Web, Developers, Calls, Bots, and Federation.
Settings, Setup, Navigator, ClientStorage, and WebServer use local configuration; AdminPanel also
uses local flags while loading `ServiceId.Unknown`. For these local-startup hosts, command-line
and environment overrides still take precedence. The legacy `Logging:Backend` value is no longer
used to choose sinks; its existing row and history are retained.

Settings initializes its logger before the Settings database is ready, so startup events use its
local flags; saved Settings values cannot retroactively change those events.

Each .NET container can run an embedded HTTP-only Lognara agent beside the application. The
application sends events to `http://127.0.0.1:7400/v1/logs`; configure `Lognara:AgentExecutable`
with the executable path to enable it. When unset, the application uses an externally managed agent.
Compose explicitly sets this path to `/usr/local/bin/lognara-agent`. The agent gets its relay URL
and relay token from native `LOGNARA_*` environment variables; Lognara core credentials stay with
the relay. The application does not capture its own stdout. Agent diagnostics go to the container
console only when `ConsoleOutput` is on, and are not sent back through the application's logger.
The global `Lognara:AgentUrl` defaults to the loopback URL above and can be overridden locally or
through CLI/environment configuration. When `Lognara:AgentExecutable` is set, this URL must remain
the loopback endpoint; URL overrides apply when using an external agent.

## Generated Compose deployment

Deployment Compose files and `.env` values are generated into the operator's private output folder
by BarkFluff Builder; deployment examples are not stored under `Docker/`. With Lognara enabled,
configure the Core URL, relay-to-Core token and source registrations in that folder's `.env`. Each
enabled application or infrastructure source needs its own agent-to-relay token in the matching
`*_LOGNARA_RELAY_TOKEN` entry. Do not reuse tokens between sources. Compose does not create
Core/Dock registrations.

The generated node uses one `lognara-relay`. It requires `LOGNARA_CORE_URL` and
`LOGNARA_RELAY_CORE_TOKEN`; `LOGNARA_SERVER` identifies the captured node. `LOGNARA_BACKEND`
defaults to `barkfluff`, `LOGNARA_RELAY_URL` defaults to
`http://lognara-relay:7401/v1/batches`, and `LOGNARA_ENVIRONMENT` is optional. Core credentials
stay on the relay; application and infrastructure agents receive the relay URL and their own source
tokens. The app-to-agent HTTP endpoint and relay port are not published on the host.

For a first install, start the generated setup Compose in the generated folder, complete Settings
setup, then stop setup without deleting persistent data and run `bash ./update-all.sh`. On an
existing installation, run that root script directly. It validates Compose, pulls non-buildable
images, rebuilds enabled Lognara/infrastructure images with `--pull`, starts the full project with
`--remove-orphans`, and prints `ps --all`. This covers BarkFluff services and configured
PostgreSQL/bootstrap, Redis, RabbitMQ, LiveKit, Seq, optional MinIO and Nginx agents in one
deployment action. Do not run it against a host that contains another Compose project with the same
project name.

Each service can independently enable its Lognara agent. Enabled infrastructure Dockerfiles wrap
the original entrypoint and command. Application and agent buffers use separate named volumes at
`/app/logs` and `/var/lib/lognara-agent/spool`; the relay has its own spool. Preserve those volumes
if queued events must survive container replacement. Run `python3 Docker/Lognara/update-agent.py` before publishing backend images to verify both archives and refresh the repository pins. Default builds download the pinned Lognara agent
release and verify the published amd64/arm64 SHA-256 before extraction. The agent version and
checksums are kept in sync between Builder, `Docker/Lognara/Dockerfile.infrastructure`, and
`Docker/Lognara/agent/`. The generated `update-all.sh` also refreshes the infrastructure agent from the latest stable GitHub agent release and checks the archive digest before extraction. Published application images receive their agent at build time.

The generated environment defaults application flags to Lognara off, Seq on, and Console on. Set
service-prefixed variables to change them, such as `BEACON_LOGNARA_ENABLE=false`,
`BEACON_SEQ_ENABLE=true`, and `BEACON_CONSOLE_OUTPUT=true` to use Seq for Beacon. A missing relay
token or agent readiness failure prevents a .NET host with Lognara enabled from starting. A relay
or Core outage keeps events in agent/relay spools for retry. During shutdown, Serilog flushes before
the embedded agent receives SIGTERM. Agent diagnostics appear on the Docker console only when
`ConsoleOutput` is enabled; they do not re-enter the application logger.

## Event format and buffering

The shared logger uses `Serilog.Sinks.Lognara` 0.1.2 rather than a project-specific HTTP formatter.
The sink sends the message, level, timestamp, exception, structured properties, and trace/span IDs
when present. Its JSON events put canonical `trace_id` and `span_id` at the top level; parent span,
request ID, and business correlation ID remain under `attributes`. Metrics remain under
`attributes.Metrics` in schema v2. The exception is sent as a top-level string and stored under
attributes by the relay. The existing activity enricher supplies W3C trace IDs when available.

The sink batches events in the background (up to 100 events and a 1 MiB target payload) and retries
delivery errors. BarkFluff configures a disk queue for the application sink at `logs/lognara-buffer`:
up to four files of about 16 MiB each, plus bookkeeping files. The last event may slightly exceed
the file size; when the file limit is reached, the oldest files are removed. Events larger than
256 KiB UTF-8 are dropped. Without a disk path, the in-memory queue is limited to 16 MiB of
serialized events and drops new events when full. The application queue is separate from the agent
spool at `/var/lib/lognara-agent/spool`; the Seq sink retains its existing 100 MiB disk buffer.
These are bounded delivery queues, not unlimited audit storage. Switching a sink off does not drain
its queue.

Version 0.1.2 fixes the LF/CRLF blank-line framing issue for new disk-buffer writes. Updating the
package does not repair queue files already written by 0.1.1. If such files still contain unsent
records, stop the application and preserve the complete buffer directory, including bookkeeping
files, for separate recovery; do not expect the update to drain those old files.

The AdminPanel's log browser, compression and metric rollups still read Seq. With Lognara-only
selected, use Lognara Dock for new service logs and metrics; the panel is not a Lognara query client.

## Trace propagation

An HTTP middleware registered through `IStartupFilter` encloses HTTP endpoints and all gRPC
shapes, including unary exception handling and streaming cancellation. It preserves the current
ASP.NET Activity, scopes RequestId and an incoming `X-Correlation-ID`, and creates a fallback
Activity only when needed. Startup and periodic metric summaries may have no request trace.

A hosted ActivityListener enables propagation for ASP.NET Core, HttpClient, gRPC client and
MassTransit with `PropagationData` sampling. It collects no span payload and installs no exporter.
Outbound HTTP/gRPC and messaging use their existing library propagation mechanisms, including
MassTransit 8.5.9's own diagnostic headers. XAuth and public proto/event payloads are unchanged.
Business X-Correlation-ID is scoped locally; it is not a new cross-service wire contract.

Messages and Federation persist `TraceParent`, `TraceState` and optional business `CorrelationId`
beside their outbox payloads. Dispatch/retry restores that parent with a new span; old rows without
context start independent traces. Federation batches only rows with the same persisted context
in one RPC, so mixed contexts can increase the number of calls. Existing claim, lease and per-chat
ordering remain intact. Signed federation payloads remain unchanged.

The additive `20261019211114_AddOutboxTraceContext` migrations for Messages and Federation add
three nullable text columns. Their existing service startup applies pending migrations: plan the
schema upgrade before restarting these services. The development task generates and validates
migrations without applying them to a working database. Existing binaries tolerate the added
columns; legacy outbox rows remain deliverable.
