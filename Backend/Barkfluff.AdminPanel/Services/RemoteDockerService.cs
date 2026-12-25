using Barkfluff.AdminPanel.Data;
using Barkfluff.AdminPanel.Models;
using Barkfluff.AdminPanel.Models.Dtos;

using Microsoft.Extensions.Caching.Memory;

using System.Collections.Concurrent;
using System.Text.Json;
using System.Text.RegularExpressions;

namespace Barkfluff.AdminPanel.Services;

public class RemoteDockerService
{
    private static readonly TimeSpan ServicesCacheTtl = TimeSpan.FromSeconds(10);
    private static readonly Regex FingerprintPattern = new(@"\ASHA256:[A-Za-z0-9+/]{43}\z");
    private static readonly Regex ProjectNamePattern = new("^[a-z0-9][a-z0-9_-]{0,62}$", RegexOptions.Compiled);
    private static readonly Regex ServiceNamePattern = new("^[a-zA-Z0-9][a-zA-Z0-9_-]*$", RegexOptions.Compiled);
    private const string ComposePsMarker = "__BARKFLUFF_COMPOSE_PS__";

    private readonly RemoteDockerDbContext _db;
    private readonly IRemoteSshClient _sshClient;
    private readonly IMemoryCache _cache;
    private readonly ILogger<RemoteDockerService> _logger;
    private readonly ConcurrentDictionary<Guid, SemaphoreSlim> _serverLocks = new();

    public RemoteDockerService(RemoteDockerDbContext db, IRemoteSshClient sshClient, IMemoryCache cache,
        ILogger<RemoteDockerService> logger)
    {
        _db = db;
        _sshClient = sshClient;
        _cache = cache;
        _logger = logger;
    }

    private static string ServicesCacheKey(Guid serverId) => $"remote-compose:services:{serverId}";
    private SemaphoreSlim GetServerLock(Guid serverId) =>
        _serverLocks.GetOrAdd(serverId, _ => new SemaphoreSlim(1, 1));

    public IReadOnlyList<RemoteServerDto> GetServers() => _db.Servers.FindAll()
        .OrderBy(x => x.Name)
        .Select(ToDto)
        .ToList();

    public IReadOnlyList<RemoteSshQuickActionDto> GetQuickActions(Guid serverId)
    {
        RequireServer(serverId);
        return _db.QuickActions.Find(x => x.ServerId == serverId)
            .OrderBy(x => x.Name)
            .Select(ToDto)
            .ToList();
    }

    public RemoteSshQuickActionDto CreateQuickAction(Guid serverId, SaveRemoteSshQuickActionRequest request)
    {
        RequireServer(serverId);
        ValidateQuickActionRequest(request);

        var action = new RemoteSshQuickAction
        {
            ServerId = serverId,
            Name = request.Name.Trim(),
            Commands = request.Commands
        };
        _db.QuickActions.Insert(action);
        return ToDto(action);
    }

    public RemoteSshQuickActionDto? UpdateQuickAction(Guid serverId, Guid actionId, SaveRemoteSshQuickActionRequest request)
    {
        RequireServer(serverId);
        var action = _db.QuickActions.FindById(actionId);
        if (action is null || action.ServerId != serverId)
            return null;

        ValidateQuickActionRequest(request);
        action.Name = request.Name.Trim();
        action.Commands = request.Commands;
        _db.QuickActions.Update(action);
        return ToDto(action);
    }

    public bool DeleteQuickAction(Guid serverId, Guid actionId)
    {
        RequireServer(serverId);
        var action = _db.QuickActions.FindById(actionId);
        return action is not null && action.ServerId == serverId && _db.QuickActions.Delete(actionId);
    }

    public static Task<string> ReadHostKeyAsync(SaveRemoteServerRequest request, CancellationToken cancellationToken)
    {
        ValidateAddress(request);
        return SshNetRemoteSshClient.ReadHostKeyAsync(new RemoteServer
        {
            Host = request.Host.Trim(), Port = request.Port, Username = request.Username.Trim()
        }, cancellationToken);
    }

