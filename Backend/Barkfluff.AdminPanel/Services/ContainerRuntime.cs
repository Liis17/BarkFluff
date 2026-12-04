namespace Barkfluff.AdminPanel.Services;

/// <summary>
/// Состояние контейнера из docker inspect, нужное для обновления без простоя.
/// Health = none, если HEALTHCHECK не задан. NetworkAddresses — имя сети → IP в ней.
/// StopTimeoutSeconds — Config.StopTimeout, null — Docker-дефолт.
/// RestartCount — сколько раз Docker перезапустил контейнер по restart policy (признак crash-loop).
/// </summary>
public sealed record ContainerRuntime(
    string Id,
    string State,
    string Health,
    string ImageId,
    DateTime StartedAtUtc,
    IReadOnlyDictionary<string, string> NetworkAddresses,
    int? StopTimeoutSeconds,
    int RestartCount);
