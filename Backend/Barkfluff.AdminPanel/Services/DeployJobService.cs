using Barkfluff.AdminPanel.Data;
using Barkfluff.AdminPanel.Models;
using Barkfluff.AdminPanel.Models.Dtos;

using System.Collections.Concurrent;
using System.Text.Json;
using System.Threading.Channels;

using Microsoft.Extensions.Options;

namespace Barkfluff.AdminPanel.Services;

/// <summary>
/// Серверная очередь деплой-операций (обновление, перезапуск, переключение ветки).
/// Один потребитель: задачи выполняются последовательно, конкурентные docker compose
/// операции исключены. Каждый шаг завершается health-check'ом контейнера; при явном
/// падении (crash-loop / exited / unhealthy) шаг откатывается на предыдущий образ или ветку.
/// docker image prune выполняется только после завершения всей задачи — старые образы
/// должны оставаться доступными для отката.
/// История задач сохраняется в LiteDB на переходах состояний (не на опросах health) и
/// поднимается при старте; незавершённые задачи после перезапуска панели помечаются прерванными.
/// Задачу в состоянии Queued можно отменить; повторная постановка такой же задачи, пока
/// она ещё ждёт в очереди, возвращает уже стоящую задачу.
/// </summary>
public class DeployJobService : BackgroundService
{
    /// <summary>
    /// Порядок обработки сервисов: settings первым — от него зависят остальные.
    /// </summary>
    public static readonly string[] DeployOrder =
    [
        "settings",
        "beacon",
        "files",
        "identity",
        "messages",
        "notification",
        "users",
        "fast-auth",
        "updates",
        "onliner",
        "web",
        "federation",
        "cloud-messaging",
        "developers",
        "calls",
        "bots"
    ];

    private static readonly TimeSpan HealthPollInterval = TimeSpan.FromSeconds(3);
    private static readonly TimeSpan HealthTimeout = TimeSpan.FromSeconds(60);
    private static readonly TimeSpan InitialSettleDelay = TimeSpan.FromSeconds(2);
    private const int MaxFinishedJobs = 20;
    private const string InterruptedReason = "Прервано перезапуском панели";
    private const string CancelledReason = "Отменено до запуска";

    /// <summary>
    /// Сервисы, которые обновляются без простоя (при включённом Deploy:ZeroDowntime).
    /// Settings, ClientStorage, AdminPanel и Navigator — вне этого списка.
    /// </summary>
    private static readonly HashSet<string> ZeroDowntimeServices =
        new(DeployOrder.Where(service => service != "settings"), StringComparer.OrdinalIgnoreCase);

    private readonly Channel<DeployJob> _queue = Channel.CreateUnbounded<DeployJob>();
    private readonly ConcurrentDictionary<Guid, DeployJob> _jobs = new();
    private readonly DockerService _docker;
    private readonly ComposeImageService _compose;
    private readonly SeqService _seq;
    private readonly DeployJobDbContext _history;
    private readonly ILogger<DeployJobService> _logger;
    private readonly DeployOptions _options;
    private readonly ICandidateReadinessProbe _readiness;
    // Шаги обновления без простоя, прерванные перезапуском панели; восстанавливаются до приёма очереди
    private readonly List<(DeployJob Job, DeployStep Step)> _interruptedZeroDowntime = [];
    private readonly TaskCompletionSource _recoveryFinished = new(TaskCreationOptions.RunContinuationsAsynchronously);
    // Все обращения к LiteDB и очистка истории идут под одним замком: запись из фонового потока
    // и очистка из HTTP-запроса постановки задачи не должны перекрываться
    private readonly object _historyLock = new();
    // Переходы Queued → Running/Cancelled и поиск дубликата в очереди
    private readonly object _queueLock = new();

    public DeployJobService(
        DockerService docker,
        ComposeImageService compose,
        SeqService seq,
        ILogger<DeployJobService> logger,
        DeployJobDbContext history,
        IOptions<DeployOptions> options,
        ICandidateReadinessProbe readiness)
    {
        _docker = docker;
        _compose = compose;
        _seq = seq;
        _logger = logger;
        _history = history;
        _options = options.Value;
        _readiness = readiness;
    }

    /// <summary>Восстановление шагов, прерванных перезапуском панели в процессе обновления без простоя</summary>
    internal Task RecoveryCompletion => _recoveryFinished.Task;

    public DeployJob EnqueueUpdate(IEnumerable<string> services) => Enqueue(DeployJobKind.Update, services, null);

    public DeployJob EnqueueRestart(IEnumerable<string> services) => Enqueue(DeployJobKind.Restart, services, null);

    public DeployJob EnqueueBranchSwitch(string service, string branch) => Enqueue(DeployJobKind.SwitchBranch, [service], branch);