    public async Task<List<DiscoveredProject>> DiscoverProjectsAsync(SaveRemoteServerRequest request,
        CancellationToken cancellationToken)
    {
        ValidateConnection(request, passwordRequired: true);
        const string command = """
            docker ps -a --filter label=com.docker.compose.project --format '[{{json (.Label "com.docker.compose.project")}},{{json (.Label "com.docker.compose.project.working_dir")}},{{json (.Label "com.docker.compose.project.config_files")}}]'
            """;
        var server = new RemoteServer
        {
            Host = request.Host.Trim(), Port = request.Port, Username = request.Username.Trim(),
            Password = request.Password!, HostKeyFingerprint = request.HostKeyFingerprint.Trim()
        };
        var result = await _sshClient.RunAsync(server, command, cancellationToken);
        if (result.ExitCode != 0)
            throw new InvalidOperationException("Не удалось получить список контейнеров. Проверьте доступ к Docker.");

        var projects = new List<DiscoveredProject>();
        foreach (var line in result.Stdout.Split('\n', StringSplitOptions.TrimEntries | StringSplitOptions.RemoveEmptyEntries)
                     .Distinct(StringComparer.Ordinal))
        {
            try
            {
                if (JsonSerializer.Deserialize<string[]>(line) is not [string name, string path, string config])
                    continue;
                var directory = path.TrimEnd('/');
                var prefix = directory + "/";
                var files = config.Split(',').Select(file =>
                    file.StartsWith(prefix, StringComparison.Ordinal) ? file[prefix.Length..] : file).ToList();
                ValidateProject(name, directory, files);
                projects.Add(new(name, directory, files));
            }
            catch (JsonException) { continue; }
            catch (ArgumentException) { continue; }
        }
        return projects;
    }

    public async Task<RemoteServerDto> CreateServerAsync(SaveRemoteServerRequest request,
        CancellationToken cancellationToken = default)
    {
        ValidateServerRequest(request, passwordRequired: true);
        EnsureServerNameIsAvailable(request.Name, null);

        var server = CreateServer(request);
        await ValidateConnectionAndProjectAsync(server, cancellationToken);
        _db.Servers.Insert(server);
        return ToDto(server);
    }

    public async Task<RemoteServerDto?> UpdateServerAsync(Guid serverId, SaveRemoteServerRequest request,
        CancellationToken cancellationToken = default)
    {
        var server = _db.Servers.FindById(serverId);
        if (server is null)
            return null;

        ValidateServerRequest(request, passwordRequired: server.Host != request.Host?.Trim() ||
            server.Port != request.Port || server.Username != request.Username?.Trim() ||
            server.HostKeyFingerprint != request.HostKeyFingerprint?.Trim());
        EnsureServerNameIsAvailable(request.Name, serverId);

        server.Name = request.Name.Trim();
        server.Host = request.Host.Trim();
        server.Port = request.Port;
        server.Username = request.Username.Trim();
        server.HostKeyFingerprint = request.HostKeyFingerprint.Trim();
        server.ProjectName = request.ProjectName.Trim();
        server.ProjectDirectory = request.ProjectDirectory.Trim();
        server.ComposeFiles = request.ComposeFiles.Select(x => x.Trim()).ToList();
        if (!string.IsNullOrWhiteSpace(request.Password))
            server.Password = request.Password;
        server.UpdatedAtUtc = DateTime.UtcNow;

        await ValidateConnectionAndProjectAsync(server, cancellationToken);
        _db.Servers.Update(server);
        InvalidateServicesCache(serverId);
        return ToDto(server);
    }

    public bool DeleteServer(Guid serverId)
    {
        _db.QuickActions.DeleteMany(x => x.ServerId == serverId);
        InvalidateServicesCache(serverId);
        return _db.Servers.Delete(serverId);
    }

    public async Task<IReadOnlyList<RemoteComposeServiceDto>> GetServicesAsync(Guid serverId,
        CancellationToken cancellationToken = default)
    {
        var server = RequireServer(serverId);
        var cacheKey = ServicesCacheKey(serverId);
        if (_cache.TryGetValue(cacheKey, out IReadOnlyList<RemoteComposeServiceDto>? cached) && cached is not null)
            return cached;

        var gate = GetServerLock(serverId);
        await gate.WaitAsync(cancellationToken);
        try
        {
            if (_cache.TryGetValue(cacheKey, out cached) && cached is not null)
                return cached;

            var services = await ListProjectServicesAsync(server, cancellationToken);
            _cache.Set(cacheKey, services, ServicesCacheTtl);
            return services;
        }
        finally
        {
            gate.Release();
        }
    }

    public Task<IRemoteSshShell> OpenShellAsync(Guid serverId, CancellationToken cancellationToken = default) =>
        _sshClient.OpenShellAsync(RequireServer(serverId), cancellationToken);

