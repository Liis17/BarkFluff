using Yarp.ReverseProxy.Configuration;

namespace BarkFluff.Web.Infrastructure;

internal static class GatewayConfiguration
{
    internal static void AddWebGateway(this IServiceCollection services, IConfiguration configuration, bool isShellMode, bool isProxyMode)
    {
        // В Proxy-режиме адрес origin-ноды обязателен — fail fast, а не 502 на первом запросе.
        if (isProxyMode && Uri.TryCreate(configuration["Web:Proxy:Target"], UriKind.Absolute, out var proxyTargetUri))
        {
            if (proxyTargetUri.Scheme != Uri.UriSchemeHttp && proxyTargetUri.Scheme != Uri.UriSchemeHttps)
                throw new InvalidOperationException("Web:Proxy:Target должен быть http(s):// адресом Web-шлюза ноды");
        }
        else if (isProxyMode)
        {
            throw new InvalidOperationException("Web:Mode=Proxy требует Web:Proxy:Target (публичный адрес Web-шлюза ноды, например https://web.barkfluff.com)");
        }

        // YARP reverse-proxy — по одному кластеру на каждый backend-сервис
        // gRPC-Web middleware (ниже) превращает входящий HTTP/1.1 gRPC-Web запрос
        // в обычный gRPC HTTP/2, после чего YARP форвардит его в соответствующий сервис.
        // В Proxy-режиме один кластер remote уводит весь трафик на Web-шлюз origin-ноды.
        services.AddReverseProxy()
            .LoadFromMemory(BuildRoutes(isShellMode, isProxyMode), BuildClusters(configuration, isShellMode, isProxyMode));

    }

