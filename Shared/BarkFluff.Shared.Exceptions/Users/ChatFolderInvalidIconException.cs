namespace BarkFluff.Shared.Exceptions.Users;

public class ChatFolderInvalidIconException : BaseGrpcException
{
    public override string ErrorCode => "575CD022-2F4D-4B68-B860-91EA28876DBA";

    public override string ErrorMessage => "Некорректный ключ иконки папки: допускаются строчные латинские буквы, цифры и дефис, не более 64 символов";
}
