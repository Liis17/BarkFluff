using BarkFluff.Proto.Messages;

using MediatR;

namespace BarkFluff.Messages.Features.SearchChats;

public sealed class SearchChatsQuery : IRequest<SearchChatsResponse>
{
    public required string Query { get; init; }
    public int PageSize { get; init; }
    public string Cursor { get; init; } = string.Empty;
    public bool IncludeSavedMessages { get; init; }
}