    internal static IReadOnlyList<RouteConfig> BuildRoutes(bool isShellMode, bool isProxyMode)
    {
        // Proxy-режим: один catch-all маршрут. Все пути (gRPC-сервисы, /api/files/upload,
        // /ping/{service}, /pwa-config.js и любые будущие эндпоинты) уходят на Web-шлюз
        // ноды без изменений — прокси не нужно править при появлении новых маршрутов.
        // Литеральные эндпоинты этого хоста (/health, /ping, /node-config.js, /media/*,
        // /messenger) выигрывают у catch-all по специфичности маршрута.
        if (isProxyMode)
        {
            return new List<RouteConfig>
            {
                new RouteConfig
                {
                    RouteId = "remote-catchall",
                    ClusterId = "remote",
                    Match = new RouteMatch { Path = "/{**catchall}" }
                }
            };
        }

        // Полные имена gRPC-сервисов из *_api.proto (package + service).
        // Navigator — единственный маршрут, который есть и в shell-режиме: с него
        // начинается выбор ноды, а сам каталог живёт вне ноды.
        (string route, string cluster, string path)[] grpcRoutes = isShellMode
            ? new[]
            {
                ("navigator", "navigator", "/barkfluff.navigator.NavigatorApi/{**catchall}"),
            }
            : new[]
            {
                ("identity",  "identity",  "/barkfluff.identity.IdentityApi/{**catchall}"),
                ("users",     "users",     "/barkfluff.users.UsersApi/{**catchall}"),
                ("messages",  "messages",  "/barkfluff.messages.MessagesApi/{**catchall}"),
                ("files",     "files",     "/barkfluff.files.FilesApi/{**catchall}"),
                ("updates",   "updates",   "/barkfluff.updates.UpdatesApi/{**catchall}"),
                ("onliner",   "onliner",   "/barkfluff.onliner.OnlinerApi/{**catchall}"),
                ("fast-auth", "fast-auth", "/barkfluff.fast.auth.FastAuthApi/{**catchall}"),
                ("calls",     "calls",     "/barkfluff.calls.CallsApi/{**catchall}"),
                // Beacon — метаданные ноды (имя, цвета, livekit_url) после подключения.
                ("beacon",    "beacon",    "/barkfluff.beacon.BeaconApi/{**catchall}"),
                // Каталог нод доступен и с ноды: переключение сервера работает и там.
                ("navigator", "navigator", "/barkfluff.navigator.NavigatorApi/{**catchall}"),
            };

        var routes = new List<RouteConfig>();
        // Content-Length из оригинального grpcwebtext запроса (base64-размер) не соответствует
        // размеру декодированного бинарного тела — убираем, чтобы не было HTTP/2 protocol error на бэкенде.
        var grpcTransforms = new[]
        {
            new Dictionary<string, string> { { "RequestHeaderRemove", "Content-Length" } }
        };

        foreach (var (name, cluster, path) in grpcRoutes)
        {
            routes.Add(new RouteConfig
            {
                RouteId = $"grpc-{name}",
                ClusterId = cluster,
                Match = new RouteMatch { Path = path },
                Transforms = grpcTransforms
            });
        }

        // Liveness checks use the same Web gateway as gRPC-Web. Backend services
        // expose an anonymous GET /ping, but their listeners are not public HTTP
        // endpoints from the browser's point of view.
        if (!isShellMode)
        {
            var pingRoutes = new[]
            {
                (name: "identity", cluster: "identity"),
                (name: "users", cluster: "users"),
                (name: "messages", cluster: "messages"),
                (name: "files", cluster: "files"),
                (name: "updates", cluster: "updates"),
                (name: "onliner", cluster: "onliner"),
                (name: "fast-auth", cluster: "fast-auth"),
                (name: "calls", cluster: "calls"),
                (name: "beacon", cluster: "beacon"),
                (name: "navigator", cluster: "navigator-health")
            };

            foreach (var (name, cluster) in pingRoutes)
            {
                routes.Add(new RouteConfig
                {
                    RouteId = $"ping-{name}",
                    ClusterId = cluster,
                    Match = new RouteMatch
                    {
                        Path = $"/ping/{name}",
                        Methods = new[] { "GET" }
                    },
                    Transforms = new[]
                    {
                        new Dictionary<string, string> { { "PathSet", "/ping" } }
                    }
                });
            }
        }

        // Шелл не проксирует файлы: аплоад идёт напрямую в ноду.
        if (isShellMode)
            return routes;

        // HTTP upload — client-streaming недоступен в gRPC-Web, поэтому используем прямой HTTP POST.
        routes.Add(new RouteConfig
        {
            RouteId = "files-http-upload-status",
            ClusterId = "files-http",
            Match = new RouteMatch
            {
                Path = "/api/files/upload/{uploadId}/status",
                Methods = new[] { "GET" }
            },
            Transforms = new[]
            {
                new Dictionary<string, string> { { "PathPattern", "/upload/{uploadId}/status" } }
            }
        });

        routes.Add(new RouteConfig
        {
            RouteId = "files-http-upload",
            ClusterId = "files-http",
            Match = new RouteMatch
            {
                Path = "/api/files/upload/{uploadId}",
                Methods = new[] { "POST" }
            },
            Transforms = new[]
            {
                new Dictionary<string, string> { { "PathPattern", "/upload/{uploadId}" } }
            }
        });

        return routes;
    }

