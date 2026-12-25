using BarkFluff.Files.Helpers;

using MediatR;

namespace BarkFluff.Files.Features.DownloadFile;

public class DownloadFileCommand : IRequest<DownloadFileResult>
{
    public Guid FileId { get; set; }

    /// <summary>Значение заголовка <c>Range</c>; null — файл целиком.</summary>
    public string? RangeHeader { get; set; }
}

public class DownloadFileResult
{
    public Stream FileStream { get; set; }
    public string FileName { get; set; }
    public string ContentType { get; set; }

    /// <summary>false у превью и картинок бейджей: они отдаются только целиком.</summary>
    public bool SupportsRange { get; set; }

    /// <summary>Выданный диапазон; null — в <see cref="FileStream"/> весь файл.</summary>
    public ByteRangeHeader.Result? Range { get; set; }

    /// <summary>Полный размер файла; заполнен только вместе с <see cref="Range"/>.</summary>
    public long TotalSize { get; set; }
}
