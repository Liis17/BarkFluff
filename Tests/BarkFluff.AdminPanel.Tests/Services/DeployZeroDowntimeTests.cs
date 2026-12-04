using System.Globalization;
using System.Text.Json;

using Barkfluff.AdminPanel.Data;
using Barkfluff.AdminPanel.Models;
using Barkfluff.AdminPanel.Services;

using Microsoft.Extensions.Caching.Memory;
using Microsoft.Extensions.Configuration;
using Microsoft.Extensions.Logging.Abstractions;
using Microsoft.Extensions.Options;

using Xunit;

namespace BarkFluff.AdminPanel.Tests.Services;

[Collection("LiteDb")]
public class DeployZeroDowntimeTests
{
    private static readonly DateTime Started = new(2026, 12, 4, 10, 0, 0, DateTimeKind.Utc);
    private const string Ref = FakeDockerEngine.MessagesRef;

    [Fact]
    public async Task Update_StartsCandidateBesideOld_AndStopsOldOnlyAfterReadinessAndSettle()
    {
        using var history = new TempDeployHistory();
        var engine = new FakeDockerEngine();
        var probe = new ScriptedReadinessProbe(HealthyWithFreshSnapshots());

        var (job, _) = await RunUpdateAsync(engine, ZeroDowntimeOptions(), probe, history.Path);

        Assert.Equal(DeployJobState.Completed, job.State);
        var step = Assert.Single(job.Steps);
        Assert.Equal(ZeroDowntimePhase.Done, step.Phase);
        Assert.False(step.RolledBack);

        // два разных снимка готовности подряд и повторная проверка перед остановкой старой версии
        Assert.Equal(3, probe.Calls);
        Assert.Equal("172.20.0.5", Assert.Single(probe.Addresses.Distinct()));

        var pull = engine.Commands.FindIndex(args => args.Contains("pull"));
        var scale = engine.Commands.FindIndex(args => args.Contains("--scale"));
        var stop = engine.Commands.FindIndex(args => args[0] == "stop");
        Assert.True(pull >= 0 && pull < scale && scale < stop, "порядок: pull → up --scale → stop");
        Assert.Equal(new[] { "stop", "-t", "45", "old000000001" }, engine.Commands[stop]);
        Assert.Equal(new[] { "rm", "old000000001" }, engine.Commands[stop + 1]);
        Assert.DoesNotContain(engine.Commands, args => args.Contains("--force-recreate"));

        Assert.False(engine.ContainerExists("old000000001"));
        Assert.True(engine.IsRunning("cand00000001"));
    }

    [Fact]
    public async Task Degraded_Candidate_RollsBack_AndOldStaysRunning()
    {
        using var history = new TempDeployHistory();
        var engine = new FakeDockerEngine();
        var probe = new ScriptedReadinessProbe(() => new ReadinessObservation("degraded", Started.AddSeconds(5)));

        var (job, _) = await RunUpdateAsync(engine, ZeroDowntimeOptions(readyTimeoutSeconds: 0), probe, history.Path);

        Assert.Equal(DeployJobState.Failed, job.State);
        var step = Assert.Single(job.Steps);
        Assert.True(step.RolledBack);
        Assert.Equal(ZeroDowntimePhase.Recovered, step.Phase);
        Assert.Contains("readiness=degraded", step.Message);
        Assert.Contains("Работает прежняя версия", step.Message);
        AssertOldKeptAndCandidateRemoved(engine);
    }

    [Fact]
    public async Task Crash_looping_candidate_rolls_back_without_probing()
    {
        using var history = new TempDeployHistory();
        var engine = new FakeDockerEngine { CandidateState = "restarting" };
        var probe = new ScriptedReadinessProbe(() => null);

        var (job, _) = await RunUpdateAsync(engine, ZeroDowntimeOptions(readyTimeoutSeconds: 0), probe, history.Path);

        Assert.Equal(DeployJobState.Failed, job.State);
        Assert.Contains("crash-loop", Assert.Single(job.Steps).Message);
        Assert.Equal(0, probe.Calls);
        AssertOldKeptAndCandidateRemoved(engine);
    }

