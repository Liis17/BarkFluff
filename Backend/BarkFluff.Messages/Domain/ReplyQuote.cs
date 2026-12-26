namespace BarkFluff.Messages.Domain;

/// <summary>Отрезок исходного (markdown) текста оригинала; Offset — в единицах UTF-16.</summary>
public sealed record ReplyQuote(string Text, int Offset)
{
    public const int MaxLength = 1024;
}
