namespace BarkFluff.Updates.Features.Shared;

using Grpc.Core;

/// <summary>
/// Базовый менеджер device-scope стримов: ключ — (userId, deviceId).
/// Используется для секретных чатов: события маршрутизируются именно на устройство-получателя.
/// На одну пару (userId, deviceId) допустимо несколько активных подписок (например,
/// клиент переподключился, не успев закрыть старый стрим).
/// </summary>
public abstract class DeviceStreamSubscriptionsBase<TEvent>
    where TEvent : class
{
    private readonly StreamSubscriptionsStore<DeviceKey, TEvent> _subscriptions = new();

    public long ActiveCount => _subscriptions.ActiveCount;

    public Guid RegisterSubscription(long userId, Guid deviceId, IServerStreamWriter<TEvent> responseStream)
        => _subscriptions.Register(new DeviceKey(userId, deviceId), responseStream);

    public void RemoveSubscription(long userId, Guid deviceId, Guid subscriptionId)
        => _subscriptions.Remove(new DeviceKey(userId, deviceId), subscriptionId);

    public StreamSubscription<TEvent> GetSubscription(long userId, Guid deviceId, Guid subscriptionId)
        => _subscriptions.Get(new DeviceKey(userId, deviceId), subscriptionId);

    public IEnumerable<StreamSubscription<TEvent>> GetDeviceStreams(long userId, Guid deviceId)
        => _subscriptions.GetAll(new DeviceKey(userId, deviceId));

    public bool HasActiveStreams(long userId, Guid deviceId)
        => _subscriptions.HasAny(new DeviceKey(userId, deviceId));

    private readonly record struct DeviceKey(long UserId, Guid DeviceId);
}
