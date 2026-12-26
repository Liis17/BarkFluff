using BarkFluff.Messages.Features.SessionActivity;
using Microsoft.Extensions.DependencyInjection;
using StackExchange.Redis;

namespace BarkFluff.Messages.Tests.Features;

public class SessionActivityTests
{
    [Fact]
    public async Task SameDeviceIsExcludedAndRedisFailureDoesNotSuppressNotifications()
    {
        var helper = new TestHelper();
        var phone = helper.CreateUserContext(7, "phone");
        var database = new Mock<IDatabase>();
        var recorded = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        database.Setup(db => db.ScriptEvaluateAsync(It.IsAny<string>(),
                It.Is<RedisKey[]>(keys => keys.Single() == "Messages_activity:7"),
                It.Is<RedisValue[]>(args => args[1] == "phone"), CommandFlags.None))
            .Callback(() => recorded.TrySetResult()).ReturnsAsync((RedisResult)null!);
        database.SetupSequence(db => db.SortedSetRangeByScoreAsync("Messages_activity:7", It.IsAny<double>(),
                double.PositiveInfinity, Exclude.Start, Order.Ascending, 0, 2, CommandFlags.None))
            .ReturnsAsync(["phone"])
            .ReturnsAsync(["phone", "desktop"])
            .ThrowsAsync(new TimeoutException());
        var redis = new Mock<IConnectionMultiplexer>();
        redis.Setup(c => c.GetDatabase(-1, null)).Returns(database.Object);
        using var services = new ServiceCollection().AddSingleton(redis.Object).BuildServiceProvider();
        using var activity = new RedisSessionActivity(services, TestHelper.CreateLogger<RedisSessionActivity>());
        await activity.StartAsync(default);
        try
        {
            activity.Record(helper.CreateUserContext(7));
            activity.Record(phone);
            await recorded.Task.WaitAsync(TimeSpan.FromSeconds(5));
            (await activity.HasOtherSessionAsync(phone, default)).Should().BeFalse();
            (await activity.HasOtherSessionAsync(phone, default)).Should().BeTrue();
            (await activity.HasOtherSessionAsync(phone, default)).Should().BeFalse();
            (await activity.HasOtherSessionAsync(helper.CreateUserContext(7), default)).Should().BeFalse();
            database.Verify(db => db.ScriptEvaluateAsync(It.IsAny<string>(), It.IsAny<RedisKey[]>(),
                It.IsAny<RedisValue[]>(), CommandFlags.None), Times.Once);
        }
        finally
        {
            await activity.StopAsync(default);
        }
    }
}
