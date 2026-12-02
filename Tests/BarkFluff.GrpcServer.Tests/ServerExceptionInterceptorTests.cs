using BarkFluff.Shared.Exceptions;
using BarkFluff.Shared.Exceptions.Identity;
using BarkFluff.Shared.Exceptions.Messages;

using Grpc.Core;

using Microsoft.Extensions.Logging;

using Moq;

namespace BarkFluff.GrpcServer.Tests;

public class ServerExceptionInterceptorTests
{
    [Fact]
    public async Task UnaryServerHandler_FailedPrecondition_PreservesStatusWithoutErrorLog()
    {
        var logger = new RecordingLogger<ServerExceptionInterceptor>();
        var interceptor = new ServerExceptionInterceptor(logger);
        var expected = new RpcException(new Status(StatusCode.FailedPrecondition, "No active subscriptions found"));

        var exception = await Assert.ThrowsAsync<RpcException>(() => interceptor.UnaryServerHandler<object, object>(
            new object(),
            Mock.Of<ServerCallContext>(),
            (_, _) => throw expected));

        exception.StatusCode.Should().Be(StatusCode.FailedPrecondition);
        logger.Levels.Should().Contain(LogLevel.Warning);
        logger.Levels.Should().NotContain(LogLevel.Error);
    }

    [Fact]
    public async Task UnaryServerHandler_Unavailable_PreservesStatusAndLogsError()
    {
        var logger = new RecordingLogger<ServerExceptionInterceptor>();
        var interceptor = new ServerExceptionInterceptor(logger);
        var expected = new RpcException(new Status(StatusCode.Unavailable, "Error connecting to subchannel"));

        var exception = await Assert.ThrowsAsync<RpcException>(() => interceptor.UnaryServerHandler<object, object>(
            new object(),
            Mock.Of<ServerCallContext>(),
            (_, _) => throw expected));

        exception.StatusCode.Should().Be(StatusCode.Unavailable);
        logger.Levels.Should().Contain(LogLevel.Error);
    }

    [Fact]
    public async Task UnaryServerHandler_IdentityProtectionError_UsesStatusAndErrorCodeTrailer()
    {
        var logger = new RecordingLogger<ServerExceptionInterceptor>();
        var interceptor = new ServerExceptionInterceptor(logger);
        var expected = new IdentityProtectionUnavailableException();

        var exception = await Assert.ThrowsAsync<RpcException>(() => interceptor.UnaryServerHandler<object, object>(
            new object(),
            Mock.Of<ServerCallContext>(),
            (_, _) => throw expected));

        exception.StatusCode.Should().Be(StatusCode.Unavailable);
        exception.Trailers.GetValue("x-error-code").Should().Be(expected.ErrorCode);
        logger.Levels.Should().Contain(LogLevel.Warning);
        logger.Levels.Should().NotContain(LogLevel.Error);
    }

    [Fact]
    public async Task UnaryServerHandler_ChatUnknown_UsesNotFoundAndStableWireErrorCode()
    {
        var logger = new RecordingLogger<ServerExceptionInterceptor>();
        var interceptor = new ServerExceptionInterceptor(logger);
        var expected = new ChatUnknownException();

        var exception = await Assert.ThrowsAsync<RpcException>(() => interceptor.UnaryServerHandler<object, object>(
            new object(),
            Mock.Of<ServerCallContext>(),
            (_, _) => throw expected));

        exception.StatusCode.Should().Be(StatusCode.NotFound);
        exception.Trailers.GetValue("x-error-code").Should().Be("D4B6F9A3-2C8E-4F7D-BD3A-4C9E2F6A3D04");
    }

    [Fact]
    public async Task UnaryServerHandler_UnhandledException_DoesNotExposeExceptionMessage()
    {
        var logger = new RecordingLogger<ServerExceptionInterceptor>();
        var interceptor = new ServerExceptionInterceptor(logger);
        const string secretMessage = "secret-db-password";
        var expectedBaseException = new BaseGrpcException();
        const string expectedErrorMessage = "Неизвестная ошибка";

        var exception = await Assert.ThrowsAsync<RpcException>(() => interceptor.UnaryServerHandler<object, object>(
            new object(),
            Mock.Of<ServerCallContext>(),
            (_, _) => throw new InvalidOperationException(secretMessage)));

        exception.StatusCode.Should().Be(StatusCode.Unknown);
        exception.Status.Detail.Should().Be(expectedErrorMessage);
        exception.Status.Detail.Should().NotContain(secretMessage);
        exception.Trailers.GetValue("x-error-code").Should().Be(expectedBaseException.ErrorCode);
        logger.Levels.Should().Contain(LogLevel.Error);
    }

    private sealed class RecordingLogger<T> : ILogger<T>
    {
        public List<LogLevel> Levels { get; } = [];

        public IDisposable? BeginScope<TState>(TState state) where TState : notnull => null;

        public bool IsEnabled(LogLevel logLevel) => true;

        public void Log<TState>(
            LogLevel logLevel,
            EventId eventId,
            TState state,
            Exception? exception,
            Func<TState, Exception?, string> formatter)
        {
            Levels.Add(logLevel);
        }
    }
}
