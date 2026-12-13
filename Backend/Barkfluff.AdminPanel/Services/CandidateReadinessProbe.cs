using System.Text.Json;

using Barkfluff.AdminPanel.Models;

namespace Barkfluff.AdminPanel.Services;

/// <summary>Снимок /health/ready: статус и время проверки на стороне сервиса (checkedAtUtc).</summary>
public sealed record ReadinessObservation(string Status, DateTime CheckedAtUtc);

/// <summary>Проба готовности новой версии по её адресу в общей Docker-сети панели.</summary>
public interface ICandidateReadinessProbe
{
    /// <summary>null — ответа не было (соединение, таймаут, неожиданное тело).</summary>
    Task<ReadinessObservation?> ProbeAsync(string service, string address, CancellationToken cancellationToken);
}

public sealed class CandidateReadinessProbe(
    IHttpClientFactory httpClientFactory,
    IConfiguration configuration,
    ILogger<CandidateReadinessProbe> logger) : ICandidateReadinessProbe
{
    private static readonly TimeSpan RequestTimeout = TimeSpan.FromSeconds(5);

    public async Task<ReadinessObservation?> ProbeAsync(string service, string address, CancellationToken cancellationToken)
    {
        var platform = PlatformServiceRegistry.All.FirstOrDefault(s => s.Container.Equals(service, StringComparison.OrdinalIgnoreCase))
            ?? throw new InvalidOperationException($"Сервис {service} не описан в реестре платформы.");
        if (platform.ProbeDefaultHost is null)
            throw new InvalidOperationException($"Для сервиса {service} не задан порт пробы.");

        // Тот же источник адреса, что у HealthCollectorService: переопределение из конфигурации или значение по умолчанию
        var overridden = platform.ProbeConfigKey is { } key ? configuration[key] : null;
        var probeBase = new Uri(overridden ?? platform.ProbeDefaultHost);
        var client = httpClientFactory.CreateClient(platform.ProbeHttp1 ? "health-probes-http1" : "health-probes");

        using var timeout = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
        timeout.CancelAfter(RequestTimeout);
        try
        {
            // 503 для down приходит с тем же JSON-снимком, поэтому статус читаем из тела
            using var response = await client.GetAsync($"{probeBase.Scheme}://{address}:{probeBase.Port}/health/ready", timeout.Token);
            var body = await response.Content.ReadAsStringAsync(timeout.Token);
            using var document = JsonDocument.Parse(body);
            var root = document.RootElement;
            var status = root.GetProperty("status").GetString() ?? string.Empty;
            var checkedAt = root.GetProperty("checkedAtUtc").GetDateTime();
            return new ReadinessObservation(status, DateTime.SpecifyKind(checkedAt, DateTimeKind.Utc));
        }
        catch (Exception ex) when (ex is not OperationCanceledException || !cancellationToken.IsCancellationRequested)
        {
            logger.LogDebug(ex, "Проба готовности {Service} по адресу {Address} не получила ответа", service, address);
            return null;
        }
    }
}
