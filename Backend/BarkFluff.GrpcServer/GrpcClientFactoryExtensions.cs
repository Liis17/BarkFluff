using BarkFluff.Shared.Auth;
using BarkFluff.Shared.Exceptions.Interceptors;

using Microsoft.Extensions.DependencyInjection;

namespace BarkFluff.GrpcServer;

public static class GrpcClientFactoryExtensions
{
    public static IHttpClientBuilder AddBarkFluffServiceInterceptors(
        this IHttpClientBuilder clientBuilder,
        Func<JwtClientInterceptor> jwtInterceptorFactory)
    {
        return clientBuilder
            .AddInterceptor(() => jwtInterceptorFactory())
            .AddInterceptor(() => new ExceptionClientInterceptor());
    }
}
