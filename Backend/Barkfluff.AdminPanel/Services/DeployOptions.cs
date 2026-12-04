namespace Barkfluff.AdminPanel.Services;

/// <summary>
/// Настройки плавного обновления (секция Deploy).
/// Выключено — обновление идёт прежним путём с пересозданием контейнера.
/// </summary>
public sealed class DeployOptions
{
    public const string SectionName = "Deploy";

    /// <summary>Выполнять плавное обновление сервисов: новая версия поднимается рядом с прежней до остановки прежней</summary>
    public bool ZeroDowntime { get; set; }

    /// <summary>Пауза между готовностью новой версии и остановкой прежней: nginx должен обновить DNS-адрес</summary>
    public int DnsSettleSeconds { get; set; } = 35;

    /// <summary>Сколько ждать готовности новой версии, прежде чем откатиться</summary>
    public int ReadyTimeoutSeconds { get; set; } = 120;

    /// <summary>Интервал опроса состояния и readiness новой версии</summary>
    public int ReadyPollSeconds { get; set; } = 3;
}
