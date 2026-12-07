using System.Text.RegularExpressions;

using BarkFluff.Shared.Exceptions.Users;

namespace BarkFluff.Users.Features.ChatFolders;

/// <summary>
/// Ключ векторной иконки папки: имя файла из общего пака Icons/ без расширения.
/// Пустое значение после обрезки пробелов означает «иконка не задана».
/// </summary>
public static class ChatFolderIconKey
{
    private static readonly Regex KeyPattern = new(@"\A[a-z0-9-]{1,64}\z", RegexOptions.CultureInvariant);

    public static string? Normalize(string? raw)
    {
        var key = raw?.Trim();
        if (string.IsNullOrEmpty(key))
            return null;

        if (!KeyPattern.IsMatch(key))
            throw new ChatFolderInvalidIconException();

        return key;
    }
}
