using BarkFluff.Client.Core.Models;

namespace BarkFluff.Client.Core.Services;

public interface IApplicationDataStore
{
    Guid DeviceId { get; }

    Task InitializeAsync(CancellationToken cancellationToken = default);

    Task<bool> HasSeenWelcomeAsync(CancellationToken cancellationToken = default);

    Task MarkWelcomeSeenAsync(CancellationToken cancellationToken = default);

    Task<string?> GetLanguageAsync(CancellationToken cancellationToken = default);

    Task SaveLanguageAsync(string language, CancellationToken cancellationToken = default);

    Task<ApplicationThemeMode?> GetThemeAsync(CancellationToken cancellationToken = default);

    Task SaveThemeAsync(ApplicationThemeMode theme, CancellationToken cancellationToken = default);

    Task<WindowClosingBehavior?> GetWindowClosingBehaviorAsync(CancellationToken cancellationToken = default);

    Task SaveWindowClosingBehaviorAsync(WindowClosingBehavior behavior, CancellationToken cancellationToken = default);

    Task SaveSelectedNodeAsync(NodeProfile node, CancellationToken cancellationToken = default);

    Task<NodeProfile?> GetSelectedNodeAsync(CancellationToken cancellationToken = default);

    Task SaveNodeServiceConfigurationAsync(NodeConnection connection, CancellationToken cancellationToken = default);

    Task<NodeConnection?> GetNodeServiceConfigurationAsync(CancellationToken cancellationToken = default);

    Task SaveProtectedSessionAsync(byte[] protectedData, CancellationToken cancellationToken = default) => Task.CompletedTask;

    Task<byte[]?> GetProtectedSessionAsync(CancellationToken cancellationToken = default) => Task.FromResult<byte[]?>(null);

    Task DeleteProtectedSessionAsync(CancellationToken cancellationToken = default) => Task.CompletedTask;

    Task SaveProtectedPrivateChatKeyAsync(string scope, byte[] protectedData, CancellationToken cancellationToken = default) => Task.CompletedTask;

    Task<byte[]?> GetProtectedPrivateChatKeyAsync(string scope, CancellationToken cancellationToken = default) => Task.FromResult<byte[]?>(null);

    Task DeleteProtectedPrivateChatKeyAsync(string scope, CancellationToken cancellationToken = default) => Task.CompletedTask;

    Task DeleteAllProtectedPrivateChatKeysAsync(CancellationToken cancellationToken = default) => Task.CompletedTask;

    Task<string?> GetPreferenceAsync(string key, CancellationToken cancellationToken = default) => Task.FromResult<string?>(null);

    Task SavePreferenceAsync(string key, string value, CancellationToken cancellationToken = default) => Task.CompletedTask;
}
