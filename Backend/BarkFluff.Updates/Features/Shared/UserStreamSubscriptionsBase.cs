namespace BarkFluff.Updates.Features.Shared;

using Grpc.Core;

/// <summary>
/// Базовый менеджер user-scope стримов: ключ — userId, на одного пользователя
/// допустимо несколько активных подписок (несколько устройств, несколько вкладок).
/// При публикации события рассылка идёт всем стримам этого userId.
/// </summary>
public abstract class UserStreamSubscriptionsBase<TEvent>
    where TEvent : class
{
    private readonly StreamSubscriptionsStore<long, TEvent> _subscriptions = new();

    public long ActiveCount => _subscriptions.ActiveCount;

    public Guid RegisterSubscription(long userId, IServerStreamWriter<TEvent> responseStream)
        => _subscriptions.Register(userId, responseStream);

    public void RemoveSubscription(long userId, Guid subscriptionId)
        => _subscriptions.Remove(userId, subscriptionId);

    public StreamSubscription<TEvent> GetSubscription(long userId, Guid subscriptionId)
        => _subscriptions.Get(userId, subscriptionId);

    public IEnumerable<StreamSubscription<TEvent>> GetUserStreams(long userId)
        => _subscriptions.GetAll(userId);
}