    public async Task<SshActionResponseDto> ExecuteServiceActionAsync(Guid serverId, string serviceName, string action,
        CancellationToken cancellationToken = default)
    {
        var server = RequireServer(serverId);
        if (!ServiceNamePattern.IsMatch(serviceName))
            return Fail("Некорректное имя Compose-сервиса");

        try
        {
            var services = await GetServicesAsync(serverId, cancellationToken);
            if (!services.Any(x => string.Equals(x.Name, serviceName, StringComparison.Ordinal)))
                return Fail("Сервис не найден в настроенном Compose-проекте");

            var operation = action switch
            {
                "start" => $"up -d --no-deps {EscapeShell(serviceName)}",
                "stop" => $"stop {EscapeShell(serviceName)}",
                "restart" => $"restart {EscapeShell(serviceName)}",
                _ => null
            };
            if (operation is null)
                return Fail("Неизвестное действие");

            var result = await _sshClient.RunAsync(server, BuildComposeCommand(server, operation), cancellationToken);
            if (result.ExitCode != 0)
                return Fail($"Compose-команда завершилась с кодом {result.ExitCode}");

            InvalidateServicesCache(serverId);
            _logger.LogInformation("Действие {Action} над Compose-сервисом {Service} на {Server} выполнено",
                action, serviceName, server.Name);
            return Ok($"Сервис {serviceName}: {ActionLabel(action)}");
        }
        catch (Exception ex)
        {
            _logger.LogWarning(ex, "Не удалось выполнить Compose-действие {Action} над {Service} на {Server}",
                action, serviceName, server.Name);
            return Fail("Не удалось выполнить действие через SSH для настроенного Compose-проекта");
        }
    }

    public async Task<SshActionResponseDto> ExecuteProjectActionAsync(Guid serverId, string action,
        CancellationToken cancellationToken = default)
    {
        var server = RequireServer(serverId);
        if (action is not ("restart" or "update"))
            return Fail("Неизвестное действие с проектом");

        try
        {
            var command = action == "update"
                ? $"docker compose{ComposeOptions(server)} pull --ignore-buildable && docker compose{ComposeOptions(server)} build --pull --build-arg LOGNARA_REFRESH=$(date +%s) && docker compose{ComposeOptions(server)} up -d --pull never"
                : BuildComposeCommand(server, "restart");
            var result = await _sshClient.RunAsync(server, command, cancellationToken);
            if (result.ExitCode != 0)
                return Fail($"Compose-команда завершилась с кодом {result.ExitCode}");

            InvalidateServicesCache(serverId);
            _logger.LogInformation("Действие {Action} над Compose-проектом {Project} на {Server} выполнено",
                action, server.ProjectName, server.Name);
            return Ok(action == "update" ? "Образы обновлены, Compose-проект пересоздан" : "Compose-проект перезапущен");
        }
        catch (Exception ex)
        {
            _logger.LogWarning(ex, "Не удалось выполнить Compose-действие {Action} для проекта {Project} на {Server}",
                action, server.ProjectName, server.Name);
            return Fail("Не удалось выполнить действие через SSH для настроенного Compose-проекта");
        }
    }

    private async Task ValidateConnectionAndProjectAsync(RemoteServer server, CancellationToken cancellationToken)
    {
        await _sshClient.TestConnectionAsync(server, cancellationToken);
        var result = await _sshClient.RunAsync(server, BuildComposeCommand(server, "config --services"), cancellationToken);
        if (result.ExitCode != 0 || string.IsNullOrWhiteSpace(result.Stdout))
            throw new InvalidOperationException("SSH-подключение открыто, но настроенный Compose-проект недоступен этому пользователю.");
    }

    private async Task<IReadOnlyList<RemoteComposeServiceDto>> ListProjectServicesAsync(RemoteServer server,
        CancellationToken cancellationToken)
    {
        var command = BuildComposeCommand(server, "config --services") +
                      $" && printf '\\n{ComposePsMarker}\\n' && " +
                      BuildComposeCommand(server, "ps --all --format json");
        var result = await _sshClient.RunAsync(server, command, cancellationToken);
        if (result.ExitCode != 0)
            throw new InvalidOperationException("Не удалось прочитать настроенный Compose-проект через SSH.");

        var marker = $"\n{ComposePsMarker}\n";
        var markerIndex = result.Stdout.IndexOf(marker, StringComparison.Ordinal);
        if (markerIndex < 0)
            throw new InvalidOperationException("SSH-команда вернула неполный ответ Compose.");

        var serviceNames = result.Stdout[..markerIndex]
            .Split('\n', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries)
            .Where(x => ServiceNamePattern.IsMatch(x))
            .Distinct(StringComparer.Ordinal)
            .ToList();
        var services = serviceNames.ToDictionary(
            x => x,
            x => new RemoteComposeServiceDto(x, "not_created", "Контейнер не создан", null),
            StringComparer.Ordinal);

        foreach (var line in result.Stdout[(markerIndex + marker.Length)..]
                     .Split('\n', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries))
        {
            try
            {
                using var document = JsonDocument.Parse(line);
                var root = document.RootElement;
                var name = root.GetStringOrDefault("Service");
                if (!services.ContainsKey(name))
                    continue;

                var current = services[name];
                var state = root.GetStringOrDefault("State");
                var status = root.GetStringOrDefault("Status");
                var image = root.GetStringOrDefault("Image");
                services[name] = MergeStatus(current, state, status, image);
            }
            catch (JsonException)
            {
                _logger.LogDebug("Пропущена некорректная строка Compose ps для {Server}", server.Name);
            }
        }

        return services.Values.OrderBy(x => x.Name, StringComparer.Ordinal).ToList();
    }

