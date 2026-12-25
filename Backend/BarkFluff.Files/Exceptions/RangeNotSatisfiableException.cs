namespace BarkFluff.Files.Exceptions;

public class RangeNotSatisfiableException : Exception
{
    public long TotalSize { get; }

    public RangeNotSatisfiableException(long totalSize) : base("Запрошенный диапазон вне файла")
    {
        TotalSize = totalSize;
    }
}
