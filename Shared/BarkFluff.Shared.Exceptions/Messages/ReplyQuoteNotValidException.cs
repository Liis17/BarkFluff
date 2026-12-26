using Grpc.Core;

namespace BarkFluff.Shared.Exceptions.Messages;

/// <summary>
/// Цитата прислана без reply_to_message_id, пуста, длиннее лимита или разрывает суррогатную пару.
/// Это ошибка вызывающего, повтор запроса её не исправит — отсюда InvalidArgument.
/// </summary>
public class ReplyQuoteNotValidException : BaseGrpcException
{
    public override string ErrorCode => "5B7E1C94-3A2D-4F68-8C01-D9E4A6F27B35";

    public override string ErrorMessage => "Некорректная цитата в ответе на сообщение";

    public override StatusCode StatusCode => StatusCode.InvalidArgument;
}