    private DeployJob Enqueue(DeployJobKind kind, IEnumerable<string> services, string? branch)
    {
        var ordered = OrderServices(services);
        DeployJob job;
        lock (_queueLock)
        {
            // Повторный клик по тому же действию не ставит вторую такую же задачу
            var duplicate = _jobs.Values.FirstOrDefault(existing =>
                existing.State == DeployJobState.Queued
                && existing.Kind == kind
                && existing.Steps.Count == ordered.Count
                && existing.Steps.Select(step => step.Service).SequenceEqual(ordered, StringComparer.OrdinalIgnoreCase)
                && existing.Steps.All(step => string.Equals(step.Branch, branch, StringComparison.Ordinal)));
            if (duplicate is not null)
                return duplicate;

            job = new DeployJob
            {
                Id = Guid.NewGuid(),
                Kind = kind,
                Steps = ordered.Select(service => new DeployStep { Service = service, Branch = branch }).ToList(),
                CreatedAtUtc = DateTime.UtcNow
            };
            _jobs[job.Id] = job;
        }

        Persist(job);
        TrimFinishedJobs();
        _queue.Writer.TryWrite(job);

        _logger.LogInformation("Deploy job {JobId} ({Kind}) в очереди: {Services}", job.Id, kind, string.Join(", ", ordered));
        return job;
    }

    /// <summary>
    /// Отсортировать сервисы по <see cref="DeployOrder"/>; неизвестные очереди — в конце в исходном порядке
    /// </summary>
    private static IReadOnlyList<string> OrderServices(IEnumerable<string> services)
    {
        var list = services
            .Select(s => s.Trim())
            .Where(s => s.Length > 0)
            .Distinct(StringComparer.OrdinalIgnoreCase)
            .ToList();

        var known = DeployOrder.Where(s => list.Contains(s, StringComparer.OrdinalIgnoreCase)).ToList();
        var unknown = list.Where(s => !DeployOrder.Contains(s, StringComparer.OrdinalIgnoreCase)).ToList();
        known.AddRange(unknown);
        return known;
    }

    public DeployJob? GetJob(Guid id) => _jobs.TryGetValue(id, out var job) ? job : null;

    /// <summary>
    /// Отменить задачу, которая ещё ждёт в очереди. Запущенную или завершённую задачу отменить нельзя.
    /// </summary>
    public bool TryCancel(Guid id)
    {
        if (!_jobs.TryGetValue(id, out var job))
            return false;

        lock (_queueLock)
        {
            if (job.State != DeployJobState.Queued)
                return false;

            foreach (var step in job.Steps)
                step.Message = CancelledReason;
            job.State = DeployJobState.Cancelled;
            job.Error = CancelledReason;
            job.FinishedAtUtc = DateTime.UtcNow;
        }

        Persist(job);
        TrimFinishedJobs();
        _logger.LogInformation("Deploy job {JobId} ({Kind}) отменён до запуска", job.Id, job.Kind);
        return true;
    }

    /// <summary>Недавние задачи: активные первыми, затем новые сверху</summary>
    public IReadOnlyList<DeployJob> GetRecentJobs() =>
        _jobs.Values
            .OrderByDescending(j => j.State is DeployJobState.Queued or DeployJobState.Running)
            .ThenByDescending(j => j.CreatedAtUtc)
            .ToList();

    private void TrimFinishedJobs()
    {
        lock (_historyLock)
        {
            var stale = _jobs.Values
                .Where(j => j.State is DeployJobState.Completed or DeployJobState.Failed or DeployJobState.Cancelled)
                .OrderByDescending(j => j.FinishedAtUtc ?? j.CreatedAtUtc)
                .Skip(MaxFinishedJobs)
                .ToList();
            foreach (var job in stale)
            {
                _jobs.TryRemove(job.Id, out _);
                DeleteFromHistory(job.Id);
            }
        }
    }

    /// <summary>
    /// Поднять историю из LiteDB до приёма задач: иначе задачи, поставленные в этом процессе,
    /// попадут в загрузку и будут помечены прерванными.
    /// </summary>
    public override Task StartAsync(CancellationToken cancellationToken)
    {
        RestoreHistory();
        return base.StartAsync(cancellationToken);
    }

    protected override async Task ExecuteAsync(CancellationToken stoppingToken)
    {
        // Сначала приводим контейнеры прерванных обновлений в порядок, потом берём новые задачи.
        // Ожидание через поле задачи не годится: ExecuteAsync стартует на пуле уже после StartAsync,
        // поэтому читатель видел бы пустую задачу и мог остановить сервис до начала восстановления.
        try
        {
            await RecoverInterruptedZeroDowntimeAsync(stoppingToken);
        }
        finally
        {
            _recoveryFinished.TrySetResult();
        }

        await foreach (var job in _queue.Reader.ReadAllAsync(stoppingToken))
            await RunJobAsync(job, stoppingToken);
    }

