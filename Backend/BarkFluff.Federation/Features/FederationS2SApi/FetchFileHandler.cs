using BarkFluff.Federation.Services;
using BarkFluff.GrpcServer.Metrics;
using BarkFluff.Proto.Files;
using BarkFluff.Proto.Federation;
using BarkFluff.Proto.Messages;
using BarkFluff.Shared.Exceptions.Federation;

using Grpc.Core;

namespace BarkFluff.Federation.Features.FederationS2SApi;

public sealed class FetchFileHandler(
    FederationSwitch federationSwitch,
    OriginBlocklist originBlocklist,
    IFetchFileRateLimiter fetchFileRateLimiter,
    FilesServerApi.FilesServerApiClient filesClient,
    MessagesServerApi.MessagesServerApiClient messagesClient,
    MetricsCollector metrics)
{
    private readonly FederationSwitch _federationSwitch = federationSwitch;
    private readonly IFetchFileRateLimiter _fetchFileRateLimiter = fetchFileRateLimiter;
    private readonly FilesServerApi.FilesServerApiClient _filesClient = filesClient;
    private readonly MessagesServerApi.MessagesServerApiClient _messagesClient = messagesClient;
    private readonly MetricsCollector _metrics = metrics;

    // Origin-сторона скачивания файла (этап 3.2). XFed уже проверил подпись запроса.
    // Порядок проверок — от дешёвых к дорогим: блоклист и rate limit отсекают флуд до того,
    // как он оплачивается нашими Messages и S3.
    public async Task FetchFile(
        FetchFileRequest request,
        IServerStreamWriter<FetchFileChunk> responseStream,
        ServerCallContext context)
    {
        if (!_federationSwitch.IsActive)
        {
            throw new FederationNotConfiguredException();
        }

        var origin = context.UserState.TryGetValue("xfed-origin", out var originObj) ? originObj as string : null;
        if (string.IsNullOrEmpty(origin))
        {
            throw new RpcException(new Status(StatusCode.PermissionDenied, "origin не определён"));
        }

        if (await originBlocklist.IsBlockedAsync(origin, context.CancellationToken))
        {
            _metrics.Increment("fetchfile_requests.denied");
            throw new RpcException(new Status(StatusCode.PermissionDenied, "нода заблокирована"));
        }

        if (!await _fetchFileRateLimiter.TryConsumeAsync(origin))
        {
            // Каждый запрос — чтение из S3 и исходящий трафик: флуд здесь дороже всего (№20/21).
            _metrics.Increment("fetchfile_requests.rate_limited");
            throw new RpcException(new Status(StatusCode.ResourceExhausted, "лимит запросов файлов исчерпан"));
        }

        // Авторизация на уровне НОДЫ (этап 3.2/3.4): знание file_id прав не даёт.
        // Проверяем ДО начала стрима — отказ должен быть статусом, а не оборванным потоком.
        if (!await IsFileAllowedAsync(request.FileId, origin, context.CancellationToken))
        {
            _metrics.Increment("fetchfile_requests.denied");
            throw new RpcException(new Status(StatusCode.PermissionDenied, "файл недоступен"));
        }

        using var call = _filesClient.FetchFileStream(
            new FetchFileStreamRequest
            {
                FileId = request.FileId,
                RangeFrom = request.RangeFrom,
                RangeTo = request.RangeTo,
            },
            cancellationToken: context.CancellationToken);

        long bytesOut = 0;

        await foreach (var chunk in call.ResponseStream.ReadAllAsync(context.CancellationToken))
        {
            await responseStream.WriteAsync(new FetchFileChunk
            {
                Data = chunk.Data,
                TotalSize = chunk.TotalSize,
                ContentType = chunk.ContentType,
            }, context.CancellationToken);

            bytesOut += chunk.Data.Length;
        }

        _metrics.Increment("fetchfile_requests.ok");
        _metrics.Add("fetchfile_bytes_out", bytesOut);
    }

    /// <summary>
    /// Две разные ветки доступа к файлу: у аватара она по приватности владельца (этап 3.4),
    /// у вложения — по общему федеративному чату (этап 3.2). Аватар вообще не является
    /// вложением сообщения, поэтому chat-проверка к нему неприменима.
    /// </summary>
    private async Task<bool> IsFileAllowedAsync(string fileId, string origin, CancellationToken ct)
    {
        // Один вызов на старт стрима — кеш намеренно не вводим: приватность должна
        // действовать немедленно, а не через TTL.
        try
        {
            var fileData = await _filesClient.GetFileDataAsync(
                new GetFileDataRequest { FileId = fileId }, cancellationToken: ct);

            if (fileData.FileInfo?.Type == UploadFileType.UserAvatar)
            {
                var avatarAccess = await _filesClient.CheckFedAvatarAccessAsync(
                    new CheckFedAvatarAccessRequest { FileId = fileId }, cancellationToken: ct);

                return avatarAccess.Allowed;
            }
        }
        catch (RpcException)
        {
            // Файла нет либо Files недоступен — дальше решает обычная ветка (она откажет).
        }

        var access = await _messagesClient.CheckFileFederationAccessAsync(
            new CheckFileFederationAccessRequest { FileId = fileId, RequestingServer = origin },
            cancellationToken: ct);

        return access.Allowed;
    }
}