    [Fact]
    public async Task Candidate_restarted_by_restart_policy_fails_at_once_even_when_running()
    {
        using var history = new TempDeployHistory();
        var engine = new FakeDockerEngine { CandidateRestartCount = 3 };
        var probe = new ScriptedReadinessProbe(HealthyWithFreshSnapshots());

        var (job, _) = await RunUpdateAsync(engine, ZeroDowntimeOptions(readyTimeoutSeconds: 0), probe, history.Path);

        Assert.Equal(DeployJobState.Failed, job.State);
        var step = Assert.Single(job.Steps);
        Assert.Contains("crash-loop", step.Message);
        Assert.Equal(0, probe.Calls);
        AssertOldKeptAndCandidateRemoved(engine);
    }

    [Fact]
    public async Task Readiness_snapshot_older_than_candidate_start_is_not_accepted()
    {
        using var history = new TempDeployHistory();
        var engine = new FakeDockerEngine();
        var probe = new ScriptedReadinessProbe(() => new ReadinessObservation("healthy", Started.AddMinutes(-5)));

        var (job, _) = await RunUpdateAsync(engine, ZeroDowntimeOptions(readyTimeoutSeconds: 0), probe, history.Path);

        Assert.Equal(DeployJobState.Failed, job.State);
        Assert.Contains("снимок readiness старше запуска новой версии", Assert.Single(job.Steps).Message);
        AssertOldKeptAndCandidateRemoved(engine);
    }

    [Fact]
    public async Task Service_with_two_containers_is_blocked_without_any_action()
    {
        using var history = new TempDeployHistory();
        var engine = new FakeDockerEngine(oldMessagesContainers: 2);
        var probe = new ScriptedReadinessProbe(HealthyWithFreshSnapshots());

        var (job, _) = await RunUpdateAsync(engine, ZeroDowntimeOptions(), probe, history.Path);

        Assert.Equal(DeployJobState.Failed, job.State);
        Assert.Contains("2 контейнеров", Assert.Single(job.Steps).Message);
        Assert.DoesNotContain(engine.Commands, args => args.Contains("pull") || args.Contains("--scale") || args[0] == "stop");
        Assert.Equal(0, probe.Calls);
    }

    [Fact]
    public async Task History_write_failure_blocks_pulling_and_stopping_old()
    {
        var directory = Path.Combine(Path.GetTempPath(), $"adminpanel-zero-downtime-dir-{Guid.NewGuid():N}");
        Directory.CreateDirectory(directory);
        try
        {
            var engine = new FakeDockerEngine();
            var probe = new ScriptedReadinessProbe(HealthyWithFreshSnapshots());

            var (job, _) = await RunUpdateAsync(engine, ZeroDowntimeOptions(), probe, directory);

            Assert.Equal(DeployJobState.Failed, job.State);
            Assert.Contains("записать историю", Assert.Single(job.Steps).Message);
            Assert.DoesNotContain(engine.Commands, args => args[0] == "stop" || args.Contains("--scale") || args.Contains("pull"));
            Assert.True(engine.ContainerExists("old000000001"));
        }
        finally
        {
            Directory.Delete(directory, recursive: true);
        }
    }

    [Fact]
    public async Task Non_applicable_service_keeps_legacy_force_recreate_path()
    {
        using var history = new TempDeployHistory();
        var engine = new FakeDockerEngine
        {
            ComposeConfig = """{"services":{"messages":{"container_name":"messages"}}}"""
        };
        var probe = new ScriptedReadinessProbe(HealthyWithFreshSnapshots());

        var (job, _) = await RunUpdateAsync(engine, ZeroDowntimeOptions(), probe, history.Path);

        Assert.Equal(DeployJobState.Completed, job.State);
        Assert.Contains(engine.Commands, args => args.Contains("--force-recreate"));
        Assert.DoesNotContain(engine.Commands, args => args.Contains("--scale"));
        Assert.Equal(0, probe.Calls);
    }

    [Fact]
    public async Task Restart_after_candidate_started_removes_candidate_and_keeps_old()
    {
        using var history = new TempDeployHistory();
        var engine = new FakeDockerEngine();
        engine.SeedCandidate("cand00000001", "sha256:new", "running");
        SeedInterrupted(history.Path, Interrupted("WaitingReady", candidateId: "cand00000001"));

        var (job, _) = await RecoverAsync(engine, history.Path, new ScriptedReadinessProbe(() => null));

        var step = Assert.Single(job.Steps);
        Assert.True(step.RolledBack);
        Assert.Contains("новая версия удалена, работает прежняя", step.Message);
        Assert.Equal(new[] { "stop", "-t", "45", "cand00000001" }, engine.Commands.Single(args => args[0] == "stop"));
        Assert.Contains(engine.Commands, args => args.SequenceEqual(["tag", "sha256:old", Ref]));
        AssertOldKeptAndCandidateRemoved(engine);
    }