    private async Task RunJobAsync(DeployJob job, CancellationToken ct)
    {
        lock (_queueLock)
        {
            // Задача отменена, пока ждала в очереди
            if (job.State != DeployJobState.Queued)
                return;

            job.State = DeployJobState.Running;
            job.StartedAtUtc = DateTime.UtcNow;
        }
        Persist(job);
        _logger.LogInformation("Deploy job {JobId} ({Kind}) запущен", job.Id, job.Kind);

        foreach (var step in job.Steps)
        {
            step.State = DeployStepState.InProgress;
            Persist(job);
            var stopping = false;
            try
            {
                await RunStepAsync(job, step, ct);
                step.State = DeployStepState.Completed;
            }
            catch (OperationCanceledException)
            {
                step.State = DeployStepState.Failed;
                step.Message = "Остановка админ-панели";
                stopping = true;
            }
            catch (Exception ex)
            {
                step.State = DeployStepState.Failed;
                step.Message = ex.Message;
                _logger.LogError(ex, "Deploy job {JobId}: шаг {Service} провалился", job.Id, step.Service);
            }

            Persist(job);
            await RecordDeploymentAsync(job, step);
            if (stopping)
                break;
        }

        // Очистка неиспользуемых образов — только после всей задачи:
        // старые образы нужны для отката на предыдущих шагах
        if (job.Kind is DeployJobKind.Update or DeployJobKind.SwitchBranch)
        {
            try
            {
                await _docker.PruneImagesAsync();
            }
            catch (Exception ex)
            {
                _logger.LogWarning(ex, "Deploy job {JobId}: не удалось очистить неиспользуемые образы", job.Id);
            }
        }

        var failed = job.Steps.Where(s => s.State == DeployStepState.Failed).ToList();
        job.State = failed.Count > 0 ? DeployJobState.Failed : DeployJobState.Completed;
        job.Error = failed.Count > 0
            ? string.Join("; ", failed.Select(s => $"{s.Service}: {s.Message}"))
            : null;
        job.FinishedAtUtc = DateTime.UtcNow;
        _logger.LogInformation("Deploy job {JobId} завершён: {State}{Error}", job.Id, job.State, job.Error is null ? "" : $" — {job.Error}");
        Persist(job);
        TrimFinishedJobs();
    }

    private void RestoreHistory()
    {
        try
        {
            lock (_historyLock)
            {
                var now = DateTime.UtcNow;
                var records = _history.Jobs.FindAll().OrderByDescending(r => r.CreatedAtUtc).ToList();
                foreach (var record in records)
                {
                    var job = FromRecord(record);
                    if (job is null)
                    {
                        _logger.LogWarning("Deploy job {JobId}: запись истории не распознана и пропущена", record.Id);
                        continue;
                    }

                    // Шаги плавного обновления восстанавливаются по записанной фазе, а не по статусу задачи:
                    // штатная остановка панели помечает задачу Failed, но контейнеры уже могли измениться
                    foreach (var step in job.Steps.Where(NeedsZeroDowntimeRecovery))
                        _interruptedZeroDowntime.Add((job, step));

                    // Задача не продолжается после перезапуска: часть шагов уже могла изменить контейнеры
                    if (job.State is DeployJobState.Queued or DeployJobState.Running)
                    {
                        MarkInterrupted(job, now);
                        Persist(job);
                    }

                    _jobs[job.Id] = job;
                }

                TrimFinishedJobs();
            }
        }
        catch (Exception ex)
        {
            _logger.LogWarning(ex, "Не удалось загрузить историю задач деплоя; история начинается пустой");
        }
    }

    /// <summary>Шаг плавного обновления с незавершённой фазой и известной прежней версией</summary>
    private static bool NeedsZeroDowntimeRecovery(DeployStep step) =>
        step.Phase is not null and not ZeroDowntimePhase.Done and not ZeroDowntimePhase.Recovered
        && step.OldContainerIds.Count > 0;

    private static void MarkInterrupted(DeployJob job, DateTime now)
    {
        foreach (var step in job.Steps.Where(s => s.State is DeployStepState.Pending or DeployStepState.InProgress))
        {
            step.State = DeployStepState.Failed;
            step.Message = InterruptedReason;
        }

        job.State = DeployJobState.Failed;
        job.Error = InterruptedReason;
        job.FinishedAtUtc = now;
    }

    /// <summary>
    /// Сохранить снимок задачи. Снимок строится в вызывающем потоке (тот же, что меняет шаги),
    /// поэтому запись не читает список шагов параллельно с изменениями. Ошибка записи деплой не прерывает.
    /// </summary>
    private void Persist(DeployJob job)
    {
        var record = ToRecord(job);
        try
        {
            lock (_historyLock)
                _history.Jobs.Upsert(record);
        }
        catch (Exception ex)
        {
            _logger.LogWarning(ex, "Deploy job {JobId}: не удалось сохранить историю задачи", job.Id);
        }
    }

