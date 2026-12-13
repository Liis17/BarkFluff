namespace BarkFluff.Shared.Exceptions.Messages;

public class ChatPinLimitExceededException : BaseGrpcException
{
    public override string ErrorCode => "3C6ED80C-CB4A-4C00-98E6-F787DB08A8E7";

    public override string ErrorMessage => "Закреплено максимальное количество чатов";
}