    private static RemoteComposeServiceDto MergeStatus(RemoteComposeServiceDto current,
        string state, string status, string image)
    {
        if (current.State == "running" && state != "running")
            return current;

        return new RemoteComposeServiceDto(
            current.Name,
            string.IsNullOrWhiteSpace(state) ? "unknown" : state,
            string.IsNullOrWhiteSpace(status) ? state : status,
            string.IsNullOrWhiteSpace(image) ? current.Image : image);
    }

    private static string BuildComposeCommand(RemoteServer server, string operation) =>
        $"docker compose{ComposeOptions(server)} {operation}";

    private static string ComposeOptions(RemoteServer server)
    {
        var options = $" --project-name {EscapeShell(server.ProjectName)} --project-directory {EscapeShell(server.ProjectDirectory)}";
        foreach (var composeFile in server.ComposeFiles)
            options += $" -f {EscapeShell($"{server.ProjectDirectory.TrimEnd('/')}/{composeFile}")}";
        return options;
    }

    private void InvalidateServicesCache(Guid serverId) => _cache.Remove(ServicesCacheKey(serverId));

    private RemoteServer RequireServer(Guid serverId)
    {
        var server = _db.Servers.FindById(serverId) ?? throw new KeyNotFoundException("SSH-сервер не найден");
        if (GetBlockedReason(server) is { } reason)
            throw new InvalidOperationException(reason);
        return server;
    }

    private void EnsureServerNameIsAvailable(string name, Guid? exceptId)
    {
        var normalizedName = name.Trim();
        var existing = _db.Servers.FindAll().FirstOrDefault(x =>
            string.Equals(x.Name, normalizedName, StringComparison.OrdinalIgnoreCase));
        if (existing is not null && existing.Id != exceptId)
            throw new ArgumentException("SSH-сервер с таким названием уже существует");
    }

    private static RemoteServer CreateServer(SaveRemoteServerRequest request) => new()
    {
        Name = request.Name.Trim(),
        Host = request.Host.Trim(),
        Port = request.Port,
        Username = request.Username.Trim(),
        Password = request.Password!,
        HostKeyFingerprint = request.HostKeyFingerprint.Trim(),
        ProjectName = request.ProjectName.Trim(),
        ProjectDirectory = request.ProjectDirectory.Trim(),
        ComposeFiles = request.ComposeFiles.Select(x => x.Trim()).ToList()
    };

    private static void ValidateAddress(SaveRemoteServerRequest request)
    {
        if (string.IsNullOrWhiteSpace(request.Name) || string.IsNullOrWhiteSpace(request.Host) ||
            string.IsNullOrWhiteSpace(request.Username))
            throw new ArgumentException("Название, host и SSH-пользователь обязательны");
        if (string.Equals(request.Username.Trim(), "root", StringComparison.OrdinalIgnoreCase))
            throw new ArgumentException("Для SSH используйте отдельного ограниченного пользователя, не root");
        if (request.Port is < 1 or > 65535)
            throw new ArgumentException("SSH-порт должен быть от 1 до 65535");
    }

    private static void ValidateConnection(SaveRemoteServerRequest request, bool passwordRequired)
    {
        ValidateAddress(request);
        if (!FingerprintPattern.IsMatch(request.HostKeyFingerprint?.Trim() ?? ""))
            throw new ArgumentException("Укажите SHA256-отпечаток ключа SSH-сервера");
        if (passwordRequired && string.IsNullOrWhiteSpace(request.Password))
            throw new ArgumentException("SSH-пароль обязателен");
    }

    private static void ValidateServerRequest(SaveRemoteServerRequest request, bool passwordRequired)
    {
        ValidateConnection(request, passwordRequired);
        ValidateProject(request.ProjectName, request.ProjectDirectory, request.ComposeFiles);
    }