    /// <summary>
    /// Записать фазу обновления без простоя. В отличие от <see cref="Persist"/> ошибка записи не глотается:
    /// без записанной фазы и ID контейнеров восстановление после перезапуска невозможно, поэтому шаг прерывается.
    /// </summary>
    private void PersistRequired(DeployJob job)
    {
        var record = ToRecord(job);
        try
        {
            lock (_historyLock)
                _history.Jobs.Upsert(record);
        }
        catch (Exception ex)
        {
            throw new InvalidOperationException($"Не удалось записать историю задачи: {ex.Message}", ex);
        }
    }

    private void DeleteFromHistory(Guid id)
    {
        try
        {
            lock (_historyLock)
                _history.Jobs.Delete(id);
        }
        catch (Exception ex)
        {
            _logger.LogWarning(ex, "Deploy job {JobId}: не удалось удалить запись истории", id);
        }
    }

    private static DeployJobRecord ToRecord(DeployJob job) => new()
    {
        Id = job.Id,
        Kind = job.Kind.ToString(),
        State = job.State.ToString(),
        Error = job.Error,
        CreatedAtUtc = job.CreatedAtUtc,
        StartedAtUtc = job.StartedAtUtc,
        FinishedAtUtc = job.FinishedAtUtc,
        Steps = job.Steps.Select(step => new DeployStepRecord
        {
            Service = step.Service,
            Branch = step.Branch,
            State = step.State.ToString(),
            Message = step.Message,
            RolledBack = step.RolledBack,
            Phase = step.Phase?.ToString(),
            OldContainerIds = step.OldContainerIds.ToList(),
            OldImageId = step.OldImageId,
            OldReference = step.OldReference,
            ExpectedImageId = step.ExpectedImageId,
            CandidateId = step.CandidateId
        }).ToList()
    };

    /// <summary>Восстановить задачу из записи; null — если значение перечисления не распознано</summary>
    private static DeployJob? FromRecord(DeployJobRecord record)
    {
        if (!Enum.TryParse<DeployJobKind>(record.Kind, out var kind)
            || !Enum.TryParse<DeployJobState>(record.State, out var state))
            return null;

        var steps = new List<DeployStep>(record.Steps.Count);
        foreach (var step in record.Steps)
        {
            if (!Enum.TryParse<DeployStepState>(step.State, out var stepState))
                return null;
            steps.Add(new DeployStep
            {
                Service = step.Service,
                Branch = step.Branch,
                State = stepState,
                Message = step.Message,
                RolledBack = step.RolledBack,
                Phase = Enum.TryParse<ZeroDowntimePhase>(step.Phase, out var phase) ? phase : null,
                OldContainerIds = step.OldContainerIds ?? [],
                OldImageId = step.OldImageId,
                OldReference = step.OldReference,
                ExpectedImageId = step.ExpectedImageId,
                CandidateId = step.CandidateId
            });
        }

        return new DeployJob
        {
            Id = record.Id,
            Kind = kind,
            State = state,
            Error = record.Error,
            Steps = steps,
            CreatedAtUtc = AsUtc(record.CreatedAtUtc),
            StartedAtUtc = record.StartedAtUtc is { } started ? AsUtc(started) : null,
            FinishedAtUtc = record.FinishedAtUtc is { } finished ? AsUtc(finished) : null
        };
    }

    // LiteDB отдаёт DateTime в локальном времени машины; приводим к UTC, как пишется в запись
    private static DateTime AsUtc(DateTime value) => value.Kind switch
    {
        DateTimeKind.Utc => value,
        DateTimeKind.Local => value.ToUniversalTime(),
        _ => DateTime.SpecifyKind(value, DateTimeKind.Utc)
    };

    private async Task RecordDeploymentAsync(DeployJob job, DeployStep step)
    {
        var application = PlatformServiceRegistry.All
            .FirstOrDefault(service => service.Container.Equals(step.Service, StringComparison.OrdinalIgnoreCase))
            ?.Name
            ?? (step.Service.Equals("admin-panel", StringComparison.OrdinalIgnoreCase)
                ? "BarkFluff.AdminPanel"
                : step.Service);
        var status = step.State == DeployStepState.Completed ? "Completed" : "Failed";

        try
        {
            await _seq.IngestEventAsync(
                DateTime.UtcNow,
                "Information",
                "Admin deployment {DeploymentKind} for {Application} finished with {DeploymentStatus}",
                new Dictionary<string, object?>
                {
                    ["Application"] = application,
                    ["EventType"] = "Deployment",
                    ["DeploymentKind"] = job.Kind.ToString(),
                    ["DeploymentStatus"] = status,
                    ["DeploymentBranch"] = step.Branch,
                    ["DeploymentRolledBack"] = step.RolledBack,
                    ["DeploymentMessage"] = step.Message,
                    ["DeployJobId"] = job.Id
                });
        }
        catch (Exception ex)
        {
            _logger.LogWarning(ex, "Deploy job {JobId}: не удалось записать маркер деплоя {Service} в Seq", job.Id, step.Service);
        }
    }