    internal static IReadOnlyList<ClusterConfig> BuildClusters(IConfiguration config, bool isShellMode, bool isProxyMode)
    {
        // Proxy-режим: единственный кластер на публичный Web-шлюз ноды (за Cloudflare).
        // HTTP/1.1 — входящий grpc-web-text и есть HTTP/1.1, конвертацию в HTTP/2 gRPC
        // делает удалённый шлюз; ActivityTimeout 24ч — долгоживущие server-streaming
        // подписки (updates/onliner/fast-auth/calls) молчат часами.
        if (isProxyMode)
        {
            var proxyTarget = config["Web:Proxy:Target"]!;
            return new List<ClusterConfig>
            {
                new ClusterConfig
                {
                    ClusterId = "remote",
                    HttpRequest = new Yarp.ReverseProxy.Forwarder.ForwarderRequestConfig
                    {
                        Version = new Version(1, 1),
                        VersionPolicy = System.Net.Http.HttpVersionPolicy.RequestVersionOrLower,
                        ActivityTimeout = TimeSpan.FromHours(24)
                    },
                    Destinations = new Dictionary<string, DestinationConfig>
                    {
                        ["remote-1"] = new DestinationConfig { Address = proxyTarget }
                    }
                }
            };
        }

        // Публичный каталог нод — единственный внешний адрес, который знает и шелл, и нода.
        var navigatorCluster = ("navigator", "NavigatorService:Host", "https://navigator.barkfluff.com:443");

        // HTTP/2 (h2c) cluster для gRPC-вызовов — сервисы слушают gRPC на основном порту.
        (string clusterId, string configKey, string defaultHost)[] grpcClusters = isShellMode
            ? new[] { navigatorCluster }
            : new[]
        {
            ("identity",  "IdentityService:Host",  "http://identity:7000"),
            ("users",     "UsersService:Host",     "http://users:7001"),
            ("messages",  "MessagesService:Host",  "http://messages:7007"),
            ("files",     "FilesService:Host",     "http://files:7005"),
            ("updates",   "UpdatesService:Host",   "http://updates:7015"),
            ("onliner",   "OnlinerService:Host",   "http://onliner:7009"),
            ("fast-auth", "FastAuthService:Host",  "http://fast-auth:7008"),
            ("calls",     "CallsService:Host",     "http://calls:7025"),
            ("beacon",    "BeaconService:Host",    "http://beacon:7002"),
            navigatorCluster,
        };

        // Сервисы с server-streaming RPC: YARP не должен убивать долгоживущие соединения.
        // calls — долгий SubscribeCallEvents (доставка входящих звонков, device-scope).
        var streamingServices = new HashSet<string>(StringComparer.OrdinalIgnoreCase) { "updates", "onliner", "fast-auth", "calls", "messages" };

        var clusters = new List<ClusterConfig>();
        foreach (var (clusterId, configKey, defaultHost) in grpcClusters)
        {
            var host = config[configKey] ?? defaultHost;
            var isStreaming = streamingServices.Contains(clusterId);
            clusters.Add(new ClusterConfig
            {
                ClusterId = clusterId,
                HttpRequest = new Yarp.ReverseProxy.Forwarder.ForwarderRequestConfig
                {
                    Version = new Version(2, 0),
                    VersionPolicy = System.Net.Http.HttpVersionPolicy.RequestVersionExact,
                    // Для server-streaming: увеличиваем таймаут активности до 24 часов,
                    // иначе YARP убивает соединение через ~100с (дефолт).
                    ActivityTimeout = isStreaming
                        ? TimeSpan.FromHours(24)
                        : TimeSpan.FromSeconds(100)
                },
                Destinations = new Dictionary<string, DestinationConfig>
                {
                    [$"{clusterId}-1"] = new DestinationConfig { Address = host }
                }
            });
        }

        if (!isShellMode)
        {
            // Navigator is deliberately configured with its public TLS endpoint
            // for gRPC discovery. Its liveness request must use the internal
            // HTTP/2 listener because the public nginx route is gRPC-only.
            var navigatorHealthHost = config["NavigatorService:HealthHost"] ?? "http://navigator:7010";
            clusters.Add(new ClusterConfig
            {
                ClusterId = "navigator-health",
                HttpRequest = new Yarp.ReverseProxy.Forwarder.ForwarderRequestConfig
                {
                    Version = new Version(2, 0),
                    VersionPolicy = System.Net.Http.HttpVersionPolicy.RequestVersionExact,
                    ActivityTimeout = TimeSpan.FromSeconds(10)
                },
                Destinations = new Dictionary<string, DestinationConfig>
                {
                    ["navigator-health-1"] = new DestinationConfig { Address = navigatorHealthHost }
                }
            });
        }

        if (isShellMode)
            return clusters;

        // Отдельный cluster для файлового upload (обычный REST POST).
        // HTTP/1.1-порт Files-сервиса (порт для REST-контроллера загрузки файлов).
        // FilesService:Host — gRPC-порт (HTTP/2 only), не подходит для multipart upload.
        // FilesService:HttpHost — явно заданный HTTP/1-порт (7006 по умолчанию).
        var filesHttpHost = config["FilesService:HttpHost"] ?? "http://files:7006";
        clusters.Add(new ClusterConfig
        {
            ClusterId = "files-http",
            HttpRequest = new Yarp.ReverseProxy.Forwarder.ForwarderRequestConfig
            {
                Version = new Version(1, 1),
                VersionPolicy = System.Net.Http.HttpVersionPolicy.RequestVersionOrLower
            },
            Destinations = new Dictionary<string, DestinationConfig>
            {
                ["files-http-1"] = new DestinationConfig { Address = filesHttpHost }
            }
        });

        return clusters;
    }

}