    private static void ValidateProject(string name, string directory, List<string> files)
    {
        if (!ProjectNamePattern.IsMatch(name?.Trim() ?? string.Empty))
            throw new ArgumentException("Имя Compose-проекта должно содержать строчные буквы, цифры, дефисы или подчёркивания");
        if (!IsSafeProjectDirectory(directory))
            throw new ArgumentException("Укажите абсолютный каталог Compose-проекта на Linux-сервере");
        if (files is null || files.Count is < 1 or > 8 ||
            files.Any(x => !IsSafeComposeFile(x)) ||
            files.Distinct(StringComparer.Ordinal).Count() != files.Count)
            throw new ArgumentException("Укажите от 1 до 8 уникальных Compose-файлов относительно каталога проекта");
    }

    private static bool IsSafeProjectDirectory(string? value)
    {
        if (string.IsNullOrWhiteSpace(value) || value.Trim() == "/" || !value.StartsWith("/", StringComparison.Ordinal) ||
            value.Contains('\\') || value.Any(char.IsControl))
            return false;

        return !value.Split('/', StringSplitOptions.RemoveEmptyEntries).Any(x => x is "." or "..");
    }

    private static bool IsSafeComposeFile(string? value)
    {
        if (string.IsNullOrWhiteSpace(value) || value.StartsWith("/", StringComparison.Ordinal) ||
            value.Contains('\\') || value.Any(char.IsControl))
            return false;

        var segments = value.Split('/');
        return segments.All(x => x.Length > 0 && x is not "." and not "..") &&
               (value.EndsWith(".yml", StringComparison.OrdinalIgnoreCase) ||
                value.EndsWith(".yaml", StringComparison.OrdinalIgnoreCase));
    }

    private static string? GetBlockedReason(RemoteServer server)
    {
        if (string.Equals(server.Username?.Trim(), "root", StringComparison.OrdinalIgnoreCase))
            return "Сохранённая root-сессия отключена; задайте ограниченного SSH-пользователя";
        if (!FingerprintPattern.IsMatch(server.HostKeyFingerprint ?? ""))
            return "Укажите проверенный SHA256-отпечаток SSH-сервера";
        if (!IsSafeProjectDirectory(server.ProjectDirectory) ||
            !ProjectNamePattern.IsMatch(server.ProjectName ?? string.Empty) ||
            server.ComposeFiles is null || server.ComposeFiles.Count == 0 || server.ComposeFiles.Any(x => !IsSafeComposeFile(x)))
            return "Настройте абсолютный каталог, имя проекта и Compose-файлы";
        return null;
    }

    private static void ValidateQuickActionRequest(SaveRemoteSshQuickActionRequest request)
    {
        if (string.IsNullOrWhiteSpace(request.Name))
            throw new ArgumentException("Укажите название командного пресета");
        if (request.Name.Trim().Length > 80)
            throw new ArgumentException("Название командного пресета не должно превышать 80 символов");
        if (string.IsNullOrWhiteSpace(request.Commands))
            throw new ArgumentException("Укажите хотя бы одну SSH-команду");
        if (request.Commands.Length > 10000)
            throw new ArgumentException("Последовательность команд не должна превышать 10000 символов");
    }

    private static RemoteServerDto ToDto(RemoteServer server)
    {
        var reason = GetBlockedReason(server);
        return new RemoteServerDto(server.Id, server.Name, server.Host, server.Port, server.Username, server.HostKeyFingerprint,
            server.ProjectName ?? string.Empty, server.ProjectDirectory ?? string.Empty,
            server.ComposeFiles ?? [], reason is null, reason, !string.IsNullOrWhiteSpace(server.Password),
            server.CreatedAtUtc, server.UpdatedAtUtc);
    }

    private static RemoteSshQuickActionDto ToDto(RemoteSshQuickAction action) =>
        new(action.Id, action.Name, action.Commands);

    private static string EscapeShell(string value) => $"'{value.Replace("'", "'\\''", StringComparison.Ordinal)}'";

    private static string ActionLabel(string action) => action switch
    {
        "start" => "запущен",
        "stop" => "остановлен",
        "restart" => "перезапущен",
        _ => "обработан"
    };

    private static SshActionResponseDto Ok(string message) => new(true, message);
    private static SshActionResponseDto Fail(string message) => new(false, message);
}

internal static class RemoteComposeJsonExtensions
{
    public static string GetStringOrDefault(this JsonElement element, string propertyName) =>
        element.TryGetProperty(propertyName, out var property) ? property.GetString() ?? string.Empty : string.Empty;
}