    private async Task RunStepAsync(DeployJob job, DeployStep step, CancellationToken ct)
    {
        // Админ-панель нельзя пересоздать из собственного процесса — ей помогает helper-контейнер
        if (string.Equals(step.Service, "admin-panel", StringComparison.OrdinalIgnoreCase))
        {
            var result = job.Kind == DeployJobKind.Restart
                ? await _docker.RestartAdminPanelAsync()
                : await _docker.UpdateAdminPanelAsync();
            if (!result.Success)
                throw new InvalidOperationException(result.Message);

            step.Message = "Админ-панель обновляется через helper-контейнер";
            return;
        }

        switch (job.Kind)
        {
            case DeployJobKind.Restart:
                await RestartStepAsync(step, ct);
                return;
            case DeployJobKind.Update:
                await UpdateStepAsync(job, step, ct);
                return;
            case DeployJobKind.SwitchBranch:
                await BranchStepAsync(step, ct);
                return;
        }
    }

    /// <summary>Имя контейнера для docker inspect/restart; compose-команды используют имя сервиса.</summary>
    private Task<string> ContainerOfAsync(DeployStep step, CancellationToken ct) =>
        _docker.ResolveContainerNameAsync(step.Service, ct);

    private async Task RestartStepAsync(DeployStep step, CancellationToken ct)
    {
        var container = await ContainerOfAsync(step, ct);
        var result = await _docker.RestartContainerAsync(container);
        if (!result.Success)
            throw new InvalidOperationException(result.Message);

        var health = await WaitHealthyAsync(container, ct);
        if (!health.Ok)
            throw new InvalidOperationException(health.Reason);

        step.Message = "Перезапущен";
    }

    private async Task UpdateStepAsync(DeployJob job, DeployStep step, CancellationToken ct)
    {
        if (_options.ZeroDowntime && ZeroDowntimeServices.Contains(step.Service) && await IsZeroDowntimeCapableAsync(step.Service, ct))
        {
            var existing = await _docker.GetServiceContainersAsync(step.Service, ct);
            if (existing.Count > 1)
                throw new InvalidOperationException(
                    $"У сервиса {step.Service} {existing.Count} контейнеров: приведите к одному, обновление без простоя заблокировано");

            // Нет контейнера — некого подменять, обычный путь создаст его
            if (existing.Count == 1)
            {
                await ZeroDowntimeUpdateAsync(job, step, existing[0], ct);
                return;
            }
        }

        var container = await ContainerOfAsync(step, ct);

        // Запоминаем старый образ — он понадобится для отката, если новый окажется битым
        var oldImageId = await _docker.GetContainerImageIdAsync(container);
        var oldReference = oldImageId is null ? null : await _docker.GetContainerImageReferenceAsync(container);

        await _docker.ComposePullAsync(step.Service);
        await _docker.ComposeUpAsync(step.Service);

        var health = await WaitHealthyAsync(container, ct);
        if (health.Ok)
        {
            step.Message = "Обновлён, health-check пройден";
            return;
        }

        // Откат только при явном падении: контейнер вышел / crash-loop / unhealthy.
        // Таймаут — не доказательство поломки (сервис может просто медленно стартовать).
        if (health.DefiniteFailure && oldImageId is not null && oldReference is not null)
        {
            await _docker.TagImageAsync(oldImageId, oldReference);
            await _docker.ComposeUpAsync(step.Service);
            step.RolledBack = true;
            _logger.LogWarning("Сервис {Service} откачен на предыдущий образ {Reference}", step.Service, oldReference);
            throw new InvalidOperationException($"{health.Reason}. Откачено на предыдущий образ");
        }

        throw new InvalidOperationException(health.Reason);
    }

    private async Task BranchStepAsync(DeployStep step, CancellationToken ct)
    {
        var container = await ContainerOfAsync(step, ct);
        var previousCompose = await _compose.SetBranchAsync(step.Service, step.Branch!);

        try
        {
            await _docker.ComposePullAsync(step.Service);
            await _docker.ComposeUpAsync(step.Service);
        }
        catch (Exception)
        {
            // Контейнер ещё не трогали — достаточно вернуть compose-файл
            await _compose.RestoreAsync(previousCompose);
            throw;
        }

        var health = await WaitHealthyAsync(container, ct);
        if (health.Ok)
        {
            step.Message = $"Ветка {step.Branch} применена";
            return;
        }

        // Возвращаем прежнюю ветку в compose; контейнер уже пересоздан на новом образе —
        // при явном падении пересоздаём ещё раз на старом (образ ещё не удалён, prune в конце задачи)
        await _compose.RestoreAsync(previousCompose);
        if (health.DefiniteFailure)
        {
            await _docker.ComposeUpAsync(step.Service);
            step.RolledBack = true;
            _logger.LogWarning("Сервис {Service} откачен на предыдущую ветку после неудачного переключения", step.Service);
            throw new InvalidOperationException($"{health.Reason}. Переключение откачено, сервис возвращён на прежнюю ветку");
        }

        throw new InvalidOperationException($"{health.Reason}. Ветка в docker-compose.yml возвращена на прежнюю");
    }

