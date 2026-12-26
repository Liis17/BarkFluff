using BarkFluff.Messages.Domain;

using Microsoft.EntityFrameworkCore;

namespace BarkFluff.Messages.Persistence.Services;

public class ChatDraftsStorage
{
    private readonly MessagesContext _context;

    public ChatDraftsStorage(MessagesContext context)
    {
        _context = context;
    }

    public async Task<ChatDraft?> GetAsync(Guid chatId, long userId, CancellationToken cancellationToken = default)
    {
        var draft = await _context.ChatDrafts
            .AsNoTracking()
            .SingleOrDefaultAsync(x => x.ChatId == chatId && x.UserId == userId, cancellationToken);

        // Черновик хранит цитату снапшотом — не показываем её, если оригинал уже удалён.
        if (draft?.ReplyQuoteText is not null &&
            !await _context.Messages.AnyAsync(
                x => x.Id == draft.ReplyToMessageId && x.ChatId == chatId && !x.IsDeleted, cancellationToken))
        {
            draft.ReplyQuoteText = null;
            draft.ReplyQuoteOffset = null;
        }

        return draft;
    }

    public Task<List<Guid>> GetDraftChatIdsAsync(
        long userId,
        IReadOnlyCollection<Guid> chatIds,
        CancellationToken cancellationToken = default)
    {
        if (chatIds.Count == 0)
        {
            return Task.FromResult(new List<Guid>());
        }

        return _context.ChatDrafts
            .Where(x => x.UserId == userId && chatIds.Contains(x.ChatId))
            .Select(x => x.ChatId)
            .ToListAsync(cancellationToken);
    }

    public async Task<ChatDraft> UpsertAsync(
        Guid chatId,
        long userId,
        string text,
        long? replyToMessageId,
        ReplyQuote? replyQuote = null,
        CancellationToken cancellationToken = default)
    {
        var draft = await _context.ChatDrafts
            .SingleOrDefaultAsync(x => x.ChatId == chatId && x.UserId == userId, cancellationToken);

        if (draft is null)
        {
            draft = new ChatDraft { ChatId = chatId, UserId = userId };
            await _context.ChatDrafts.AddAsync(draft, cancellationToken);
        }

        draft.Text = text;
        draft.ReplyToMessageId = replyToMessageId;
        draft.ReplyQuoteText = replyQuote?.Text;
        draft.ReplyQuoteOffset = replyQuote?.Offset;
        draft.UpdatedAt = DateTime.UtcNow;
        draft.Revision = Guid.NewGuid();

        await _context.SaveChangesAsync(cancellationToken);
        return draft;
    }

    public async Task<bool> DeleteIfRevisionMatchesAsync(
        Guid chatId,
        long userId,
        Guid revision,
        CancellationToken cancellationToken = default)
    {
        var draft = await _context.ChatDrafts
            .SingleOrDefaultAsync(
                x => x.ChatId == chatId && x.UserId == userId && x.Revision == revision,
                cancellationToken);

        if (draft is null)
        {
            return false;
        }

        _context.ChatDrafts.Remove(draft);
        await _context.SaveChangesAsync(cancellationToken);
        return true;
    }
}
