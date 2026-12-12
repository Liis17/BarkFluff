namespace BarkFluff.Shared.Exceptions.Users;

public class UserPrivacyRestrictedException : BaseGrpcException
{
    public override string ErrorCode => "1EEF29E4-CEF2-4106-8A68-F1E684617A56";

    public override string ErrorMessage => "Пользователь ограничил это действие настройками приватности";
}