    /// <summary>
    /// Сервис можно обновить без простоя, если compose не задаёт фиксированное имя контейнера и опубликованные порты:
    /// иначе вторую копию рядом с первой не поднять.
    /// </summary>
    private async Task<bool> IsZeroDowntimeCapableAsync(string service, CancellationToken ct)
    {
        var json = await _docker.ComposeConfigJsonAsync();
        ct.ThrowIfCancellationRequested();

        using var document = JsonDocument.Parse(json);
        if (!document.RootElement.TryGetProperty("services", out var services)
            || !services.TryGetProperty(service, out var definition))
            return false;

        return !definition.TryGetProperty("container_name", out _) && !definition.TryGetProperty("ports", out _);
    }

    /// <summary>
    /// Обновление без простоя: образ тянется при работающей старой версии, новая поднимается рядом (--scale 2 --no-recreate),
    /// проходит проверку готовности, после паузы для DNS останавливается старая. Неуспех до остановки старой убирает
    /// новую версию и возвращает тег на старый образ; старая версия при этом не трогается.
    /// Каждая фаза записывается в историю до действия, поэтому после перезапуска панели шаг можно довести до конца или откатить.
    /// </summary>
    private async Task ZeroDowntimeUpdateAsync(DeployJob job, DeployStep step, ContainerStatusDto old, CancellationToken ct)
    {
        var runtime = await _docker.InspectContainerAsync(old.Id);
        step.OldContainerIds = [old.Id];
        step.OldImageId = runtime.ImageId;
        step.OldReference = await _docker.GetContainerImageReferenceAsync(old.Id);
        step.ExpectedImageId = null;
        step.CandidateId = null;
        step.RolledBack = false;

        try
        {
            EnterPhase(job, step, ZeroDowntimePhase.Pulling, "Загрузка новой версии образа");
            await _docker.ComposePullAsync(step.Service);
            if (step.OldReference is null)
                throw new InvalidOperationException("Не удалось определить ссылку на образ прежней версии");
            step.ExpectedImageId = await _docker.GetImageIdAsync(step.OldReference);

            EnterPhase(job, step, ZeroDowntimePhase.StartingCandidate, "Запуск новой версии рядом с прежней");
            await _docker.ComposeScaleUpAsync(step.Service);
            var candidate = await FindCandidateAsync(step, ct)
                ?? throw new InvalidOperationException("Новая версия не запущена");
            step.CandidateId = candidate.Id;

            EnterPhase(job, step, ZeroDowntimePhase.WaitingReady, "Ожидание готовности новой версии");
            await RequireReadyAsync(step, candidate.Id, requiredSnapshots: 2, ct);

            EnterPhase(job, step, ZeroDowntimePhase.Settling,
                $"Пауза {_options.DnsSettleSeconds} с: nginx обновляет адрес сервиса");
            await Task.Delay(TimeSpan.FromSeconds(_options.DnsSettleSeconds), ct);
            await RequireReadyAsync(step, candidate.Id, requiredSnapshots: 1, ct);

            EnterPhase(job, step, ZeroDowntimePhase.StoppingOld, "Остановка прежней версии");
        }
        catch (Exception ex) when (ex is not OperationCanceledException)
        {
            // Неудачный откат оставляет фазу незакрытой: следующий запуск панели повторит восстановление
            var rollbackError = await RollbackZeroDowntimeAsync(step);
            if (rollbackError is null)
                step.Phase = ZeroDowntimePhase.Recovered;
            var rollbackNote = rollbackError is null ? "" : $". Откат не завершён: {rollbackError}";
            throw new InvalidOperationException($"{ex.Message}. Работает прежняя версия{rollbackNote}", ex);
        }

        // Старую остановку и удаление делаем после записи StoppingOld: её фаза уже в истории
        await _docker.StopAndRemoveContainerAsync(old.Id);
        step.Phase = ZeroDowntimePhase.Done;
        step.Message = "Обновлён без простоя, прежняя версия остановлена";
    }

    private void EnterPhase(DeployJob job, DeployStep step, ZeroDowntimePhase phase, string message)
    {
        step.Phase = phase;
        step.Message = message;
        PersistRequired(job);
    }

    /// <summary>
    /// Новая версия — контейнер сервиса, которого не было до обновления, на ожидаемом образе. null — такого нет.
    /// </summary>
    private async Task<ContainerStatusDto?> FindCandidateAsync(DeployStep step, CancellationToken ct)
    {
        if (step.ExpectedImageId is null)
            return null;

        var fresh = (await _docker.GetServiceContainersAsync(step.Service, ct))
            .Where(container => !step.OldContainerIds.Contains(container.Id, StringComparer.Ordinal))
            .OrderByDescending(container => container.CreatedAt);

        foreach (var container in fresh)
        {
            var runtime = await _docker.InspectContainerAsync(container.Id);
            if (runtime.ImageId == step.ExpectedImageId)
                return container;
        }

        return null;
    }

