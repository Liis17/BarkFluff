using BarkFluff.Files.Domain;
using BarkFluff.Files.Exceptions;
using BarkFluff.Files.Extensions;
using BarkFluff.Files.Helpers;
using BarkFluff.Files.Infrastructure;
using BarkFluff.Files.Persistence;
using FileNotFoundException = BarkFluff.Shared.Exceptions.Files.FileNotFoundException;

using MediatR;

namespace BarkFluff.Files.Features.DownloadFile;

public class DownloadFileCommandHandler : IRequestHandler<DownloadFileCommand, DownloadFileResult>
{
    private readonly UploadedFilesStorage _filesStorage;
    private readonly IS3Uploader _s3Uploader;
    private readonly IS3BucketRegistry _bucketRegistry;
    private readonly TempFilesStorage _tempFilesStorage;
    private readonly BadgeImagesStorage _badgeImagesStorage;
    private readonly ILogger<DownloadFileCommandHandler> _logger;

    public DownloadFileCommandHandler(UploadedFilesStorage filesStorage, IS3Uploader s3Uploader,
        IS3BucketRegistry bucketRegistry, TempFilesStorage tempFilesStorage,
        BadgeImagesStorage badgeImagesStorage,
        ILogger<DownloadFileCommandHandler> logger)
    {
        _filesStorage = filesStorage;
        _s3Uploader = s3Uploader;
        _bucketRegistry = bucketRegistry;
        _tempFilesStorage = tempFilesStorage;
        _badgeImagesStorage = badgeImagesStorage;
        _logger = logger;
    }

    public async Task<DownloadFileResult> Handle(DownloadFileCommand request, CancellationToken cancellationToken)
    {
        _logger.LogInformation("Запрос на скачивание файла {FileId}", request.FileId);

        var file = await _filesStorage.GetFile(request.FileId);

        // Незя получать файлы по их оригинальным ID кроме аватарок, картинок чата и постеров профиля
        if (file is { Type: not (UploadFileType.UserAvatar or UploadFileType.ChatPicture or UploadFileType.UserProfilePoster) })
        {
            _logger.LogWarning(
                "Попытка доступа к файлу {FileId} с недопустимым типом {FileType}",
                request.FileId,
                file.Type
            );
            throw new FileNotFoundException();
        }

        // Это временная ссылка
        if (file is null)
        {
            _logger.LogDebug("Поиск временной ссылки для {FileId}", request.FileId);
            var tempFile = await _tempFilesStorage.GetTempFile(request.FileId);

            if (tempFile != null)
            {
                _logger.LogDebug(
                    "Найдена временная ссылка {TempFileId} -> оригинальный файл {OriginalFileId}",
                    request.FileId,
                    tempFile.OriginalFileId
                );
                file = await _filesStorage.GetFile(tempFile.OriginalFileId);
            }
        }

        // Картинка бейджа (постоянная ссылка из отдельной таблицы)
        if (file is null)
        {
            _logger.LogDebug("Поиск картинки бейджа для {FileId}", request.FileId);
            var badgeImage = await _badgeImagesStorage.GetByIdAsync(request.FileId);

            if (badgeImage != null)
            {
                if (string.IsNullOrEmpty(badgeImage.Etag))
                {
                    _logger.LogWarning("Картинка бейджа {FileId} ещё не была загружена", request.FileId);
                    throw new FileNotUploadedException("Файл ещё не был загружен");
                }

                var badgeBucketName = _bucketRegistry.GetBadgeImageBucketName();
                var badgeExtension = Path.GetExtension(badgeImage.Filename).ToLowerInvariant();

                _logger.LogDebug("Скачивание картинки бейджа {FileId} из бакета {BucketName}", request.FileId, badgeBucketName);

                var badgeStream = await _s3Uploader.DownloadAsync(badgeBucketName, $"{badgeImage.Id}");

                _logger.LogInformation("Картинка бейджа {FileId} ({FileName}) успешно скачана", badgeImage.Id, badgeImage.Filename);

                return new DownloadFileResult
                {
                    FileStream = badgeStream,
                    FileName = $"{badgeImage.Id}{badgeExtension}",
                    ContentType = "image/png"
                };
            }
        }

        var isPreview = false;

        // Это ссылка на превью
        if (file is null)
        {
            _logger.LogDebug("Поиск превью для {FileId}", request.FileId);
            file = await _filesStorage.GetFileByPreviewId(request.FileId);

            if (file != null)
            {
                _logger.LogDebug("Найдено превью для файла {OriginalFileId}", file.Id);
                file.Id = file.PreviewId!.Value;
                isPreview = true;
            }
        }

        // Если все ещё не нашли
        if (file is null)
        {
            _logger.LogWarning("Файл {FileId} не найден", request.FileId);
            throw new FileNotFoundException();
        }

        if (string.IsNullOrEmpty(file.Etag))
        {
            _logger.LogWarning("Файл {FileId} ещё не был загружен", file.Id);
            throw new FileNotUploadedException("Файл ещё не был загружен");
        }

        // Определяем тип контента по расширению файла
        var contentType = file.Filename.GetContentType();

        // Получаем имя бакета в зависимости от типа файла
        var bucketName = _bucketRegistry.GetBucketName(file.Type);

        _logger.LogDebug(
            "Скачивание файла {FileId} из S3. Bucket: {BucketName}, Размер: {FileSize} байт",
            file.Id,
            bucketName,
            file.Size
        );

        // У превью file.Size — размер оригинала, диапазон по нему считать нельзя.
        var rangeStatus = ByteRangeHeader.TryParse(isPreview ? null : request.RangeHeader, file.Size, out var range);

        if (rangeStatus == ByteRangeHeader.Status.Unsatisfiable)
        {
            throw new RangeNotSatisfiableException(file.Size);
        }

        if (rangeStatus == ByteRangeHeader.Status.Satisfiable)
        {
            var part = await _s3Uploader.DownloadRangeAsync(bucketName, $"{file.Id}", range.From, range.To);

            _logger.LogInformation(
                "Диапазон {From}-{To} файла {FileId} ({FileName}) успешно открыт. Полный размер: {TotalSize} байт",
                range.From,
                range.To,
                file.Id,
                file.Filename,
                part.TotalSize
            );

            return new DownloadFileResult
            {
                FileStream = part.Content,
                FileName = file.Filename,
                ContentType = contentType,
                SupportsRange = true,
                Range = range,
                TotalSize = part.TotalSize
            };
        }

        // Скачиваем файл из S3
        var fileStream = await _s3Uploader.DownloadAsync(
            bucketName, // Имя бакета на основе типа файла
            $"{file.Id}" // Используем ID файла как ключ
        );

        _logger.LogInformation(
            "Файл {FileId} ({FileName}) успешно скачан. Тип: {FileType}, Размер: {FileSize} байт",
            file.Id,
            file.Filename,
            file.Type,
            file.Size
        );

        return new DownloadFileResult
        {
            FileStream = fileStream,
            FileName = file.Filename,
            ContentType = contentType,
            SupportsRange = !isPreview
        };
    }
}