    [Fact]
    public async Task Restart_before_candidate_id_was_written_finds_candidate_by_labels_and_image()
    {
        using var history = new TempDeployHistory();
        var engine = new FakeDockerEngine();
        engine.SeedCandidate("cand00000001", "sha256:new", "running");
        SeedInterrupted(history.Path, Interrupted("StartingCandidate", candidateId: null));

        var (job, _) = await RecoverAsync(engine, history.Path, new ScriptedReadinessProbe(() => null));

        Assert.Contains("новая версия удалена", Assert.Single(job.Steps).Message);
        Assert.False(engine.ContainerExists("cand00000001"));
        Assert.True(engine.IsRunning("old000000001"));
    }

    [Fact]
    public async Task Restart_on_stopping_old_with_ready_candidate_finishes_stop_of_old()
    {
        using var history = new TempDeployHistory();
        var engine = new FakeDockerEngine();
        engine.SeedCandidate("cand00000001", "sha256:new", "running");
        SeedInterrupted(history.Path, Interrupted("StoppingOld", candidateId: "cand00000001"));
        var probe = new ScriptedReadinessProbe(() => new ReadinessObservation("healthy", Started.AddSeconds(5)));

        var (job, _) = await RecoverAsync(engine, history.Path, probe);

        Assert.Contains("прежняя версия остановлена", Assert.Single(job.Steps).Message);
        Assert.False(engine.ContainerExists("old000000001"));
        Assert.True(engine.IsRunning("cand00000001"));
        Assert.Equal(new[] { "rm", "old000000001" }, engine.Commands.Single(args => args[0] == "rm"));
    }

    [Fact]
    public async Task Restart_on_stopping_old_with_unready_candidate_removes_candidate_and_keeps_old()
    {
        using var history = new TempDeployHistory();
        var engine = new FakeDockerEngine();
        engine.SeedCandidate("cand00000001", "sha256:new", "running");
        SeedInterrupted(history.Path, Interrupted("StoppingOld", candidateId: "cand00000001"));
        var probe = new ScriptedReadinessProbe(() => new ReadinessObservation("down", Started.AddSeconds(5)));

        var (job, _) = await RecoverAsync(engine, history.Path, probe, readyTimeoutSeconds: 0);

        Assert.Contains("новая версия удалена, работает прежняя", Assert.Single(job.Steps).Message);
        AssertOldKeptAndCandidateRemoved(engine);
    }

    [Fact]
    public async Task Restart_while_pulling_restores_old_tag_and_keeps_old()
    {
        using var history = new TempDeployHistory();
        var engine = new FakeDockerEngine();
        // compose pull уже перемаркировал тег на новый образ до падения панели
        engine.SetTag(Ref, "sha256:new");
        SeedInterrupted(history.Path, Interrupted("Pulling", candidateId: null));

        var (job, _) = await RecoverAsync(engine, history.Path, new ScriptedReadinessProbe(() => null));

        Assert.Contains("до запуска новой версии", Assert.Single(job.Steps).Message);
        Assert.Equal("sha256:old", engine.ImageOf(Ref));
        Assert.DoesNotContain(engine.Commands, args => args[0] is "stop" or "rm");
        Assert.True(engine.IsRunning("old000000001"));
    }

    [Fact]
    public async Task Stop_while_waiting_for_readiness_is_recovered_by_next_start()
    {
        using var history = new TempDeployHistory();
        var engine = new FakeDockerEngine();

        // Штатная остановка панели посреди WaitingReady: задача остаётся Failed, кандидат запущен
        await StopOnFirstProbeAsync(engine, history.Path, ZeroDowntimeOptions(readyPollSeconds: 1), () => null, enqueueUpdate: true);
        Assert.True(engine.ContainerExists("cand00000001"));
        Assert.DoesNotContain(engine.Commands, args => args[0] is "tag");

        var (job, _) = await RecoverAsync(engine, history.Path, new ScriptedReadinessProbe(() => null), readyTimeoutSeconds: 0);

        Assert.Equal(DeployJobState.Failed, job.State);
        var step = Assert.Single(job.Steps);
        Assert.True(step.RolledBack);
        Assert.Equal(ZeroDowntimePhase.Recovered, step.Phase);
        Assert.Contains("новая версия удалена, работает прежняя", step.Message);
        AssertOldKeptAndCandidateRemoved(engine);
    }