    /// <summary>
    /// Откат до остановки прежней версии: новая версия удаляется, тег возвращается на старый образ.
    /// Возвращает текст ошибки отката или null, если откат прошёл.
    /// </summary>
    private async Task<string?> RollbackZeroDowntimeAsync(DeployStep step)
    {
        try
        {
            var candidateId = step.CandidateId
                ?? (await FindCandidateAsync(step, CancellationToken.None))?.Id;
            if (candidateId is not null)
            {
                await _docker.StopAndRemoveContainerAsync(candidateId);
                step.RolledBack = true;
            }

            if (step.OldImageId is not null && step.OldReference is not null)
                await _docker.TagImageAsync(step.OldImageId, step.OldReference);

            return null;
        }
        catch (Exception ex)
        {
            _logger.LogWarning(ex, "Сервис {Service}: откат обновления без простоя не завершён", step.Service);
            return ex.Message;
        }
    }

    private async Task RequireReadyAsync(DeployStep step, string candidateId, int requiredSnapshots, CancellationToken ct)
    {
        var (ready, reason) = await WaitCandidateReadyAsync(step, candidateId, requiredSnapshots, ct);
        if (!ready)
            throw new InvalidOperationException($"Новая версия не прошла проверку готовности: {reason}");
    }

    /// <summary>
    /// Ждать, пока новая версия станет готовой: состояние running, образ ожидаемый, /health/ready — healthy
    /// со снимком, созданным после старта контейнера. Нужно <paramref name="requiredSnapshots"/> разных снимков подряд.
    /// exited/dead и crash-loop — немедленный неуспех; таймаут — неуспех без ожидания.
    /// </summary>
    private async Task<(bool Ready, string Reason)> WaitCandidateReadyAsync(
        DeployStep step,
        string candidateId,
        int requiredSnapshots,
        CancellationToken ct)
    {
        var deadline = DateTime.UtcNow + TimeSpan.FromSeconds(_options.ReadyTimeoutSeconds);
        var poll = TimeSpan.FromSeconds(_options.ReadyPollSeconds);
        var reason = "нет ответа на /health/ready";
        string? address = null;
        DateTime? lastCheckedAt = null;
        var matching = 0;

        while (true)
        {
            ct.ThrowIfCancellationRequested();

            var runtime = await _docker.InspectContainerAsync(candidateId);
            if (runtime.State is "exited" or "dead")
                return (false, $"контейнер не запустился (state={runtime.State})");
            if (runtime.State == "restarting")
                return (false, "контейнер падает и перезапускается (crash-loop)");
            // restart: always перезапускает упавший контейнер за доли секунды, и опрос может его не застать
            if (runtime.RestartCount > 0)
                return (false, $"контейнер перезапускался Docker-ом (crash-loop, перезапусков: {runtime.RestartCount})");
            if (runtime.ImageId != step.ExpectedImageId)
                return (false, "контейнер запущен не на ожидаемом образе");

            if (runtime.State == "running")
            {
                address ??= await _docker.GetSharedNetworkAddressAsync(runtime);
                var observation = await _readiness.ProbeAsync(step.Service, address, ct);
                if (observation is { Status: "healthy" } && observation.CheckedAtUtc > runtime.StartedAtUtc)
                {
                    if (observation.CheckedAtUtc != lastCheckedAt)
                    {
                        lastCheckedAt = observation.CheckedAtUtc;
                        matching++;
                    }

                    if (matching >= requiredSnapshots)
                        return (true, string.Empty);
                }
                else
                {
                    matching = 0;
                    lastCheckedAt = null;
                    reason = observation switch
                    {
                        null => "нет ответа на /health/ready",
                        { Status: "healthy" } => "снимок readiness старше запуска новой версии",
                        _ => $"readiness={observation.Status}"
                    };
                }
            }

            if (DateTime.UtcNow >= deadline)
                return (false, $"не стала готовой за {_options.ReadyTimeoutSeconds} с ({reason})");

            await Task.Delay(poll, ct);
        }
    }

