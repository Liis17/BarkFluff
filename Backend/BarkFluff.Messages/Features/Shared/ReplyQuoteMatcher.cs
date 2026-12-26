using BarkFluff.Messages.Domain;
using BarkFluff.Shared.Exceptions.Messages;

namespace BarkFluff.Messages.Features.Shared;

/// <summary>
/// Проверка цитаты в ответе: общая для отправки, черновика и федеративного импорта.
/// </summary>
public static class ReplyQuoteMatcher
{
    /// <summary>Бросает <see cref="ReplyQuoteNotValidException"/>, если клиент прислал некорректную цитату.</summary>
    public static void EnsureValid(ReplyQuote? quote, long? replyToMessageId)
    {
        if (quote is not null && (replyToMessageId is null || !IsValid(quote)))
            throw new ReplyQuoteNotValidException();
    }

    public static bool IsValid(ReplyQuote quote)
    {
        var text = quote.Text;
        // PostgreSQL не хранит U+0000, а одиночный суррогат не кодируется в UTF-8.
        if (text.Length is 0 or > ReplyQuote.MaxLength || text.Contains('\0'))
            return false;

        for (var i = 0; i < text.Length; i++)
        {
            if (!char.IsSurrogate(text[i]))
                continue;
            if (i + 1 == text.Length || !char.IsSurrogatePair(text[i], text[i + 1]))
                return false;
            i++;
        }

        return true;
    }

    /// <summary>
    /// Совпадение с исходным текстом оригинала, ближайшее к присланной позиции, либо null.
    /// Текст цитаты берётся из запроса, только если он действительно есть в оригинале.
    /// </summary>
    public static ReplyQuote? Match(string? source, ReplyQuote quote)
    {
        if (string.IsNullOrEmpty(source))
            return null;

        var nearest = -1;
        for (var index = source.IndexOf(quote.Text, StringComparison.Ordinal);
             index >= 0;
             index = source.IndexOf(quote.Text, index + 1, StringComparison.Ordinal))
        {
            if (nearest < 0 || Distance(index) < Distance(nearest))
                nearest = index;
            if (index >= quote.Offset)
                break;
        }

        return nearest < 0 ? null : quote with { Offset = nearest };

        long Distance(int index) => Math.Abs((long)index - quote.Offset);
    }
}
