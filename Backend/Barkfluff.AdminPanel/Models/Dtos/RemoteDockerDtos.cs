namespace Barkfluff.AdminPanel.Models.Dtos;

public class SaveRemoteServerRequest
{
    public string Name { get; set; } = string.Empty;
    public string Host { get; set; } = string.Empty;
    public int Port { get; set; } = 22;
    public string Username { get; set; } = string.Empty;
    public string? Password { get; set; }
    public string HostKeyFingerprint { get; set; } = string.Empty;
    public string ProjectName { get; set; } = string.Empty;
    public string ProjectDirectory { get; set; } = string.Empty;
    public List<string> ComposeFiles { get; set; } = [];
}

public record DiscoveredProject(string ProjectName, string ProjectDirectory, List<string> ComposeFiles);

public record RemoteServerDto(Guid Id, string Name, string Host, int Port, string Username, string HostKeyFingerprint,
    string ProjectName, string ProjectDirectory, IReadOnlyList<string> ComposeFiles,
    bool CanConnect, string? BlockedReason, bool IsPasswordConfigured, DateTime CreatedAtUtc, DateTime UpdatedAtUtc);

public class SaveRemoteSshQuickActionRequest
{
    public string Name { get; set; } = string.Empty;
    public string Commands { get; set; } = string.Empty;
}

public record RemoteSshQuickActionDto(Guid Id, string Name, string Commands);

public record RemoteComposeServiceDto(string Name, string State, string Status, string? Image);

public record SshActionResponseDto(bool Success, string Message);
