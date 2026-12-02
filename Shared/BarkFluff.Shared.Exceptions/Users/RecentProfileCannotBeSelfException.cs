using Grpc.Core;

namespace BarkFluff.Shared.Exceptions.Users;

public class RecentProfileCannotBeSelfException : BaseGrpcException
{
    public override string ErrorCode => "9D252AC1-37C0-4FC5-9A1A-64D506239C12";

    public override string ErrorMessage => "Нельзя добавить себя в недавние профили";

    public override StatusCode StatusCode => StatusCode.InvalidArgument;
}
