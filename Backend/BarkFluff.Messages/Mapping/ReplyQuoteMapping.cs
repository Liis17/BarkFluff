namespace BarkFluff.Messages.Mapping;

using Proto.Shared;

public static class ReplyQuoteMapping
{
    public static ReplyQuote? ToGrpc(string? text, int? offset) =>
        text is null ? null : new ReplyQuote { Text = text, Offset = offset ?? 0 };

    public static Domain.ReplyQuote? ToDomain(this ReplyQuote? quote) =>
        quote is null ? null : new Domain.ReplyQuote(quote.Text, quote.Offset);
}
