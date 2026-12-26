using Barkfluff.AdminPanel.Models;

using Renci.SshNet;

namespace Barkfluff.AdminPanel.Services;

public class SshNetRemoteSshClient : IRemoteSshClient
{
    internal static async Task WriteToShellAsync(Stream stream, byte[] buffer, int offset, int count,
        CancellationToken cancellationToken = default)
    {
        await stream.WriteAsync(buffer, offset, count, cancellationToken);
        await stream.FlushAsync(cancellationToken);
    }

    public static async Task<string> ReadHostKeyAsync(RemoteServer server, CancellationToken cancellationToken)
    {
        using var client = new SshClient(CreateConnectionInfo(server));
        string? fingerprint = null;
        client.HostKeyReceived += (_, key) =>
        {
            key.CanTrust = false;
            fingerprint = $"SHA256:{key.FingerPrintSHA256}";
        };
        try
        {
            await client.ConnectAsync(cancellationToken);
        }
        catch (Renci.SshNet.Common.SshConnectionException) when (fingerprint != null)
        {
            return fingerprint;
        }
        throw new InvalidOperationException("Не удалось получить ключ сервера");
    }

    public async Task TestConnectionAsync(RemoteServer server, CancellationToken cancellationToken = default)
    {
        using var client = CreateClient(server);
        await client.ConnectAsync(cancellationToken);
        client.Disconnect();
    }

    public async Task<RemoteSshCommandResult> RunAsync(RemoteServer server, string command, CancellationToken cancellationToken = default)
    {
        using var client = CreateClient(server);
        await client.ConnectAsync(cancellationToken);
        try
        {
            using var sshCommand = client.CreateCommand(command);
            sshCommand.CommandTimeout = TimeSpan.FromMinutes(30);
            await sshCommand.ExecuteAsync(cancellationToken);
            return new RemoteSshCommandResult(sshCommand.Result, sshCommand.Error, sshCommand.ExitStatus ?? -1);
        }
        finally
        {
            client.Disconnect();
        }
    }

    public async Task<IRemoteSshShell> OpenShellAsync(RemoteServer server, CancellationToken cancellationToken = default)
    {
        var client = CreateClient(server);
        try
        {
            await client.ConnectAsync(cancellationToken);
            var stream = client.CreateShellStream("xterm-256color", 120, 32, 0, 0, 16 * 1024);
            return new SshNetRemoteSshShell(client, stream);
        }
        catch
        {
            client.Dispose();
            throw;
        }
    }

    private static SshClient CreateClient(RemoteServer server)
    {
        var client = new SshClient(CreateConnectionInfo(server));
        client.HostKeyReceived += (_, key) =>
            key.CanTrust = server.HostKeyFingerprint == $"SHA256:{key.FingerPrintSHA256}";
        return client;
    }

    private static Renci.SshNet.ConnectionInfo CreateConnectionInfo(RemoteServer server)
    {
        var passwordAuth = new PasswordAuthenticationMethod(server.Username, server.Password);
        var keyboardAuth = new KeyboardInteractiveAuthenticationMethod(server.Username);
        keyboardAuth.AuthenticationPrompt += (_, e) =>
        {
            foreach (var prompt in e.Prompts)
                prompt.Response = server.Password;
        };

        return new Renci.SshNet.ConnectionInfo(server.Host, server.Port, server.Username, passwordAuth, keyboardAuth)
        {
            Timeout = TimeSpan.FromSeconds(15)
        };
    }

    private sealed class SshNetRemoteSshShell(SshClient client, ShellStream stream) : IRemoteSshShell
    {
        private int _disposed;

        // ShellStream не переопределяет ReadAsync: базовая реализация блокируется в Read и не видит отмену.
        // Закрытие потока будит ожидающий Read, и он возвращает 0
        public async Task<int> ReadAsync(byte[] buffer, int offset, int count, CancellationToken cancellationToken = default)
        {
            cancellationToken.ThrowIfCancellationRequested();
            await using var registration = cancellationToken.Register(() => _ = DisposeAsync());
            return await stream.ReadAsync(buffer, offset, count, CancellationToken.None);
        }

        public Task WriteAsync(byte[] buffer, int offset, int count, CancellationToken cancellationToken = default) =>
            WriteToShellAsync(stream, buffer, offset, count, cancellationToken);

        public ValueTask DisposeAsync()
        {
            if (Interlocked.Exchange(ref _disposed, 1) != 0)
                return ValueTask.CompletedTask;

            stream.Dispose();
            client.Dispose();
            return ValueTask.CompletedTask;
        }
    }
}