    /// <summary>
    /// Привести контейнеры шага, прерванного перезапуском панели, к одной версии. Решение зависит от фазы:
    /// до StoppingOld новая версия удаляется, если прежняя работает; на StoppingOld прежняя останавливается,
    /// если новая готова сейчас. Возвращает текст для истории шага.
    /// </summary>
    private async Task<string> RecoverStepAsync(DeployStep step, CancellationToken ct)
    {
        if (step.Phase == ZeroDowntimePhase.Pulling)
        {
            // compose pull мог перемаркировать тег на новый образ: возвращаем ссылку на прежний образ
            if (step.OldImageId is not null && step.OldReference is not null)
                await _docker.TagImageAsync(step.OldImageId, step.OldReference);
            return "Прервано перезапуском панели до запуска новой версии; работает прежняя";
        }

        var existingOld = new List<string>();
        var oldRunning = false;
        foreach (var id in step.OldContainerIds)
        {
            var runtime = await TryInspectAsync(id);
            if (runtime is null)
                continue;
            existingOld.Add(id);
            oldRunning |= runtime.State == "running";
        }

        string? candidateId = null;
        if (step.CandidateId is not null && await TryInspectAsync(step.CandidateId) is not null)
            candidateId = step.CandidateId;
        candidateId ??= (await FindCandidateAsync(step, ct))?.Id;

        if (step.Phase == ZeroDowntimePhase.StoppingOld && candidateId is not null && existingOld.Count > 0)
        {
            var (ready, _) = await WaitCandidateReadyAsync(step, candidateId, requiredSnapshots: 1, ct);
            if (ready)
            {
                foreach (var id in existingOld)
                    await _docker.StopAndRemoveContainerAsync(id);
                return "Прервано перезапуском панели: новая версия готова, прежняя версия остановлена";
            }
        }

        if (!oldRunning)
            return "Прервано перезапуском панели: прежняя версия не запущена, новая версия оставлена";

        if (candidateId is not null)
        {
            await _docker.StopAndRemoveContainerAsync(candidateId);
            step.RolledBack = true;
        }

        if (step.OldImageId is not null && step.OldReference is not null)
            await _docker.TagImageAsync(step.OldImageId, step.OldReference);

        return "Прервано перезапуском панели: новая версия удалена, работает прежняя";
    }

    /// <summary>Снимок контейнера или null, если его больше нет; другие ошибки Docker пробрасываются</summary>
    private async Task<ContainerRuntime?> TryInspectAsync(string id)
    {
        try
        {
            return await _docker.InspectContainerAsync(id);
        }
        catch (InvalidOperationException ex) when (ex.Message.Contains("No such", StringComparison.OrdinalIgnoreCase))
        {
            return null;
        }
    }

    /// <summary>
    /// Восстановление шагов, прерванных перезапуском панели. Выполняется до приёма новых задач, поэтому
    /// контейнеры сервисов приводятся к одной версии раньше следующего обновления.
    /// </summary>
    private async Task RecoverInterruptedZeroDowntimeAsync(CancellationToken ct)
    {
        foreach (var (job, step) in _interruptedZeroDowntime)
        {
            ct.ThrowIfCancellationRequested();
            try
            {
                var outcome = await RecoverStepAsync(step, ct);
                step.Message = outcome;
                step.Phase = ZeroDowntimePhase.Recovered;
                _logger.LogWarning("Deploy job {JobId}: {Service} — {Outcome}", job.Id, step.Service, outcome);
            }
            catch (Exception ex) when (ex is not OperationCanceledException)
            {
                // Фаза остаётся незакрытой: следующий запуск панели повторит восстановление
                step.Message = $"Прервано перезапуском панели; восстановление не удалось: {ex.Message}";
                _logger.LogError(ex, "Deploy job {JobId}: восстановление шага {Service} не удалось", job.Id, step.Service);
            }

            Persist(job);
        }

        _interruptedZeroDowntime.Clear();
    }

    private sealed record HealthResult(bool Ok, bool DefiniteFailure, string Reason);

    /// <summary>
    /// Дождаться, пока контейнер станет здоровым:
    /// - exited/dead/restarting — явное падение (crash-loop);
    /// - Docker healthcheck unhealthy — явное падение;
    /// - running без healthcheck — два успешных опроса подряд (ловим мгновенный краш);
    /// - таймаут — неуспех без отката (не доказательство поломки).
    /// </summary>
    private async Task<HealthResult> WaitHealthyAsync(string service, CancellationToken ct)
    {
        var deadline = DateTime.UtcNow + HealthTimeout;
        var sawRunning = false;

        await Task.Delay(InitialSettleDelay, ct);

        while (true)
        {
            string state;
            string health;
            try
            {
                (state, health) = await _docker.InspectStateAsync(service);
            }
            catch (Exception ex)
            {
                if (DateTime.UtcNow >= deadline)
                    return new HealthResult(false, false, $"Не удалось проверить состояние контейнера: {ex.Message}");
                await Task.Delay(HealthPollInterval, ct);
                continue;
            }

            if (state is "exited" or "dead")
                return new HealthResult(false, true, $"Контейнер не запустился (state={state})");
            if (state == "restarting")
                return new HealthResult(false, true, "Контейнер падает и перезапускается (crash-loop)");
            if (health == "unhealthy")
                return new HealthResult(false, true, "Docker healthcheck: unhealthy");

            if (state == "running" && health == "healthy")
                return new HealthResult(true, false, string.Empty);

            if (state == "running" && health == "none")
            {
                if (sawRunning)
                    return new HealthResult(true, false, string.Empty);
                sawRunning = true;
            }
            // state == running + health == starting — ещё проверяемся

            if (DateTime.UtcNow >= deadline)
                return new HealthResult(false, false,
                    $"Контейнер не стал здоровым за {HealthTimeout.TotalSeconds:N0} с (state={state}, health={health})");

            await Task.Delay(HealthPollInterval, ct);
        }
    }
}
