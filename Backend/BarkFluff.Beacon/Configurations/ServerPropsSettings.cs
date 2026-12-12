namespace BarkFluff.Beacon.Configurations;

public class ServerPropsSettings
{
    public string Name { get; set; } = string.Empty;

    public string Description { get; set; } = string.Empty;

    public string PublicName { get; set; } = string.Empty;

    public string Location { get; set; } = string.Empty;

    // Необязательная страница статуса ноды. Пусто — Navigator не показывает ссылку на статус.
    public string StatusEndpoint { get; set; } = string.Empty;
}