    [Fact]
    public async Task Restart_during_recovery_is_resumed_by_the_next_start()
    {
        using var history = new TempDeployHistory();
        var engine = new FakeDockerEngine();
        engine.SeedCandidate("cand00000001", "sha256:new", "running");
        SeedInterrupted(history.Path, Interrupted("StoppingOld", candidateId: "cand00000001"));
        var notReady = () => new ReadinessObservation("down", Started.AddSeconds(5));

        // Первый запуск прерван на ожидании готовности кандидата во время восстановления
        await StopOnFirstProbeAsync(engine, history.Path, ZeroDowntimeOptions(readyPollSeconds: 1), notReady, enqueueUpdate: false);
        Assert.True(engine.ContainerExists("cand00000001"));
        Assert.DoesNotContain(engine.Commands, args => args[0] is "stop" or "rm");

        // Второй запуск доводит восстановление до конца: кандидат не готов — удаляется, прежняя остаётся
        var (job, _) = await RecoverAsync(engine, history.Path, new ScriptedReadinessProbe(notReady), readyTimeoutSeconds: 0);
        Assert.Equal(ZeroDowntimePhase.Recovered, Assert.Single(job.Steps).Phase);
        AssertOldKeptAndCandidateRemoved(engine);

        // Третий запуск: фаза закрыта, docker-команд восстановления нет
        var commandsBefore = engine.Commands.Count;
        await RecoverAsync(engine, history.Path, new ScriptedReadinessProbe(() => null));
        Assert.DoesNotContain(engine.Commands.Skip(commandsBefore), args => args[0] is "stop" or "rm" or "tag");
    }

    /// <summary>
    /// Запустить панель, выполнить шаг до первого вызова пробы готовности и остановить её — как при штатной остановке.
    /// </summary>
    private static async Task StopOnFirstProbeAsync(
        FakeDockerEngine engine,
        string historyPath,
        DeployOptions options,
        Func<ReadinessObservation?> reply,
        bool enqueueUpdate)
    {
        var probed = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var probe = new ScriptedReadinessProbe(() =>
        {
            probed.TrySetResult();
            return reply();
        });

        using var cache = new MemoryCache(new MemoryCacheOptions());
        using var history = new DeployJobDbContext(historyPath);
        var service = CreateService(CreateDockerService(engine, cache), history, options, probe);

        await service.StartAsync(CancellationToken.None);
        if (enqueueUpdate)
            service.EnqueueUpdate(["messages"]);
        await probed.Task.WaitAsync(TimeSpan.FromSeconds(30));
        await service.StopAsync(CancellationToken.None);
    }

    private static void AssertOldKeptAndCandidateRemoved(FakeDockerEngine engine)
    {
        Assert.True(engine.IsRunning("old000000001"), "прежняя версия должна продолжать работать");
        Assert.False(engine.ContainerExists("cand00000001"), "новая версия должна быть удалена");
        Assert.Contains(engine.Commands, args => args.SequenceEqual(["tag", "sha256:old", Ref]));
        Assert.DoesNotContain(engine.Commands, args => args[0] == "stop" && args[^1] == "old000000001");
    }

    private static DeployOptions ZeroDowntimeOptions(int readyTimeoutSeconds = 60, int readyPollSeconds = 0) => new()
    {
        ZeroDowntime = true,
        DnsSettleSeconds = 0,
        ReadyTimeoutSeconds = readyTimeoutSeconds,
        ReadyPollSeconds = readyPollSeconds
    };

    /// <summary>Каждый опрос возвращает более свежий снимок: два разных подряд и затем ещё один</summary>
    private static Func<ReadinessObservation?> HealthyWithFreshSnapshots()
    {
        var calls = 0;
        return () => new ReadinessObservation("healthy", Started.AddSeconds(5 + 3 * calls++));
    }

    private static DeployJobRecord Interrupted(string phase, string? candidateId) => new()
    {
        Id = Guid.NewGuid(),
        Kind = "Update",
        State = "Running",
        CreatedAtUtc = Started.AddMinutes(-5),
        StartedAtUtc = Started.AddMinutes(-4),
        Steps =
        [
            new DeployStepRecord
            {
                Service = "messages",
                State = "InProgress",
                Phase = phase,
                OldContainerIds = ["old000000001"],
                OldImageId = "sha256:old",
                OldReference = Ref,
                ExpectedImageId = "sha256:new",
                CandidateId = candidateId
            }
        ]
    };

