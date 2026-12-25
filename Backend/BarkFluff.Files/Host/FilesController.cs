using BarkFluff.Files.Exceptions;
using BarkFluff.Files.Features.DownloadFile;
using BarkFluff.Files.Persistence;
using BarkFluff.Proto.Users;
using BarkFluff.GrpcServer.Metrics;
using FileNotFoundException = BarkFluff.Shared.Exceptions.Files.FileNotFoundException;

using MediatR;

using Microsoft.AspNetCore.Mvc;

namespace BarkFluff.Files.Host;

public class FilesController : Controller
{
    private readonly IMediator _mediator;
    private readonly TempFilesStorage _tempFilesStorage;
    private readonly FederatedDownloadService _federatedDownload;
    private readonly UsersServerApi.UsersServerApiClient _usersClient;
    private readonly IConfiguration _configuration;
    private readonly MetricsCollector _metrics;
    private readonly ILogger<FilesController> _logger;

    public FilesController(
        IMediator mediator,
        TempFilesStorage tempFilesStorage,
        FederatedDownloadService federatedDownload,
        UsersServerApi.UsersServerApiClient usersClient,
        IConfiguration configuration,
        MetricsCollector metrics,
        ILogger<FilesController> logger)
    {
        _mediator = mediator;
        _tempFilesStorage = tempFilesStorage;
        _federatedDownload = federatedDownload;
        _usersClient = usersClient;
        _configuration = configuration;
        _metrics = metrics;
        _logger = logger;
    }

    /// <summary>
    /// Публичная ссылка на аватар remote-пользователя (этап 3.4). Прямой маршрут уместен
    /// именно для аватаров: локально они тоже публичны по оригинальному Guid.
    /// </summary>
    /// <remarks>
    /// Anti-open-proxy: пара (нода, file_id) обязана фигурировать в кеше remote-профилей,
    /// иначе маршрут проксировал бы произвольный файл с любой известной ноды.
    /// Неудача любой проверки — 404: существование файлов и нод не светим.
    /// </remarks>
    [HttpGet("download/fed/{serverName}/{fileId}")]
    public async Task<IActionResult> DownloadFederatedAvatar(
        [FromRoute] string serverName,
        [FromRoute] Guid fileId)
    {
        // Свои аватары качаются обычным /download — здесь их быть не должно.
        var ownServerName = _configuration["Federation:ServerName"];
        if (!string.IsNullOrEmpty(ownServerName)
            && string.Equals(serverName, ownServerName, StringComparison.OrdinalIgnoreCase))
        {
            return NotFound();
        }

        try
        {
            var reference = await _usersClient.CheckRemoteAvatarRefAsync(new CheckRemoteAvatarRefRequest
            {
                ServerName = serverName,
                FileId = fileId.ToString(),
            });

            if (!reference.Exists)
            {
                _metrics.Increment("fed_avatar_rejected");
                return NotFound();
            }

            await _federatedDownload.WriteAvatarToResponseAsync(
                serverName, fileId, GetFedAvatarMaxBytes(), HttpContext);

            _metrics.Increment("fed_avatars_served");
            return new EmptyResult();
        }
        catch (Exception) when (HttpContext.RequestAborted.IsCancellationRequested)
        {
            return new EmptyResult();
        }
        catch (Exception ex)
        {
            // Недоступный/заблокированный origin здесь неотличим от несуществующей ссылки.
            // Классификация ошибок и placeholder-контракт — этап 3.5.
            _metrics.Increment("fed_avatar_errors");
            _logger.LogDebug(ex, "Не удалось отдать аватар {FileId} с ноды {Server}", fileId, serverName);
            return NotFound();
        }
    }

    private long GetFedAvatarMaxBytes()
    {
        var raw = _configuration["Files:FedAvatarMaxBytes"];
        return long.TryParse(raw, out var parsed) && parsed > 0 ? parsed : 20L * 1024 * 1024;
    }

    [HttpGet("download/{fileId}")]
    public async Task<IActionResult> DownloadFile([FromRoute] Guid fileId)
    {
        try
        {
            // Federated-вложение (этап 3.3): байты живут на чужой ноде и идут к клиенту
            // стримом. Хелпер File() тут не подходит — поток не seekable, а Range нужен
            // (перемотка видео), поэтому пишем в ответ вручную.
            var tempFile = await _tempFilesStorage.GetTempFile(fileId);
            if (tempFile?.OriginServer is { Length: > 0 })
            {
                var transfer = await _federatedDownload.WriteToResponseAsync(tempFile, HttpContext);
                if (transfer.Completed)
                    RecordCompletedDownload(transfer.BytesWritten);
                return new EmptyResult();
            }

            var command = new DownloadFileCommand()
            {
                FileId = fileId,
                // Валидаторы (ETag, Last-Modified) не выдаём, сверить If-Range не с чем — файл целиком.
                RangeHeader = Request.Headers.IfRange.Count > 0 ? null : Request.Headers.Range.ToString()
            };

            var result = await _mediator.Send(command);
            var meteredStream = new CountingReadStream(result.FileStream);
            // Поток S3 держит соединение: освобождаем, даже если до его чтения дело не дойдёт.
            HttpContext.Response.RegisterForDispose(meteredStream);
            HttpContext.Response.OnCompleted(() =>
            {
                if (!HttpContext.RequestAborted.IsCancellationRequested &&
                    HttpContext.Response.StatusCode is >= StatusCodes.Status200OK and < StatusCodes.Status400BadRequest)
                    RecordCompletedDownload(meteredStream.BytesRead);
                return Task.CompletedTask;
            });

            if (result.SupportsRange)
                Response.Headers.AcceptRanges = "bytes";

            if (result.Range is { } range)
            {
                Response.StatusCode = StatusCodes.Status206PartialContent;
                Response.Headers.ContentRange = $"bytes {range.From}-{range.To - 1}/{result.TotalSize}";
                Response.ContentLength = range.Length;
            }

            return File(meteredStream, result.ContentType, result.FileName);
        }
        catch (Exception) when (HttpContext.RequestAborted.IsCancellationRequested)
        {
            // Клиент ушёл (перемотка, закрытый просмотрщик) — это не ошибка, отвечать некому.
            return new EmptyResult();
        }
        catch (RangeNotSatisfiableException ex)
        {
            Response.Headers.ContentRange = $"bytes */{ex.TotalSize}";
            return StatusCode(StatusCodes.Status416RangeNotSatisfiable);
        }
        catch (FileNotFoundException)
        {
            return NotFound("Файл недоступен");
        }
        catch (FileNotUploadedException ex)
        {
            _metrics.Increment("files_download_errors");
            return NotFound(ex.Message);
        }
        catch (Exception ex)
        {
            _metrics.Increment("files_download_errors");
            _logger.LogError(ex, "Ошибка при скачивании файла {FileId}", fileId);
            return NotFound("Файл недоступен");
        }
    }

    private void RecordCompletedDownload(long bytes)
    {
        if (bytes <= 0) return;
        _metrics.Increment("files_downloaded");
        _metrics.Add("download_bytes_total", bytes);
        _metrics.Add("file_traffic_bytes_total", bytes);
    }
}
