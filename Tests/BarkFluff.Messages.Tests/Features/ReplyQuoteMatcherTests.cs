using BarkFluff.Messages.Domain;
using BarkFluff.Messages.Features.Shared;
using BarkFluff.Shared.Exceptions.Messages;
using Grpc.Core;

namespace BarkFluff.Messages.Tests.Features;

public class ReplyQuoteMatcherTests
{
    [Theory]
    [InlineData("ab ab ab", "ab", 3, 3)]
    [InlineData("ab ab ab", "ab", 100, 6)]
    [InlineData("ab ab ab", "ab", 5, 6)]
    [InlineData("ab ab ab", "ab", 4, 3)]
    [InlineData("aaaa", "aa", 1, 1)] // Перекрывающиеся совпадения.
    [InlineData("x **ab** y", "**ab**", 0, 2)]
    [InlineData("ab ab", "ab", int.MinValue, 0)]
    [InlineData("ab ab", "ab", int.MaxValue, 3)]
    public void Match_ReturnsNearestOccurrence(string source, string text, int offset, int expected) =>
        ReplyQuoteMatcher.Match(source, new ReplyQuote(text, offset)).Should().Be(new ReplyQuote(text, expected));

    [Theory]
    [InlineData("original", "forged")]
    [InlineData("original", "Original")]
    [InlineData("e\u0301", "\u00e9")] // Канонически равный текст — не тот же отрезок.
    [InlineData(null, "original")]
    [InlineData("", "original")]
    public void Match_ReturnsNullForTextAbsentInOriginal(string? source, string text) =>
        ReplyQuoteMatcher.Match(source, new ReplyQuote(text, 0)).Should().BeNull();

    [Fact]
    public void IsValid_ChecksLengthAndSurrogates()
    {
        Valid(new string('a', 1024)).Should().BeTrue();
        Valid(new string('a', 1025)).Should().BeFalse();
        Valid(string.Concat(Enumerable.Repeat("\U0001F600", 512))).Should().BeTrue();
        Valid(string.Empty).Should().BeFalse();
        Valid("a\0b").Should().BeFalse();
        Valid("\U0001F600"[..1]).Should().BeFalse();
        Valid("\U0001F600"[1..]).Should().BeFalse();
        Valid("a" + "\U0001F600"[..1] + "b").Should().BeFalse();

        static bool Valid(string text) => ReplyQuoteMatcher.IsValid(new ReplyQuote(text, 0));
    }

    [Fact]
    public void EnsureValid_RequiresReplyAndReportsPermanentError()
    {
        var withoutReply = () => ReplyQuoteMatcher.EnsureValid(new ReplyQuote("text", 0), null);
        withoutReply.Should().Throw<ReplyQuoteNotValidException>().Which.StatusCode.Should().Be(StatusCode.InvalidArgument);
        var empty = () => ReplyQuoteMatcher.EnsureValid(new ReplyQuote("", 0), 1);
        empty.Should().Throw<ReplyQuoteNotValidException>();
        ReplyQuoteMatcher.EnsureValid(new ReplyQuote("text", 0), 1);
        ReplyQuoteMatcher.EnsureValid(null, null);
    }
}