    private static void SeedInterrupted(string path, DeployJobRecord record)
    {
        using var db = new DeployJobDbContext(path);
        db.Jobs.Upsert(record);
    }

    private static async Task<(DeployJob Job, FakeDockerEngine Engine)> RunUpdateAsync(
        FakeDockerEngine engine,
        DeployOptions options,
        ICandidateReadinessProbe probe,
        string historyPath)
    {
        using var cache = new MemoryCache(new MemoryCacheOptions());
        var docker = CreateDockerService(engine, cache);
        using var history = new DeployJobDbContext(historyPath);
        var service = CreateService(docker, history, options, probe);

        await service.StartAsync(CancellationToken.None);
        var job = service.EnqueueUpdate(["messages"]);
        await engine.PruneCompleted.Task.WaitAsync(TimeSpan.FromSeconds(30));
        await service.StopAsync(CancellationToken.None);

        return (service.GetJob(job.Id)!, engine);
    }

    private static async Task<(DeployJob Job, FakeDockerEngine Engine)> RecoverAsync(
        FakeDockerEngine engine,
        string historyPath,
        ICandidateReadinessProbe probe,
        int readyTimeoutSeconds = 60)
    {
        using var cache = new MemoryCache(new MemoryCacheOptions());
        var docker = CreateDockerService(engine, cache);
        using var history = new DeployJobDbContext(historyPath);
        var service = CreateService(docker, history, ZeroDowntimeOptions(readyTimeoutSeconds), probe);

        await service.StartAsync(CancellationToken.None);
        await service.RecoveryCompletion.WaitAsync(TimeSpan.FromSeconds(30));
        await service.StopAsync(CancellationToken.None);

        var job = Assert.Single(service.GetRecentJobs());
        return (job, engine);
    }

    private static DockerService CreateDockerService(FakeDockerEngine engine, IMemoryCache cache) =>
        new(
            cache,
            NullLogger<DockerService>.Instance,
            engine,
            new DockerContainerNameResolver(engine, NullLogger<DockerContainerNameResolver>.Instance, "panel0000001"));

    private static DeployJobService CreateService(
        DockerService docker,
        DeployJobDbContext history,
        DeployOptions options,
        ICandidateReadinessProbe probe) =>
        new(
            docker,
            new ComposeImageService(new ConfigurationBuilder().Build(), NullLogger<ComposeImageService>.Instance),
            new SeqService(
                new HttpClient(new UnexpectedHttpHandler()),
                Options.Create(new SeqSettings { Enabled = false, ServerUrl = "" }),
                NullLogger<SeqService>.Instance),
            NullLogger<DeployJobService>.Instance,
            history,
            Options.Create(options),
            probe);

    private sealed class ScriptedReadinessProbe(Func<ReadinessObservation?> next) : ICandidateReadinessProbe
    {
        public int Calls { get; private set; }
        public List<string> Addresses { get; } = [];

        public Task<ReadinessObservation?> ProbeAsync(string service, string address, CancellationToken cancellationToken)
        {
            cancellationToken.ThrowIfCancellationRequested();
            Calls++;
            Addresses.Add(address);
            return Task.FromResult(next());
        }
    }

    private sealed class TempDeployHistory : IDisposable
    {
        public string Path { get; } = System.IO.Path.Combine(
            System.IO.Path.GetTempPath(), $"adminpanel-zero-downtime-{Guid.NewGuid():N}.db");

        public void Dispose()
        {
            foreach (var file in new[] { Path, Path + "-log" })
            {
                try { File.Delete(file); } catch (IOException) { }
            }
        }
    }

