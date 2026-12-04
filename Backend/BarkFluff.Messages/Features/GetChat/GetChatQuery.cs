using BarkFluff.Proto.Messages;

using MediatR;

namespace BarkFluff.Messages.Features.GetChat;

public sealed record GetChatQuery(string ChatId) : IRequest<Chat>;
