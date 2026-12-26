using Barkfluff.CloudMessaging.Services;
using FirebaseAdmin.Messaging;
using Grpc.Core;

namespace BarkFluff.CloudMessaging.Tests;

public static class TestHelper
{
    public static FirebaseService CaptureAndroid(List<Message> sent, ILogger<FirebaseService>? logger = null) =>
        new(logger ?? Mock.Of<ILogger<FirebaseService>>(), Mock.Of<IConfiguration>(), null, null,
            (messages, _) =>
            {
                sent.AddRange(messages);
                return Task.FromException<BatchResponse>(new HttpRequestException($"capture {messages[0].Token}"));
            });

    public static ILogger<T> CreateLogger<T>()
    {
        return Mock.Of<ILogger<T>>();
    }

    public static AsyncUnaryCall<T> CreateAsyncCall<T>(T response) where T : class
    {
        return new AsyncUnaryCall<T>(
            Task.FromResult(response),
            Task.FromResult(new Metadata()),
            () => Status.DefaultSuccess,
            () => Metadata.Empty,
            () => { });
    }

    public static Mock<ILogger<T>> CreateLoggerMock<T>()
    {
        return new Mock<ILogger<T>>();
    }
}