    private sealed class UnexpectedHttpHandler : HttpMessageHandler
    {
        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken) =>
            throw new InvalidOperationException($"Unexpected HTTP call: {request.RequestUri}");
    }

    /// <summary>
    /// Фейковый Docker с состоянием: контейнеры, образы и теги, команды compose (pull, up --scale, config).
    /// Записывает все команды, чтобы тесты проверяли порядок и аргументы.
    /// </summary>
    private sealed class FakeDockerEngine : IDockerCommandRunner
    {
        public const string MessagesRef = "docker.barkfluff.com/barkfluff-messages-nightly:latest";
        private const string Project = "barkfluff";
        private const string Network = "barkfluff-network";
        private const string PanelLabels = "com.docker.compose.project=barkfluff,com.docker.compose.service=admin-panel";

        private readonly object _sync = new();
        private readonly List<Container> _containers = [];
        private readonly Dictionary<string, string> _images = new(StringComparer.Ordinal) { [MessagesRef] = "sha256:old" };
        private int _created;

        public FakeDockerEngine(int oldMessagesContainers = 1)
        {
            _containers.Add(new Container("panel0000001", "barkfluff-admin-panel", "admin-panel", "sha256:panel", "admin-panel-image", "172.20.0.2"));
            for (var index = 1; index <= oldMessagesContainers; index++)
                _containers.Add(new Container($"old00000000{index}", $"barkfluff-messages-{index}", "messages", "sha256:old", MessagesRef, "172.20.0.4"));
        }

        public List<string[]> Commands { get; } = [];
        public TaskCompletionSource<bool> PruneCompleted { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);
        public string NewImageId { get; set; } = "sha256:new";
        public string CandidateState { get; set; } = "running";
        public int CandidateRestartCount { get; set; }
        public string ComposeConfig { get; set; } = """{"services":{"messages":{"image":"docker.barkfluff.com/barkfluff-messages-nightly:latest"}}}""";

        public bool ContainerExists(string id)
        {
            lock (_sync)
                return _containers.Any(container => container.Id == id);
        }

        public bool IsRunning(string id)
        {
            lock (_sync)
                return _containers.Any(container => container.Id == id && container.State == "running");
        }

        public void SetTag(string reference, string imageId)
        {
            lock (_sync)
                _images[reference] = imageId;
        }

        public string ImageOf(string reference)
        {
            lock (_sync)
                return _images[reference];
        }

        /// <summary>Контейнер, появившийся до перезапуска панели (как после compose up --scale)</summary>
        public void SeedCandidate(string id, string imageId, string state)
        {
            lock (_sync)
            {
                _containers.Add(new Container(id, "barkfluff-messages-2", "messages", imageId, MessagesRef, "172.20.0.5")
                {
                    State = state,
                    StartedAt = FakeDockerEngine.StartedAt,
                    CreatedAt = FakeDockerEngine.StartedAt
                });
                _images[MessagesRef] = imageId;
            }
        }

        private static DateTime StartedAt => new(2026, 12, 4, 10, 0, 0, DateTimeKind.Utc);

        public Task<string> RunAsync(CancellationToken cancellationToken, params string[] arguments)
        {
            cancellationToken.ThrowIfCancellationRequested();
            lock (_sync)
            {
                Commands.Add(arguments);
                return Task.FromResult(Execute(arguments));
            }
        }

        private string Execute(string[] args)
        {
            if (args.SequenceEqual(["ps", "--all", "--format", "json"]))
                return string.Join('\n', _containers.Select(container => JsonSerializer.Serialize(new
                {
                    ID = container.Id,
                    Names = container.Name,
                    Image = "example:latest",
                    State = container.State,
                    Status = container.State == "running" ? "Up" : "Exited",
                    Ports = "",
                    Labels = $"com.docker.compose.project={Project},com.docker.compose.service={container.Service}",
                    CreatedAt = container.CreatedAt.ToString("yyyy-MM-dd HH:mm:ss", CultureInfo.InvariantCulture) + " +0000 UTC"
                })));

            if (args[0] == "inspect")
                return Inspect(args);

            if (args[0] == "image" && args[1] == "inspect")
                return _images.TryGetValue(args[^1], out var imageId)
                    ? imageId
                    : throw new InvalidOperationException("Docker command failed: No such image");

            if (args[0] == "image" && args[1] == "prune")
            {
                PruneCompleted.TrySetResult(true);
                return "";
            }

            switch (args[0])
            {
                case "tag":
                    _images[args[2]] = args[1];
                    return "";
                case "stop":
                    Find(args[^1]).State = "exited";
                    return "";
                case "rm":
                    _containers.Remove(Find(args[^1]));
                    return "";
                case "run":
                    return ComposeHelper(args);
            }

            throw new InvalidOperationException($"Unexpected docker command: {string.Join(' ', args)}");
        }

        private string Inspect(string[] args)
        {
            var template = args[2];
            var target = args[^1];

            if (template == "{{json .Config.Labels}}")
                return $$"""{"com.docker.compose.project":"{{Project}}","com.docker.compose.service":"admin-panel"}""";
            if (template == "{{json .}}")
                return JsonSerializer.Serialize(ToInspect(Find(target)));
            if (template == "{{.Config.Image}}")
                return Find(target).ConfiguredImage;
            if (template == "{{.Image}}")
                return Find(target).ImageId;
            if (template.Contains(".State.Status", StringComparison.Ordinal))
                return $"{Find(target).State}|none";
            if (template.Contains(".Mounts", StringComparison.Ordinal))
            {
                if (template.Contains("/var/run/docker.sock", StringComparison.Ordinal)) return "/var/run/docker.sock";
                if (template.Contains("/docker-compose.yml", StringComparison.Ordinal)) return "/node/docker-compose.yml";
                if (template.Contains("/.env", StringComparison.Ordinal)) return "/node/.env";
            }
            if (template.Contains("project.config_files", StringComparison.Ordinal))
                return "/node/docker-compose.yml";

            throw new InvalidOperationException($"Unexpected inspect template: {template}");
        }

        private string ComposeHelper(string[] args)
        {
            var compose = Array.IndexOf(args, "compose");
            var subcommand = args.Skip(compose + 1).First(arg => arg is "pull" or "up" or "config");
            switch (subcommand)
            {
                case "config":
                    return ComposeConfig;
                case "pull":
                    _images[MessagesRef] = NewImageId;
                    return "";
                case "up" when args.Contains("--force-recreate"):
                    // Legacy-путь: старый контейнер пересоздаётся под тем же именем
                    _containers.RemoveAll(container => container.Service == "messages");
                    _containers.Add(new Container($"legacy{++_created:D7}", "barkfluff-messages-1", "messages", _images[MessagesRef], MessagesRef, "172.20.0.6"));
                    return "";
                case "up" when args.Contains("--scale"):
                    var index = _containers.Count(container => container.Service == "messages") + 1;
                    _containers.Add(new Container($"cand{++_created:D8}", $"barkfluff-messages-{index}", "messages", _images[MessagesRef], MessagesRef, "172.20.0.5")
                    {
                        State = CandidateState,
                        RestartCount = CandidateRestartCount,
                        StartedAt = StartedAt,
                        CreatedAt = StartedAt
                    });
                    return "";
            }

            throw new InvalidOperationException($"Unexpected compose subcommand: {subcommand}");
        }

        private Container Find(string nameOrId) =>
            _containers.FirstOrDefault(container => container.Id == nameOrId || container.Name == nameOrId)
            ?? throw new InvalidOperationException($"Docker command failed: No such object: {nameOrId}");

        private static object ToInspect(Container container) => new
        {
            Id = container.Id,
            Image = container.ImageId,
            State = new
            {
                Status = container.State,
                StartedAt = container.StartedAt.ToString("yyyy-MM-dd'T'HH:mm:ss'Z'", CultureInfo.InvariantCulture),
                Health = (object?)null
            },
            RestartCount = container.RestartCount,
            Config = new { Image = container.ConfiguredImage, StopTimeout = container.StopTimeout },
            NetworkSettings = new { Networks = new Dictionary<string, object> { [Network] = new { IPAddress = container.Ip } } }
        };

        private sealed class Container(string id, string name, string service, string imageId, string configuredImage, string ip)
        {
            public string Id { get; } = id;
            public string Name { get; } = name;
            public string Service { get; } = service;
            public string ImageId { get; set; } = imageId;
            public string ConfiguredImage { get; } = configuredImage;
            public string Ip { get; } = ip;
            public string State { get; set; } = "running";
            public DateTime StartedAt { get; set; } = new(2026, 12, 4, 9, 30, 0, DateTimeKind.Utc);
            public DateTime CreatedAt { get; set; } = new(2026, 12, 4, 9, 30, 0, DateTimeKind.Utc);
            public int? StopTimeout { get; set; }
            public int RestartCount { get; set; }
        }
    }
}

/// <summary>Проба, которая не должна вызываться: тесты без обновления без простоя передают её в конструктор</summary>
internal sealed class UnexpectedReadinessProbe : ICandidateReadinessProbe
{
    public Task<ReadinessObservation?> ProbeAsync(string service, string address, CancellationToken cancellationToken) =>
        throw new InvalidOperationException($"Unexpected readiness probe for {service} at {address}");
}
