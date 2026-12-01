namespace BarkFluff.Updates.Features.Shared;

using Grpc.Core;

using System.Collections.Concurrent;
using System.Threading;

internal sealed class StreamSubscriptionsStore<TKey, TEvent>
    where TKey : notnull
    where TEvent : class
{
    private readonly ConcurrentDictionary<TKey, Bucket> _subscriptions = new();
    private long _activeSubscriptionsCount;

    public long ActiveCount => Interlocked.Read(ref _activeSubscriptionsCount);

    public Guid Register(TKey key, IServerStreamWriter<TEvent> responseStream)
    {
        var subscriptionId = Guid.NewGuid();
        var subscription = new StreamSubscription<TEvent>(responseStream);

        while (true)
        {
            var bucket = _subscriptions.GetOrAdd(key, static _ => new Bucket());
            lock (bucket.Sync)
            {
                if (!IsCurrentBucket(key, bucket))
                    continue;

                bucket.Subscriptions.Add(subscriptionId, subscription);
                Interlocked.Increment(ref _activeSubscriptionsCount);
                return subscriptionId;
            }
        }
    }

    public void Remove(TKey key, Guid subscriptionId)
    {
        while (_subscriptions.TryGetValue(key, out var bucket))
        {
            StreamSubscription<TEvent>? removed;
            lock (bucket.Sync)
            {
                if (!IsCurrentBucket(key, bucket))
                    continue;

                if (!bucket.Subscriptions.Remove(subscriptionId, out removed))
                    return;

                Interlocked.Decrement(ref _activeSubscriptionsCount);
                if (bucket.Subscriptions.Count == 0)
                {
                    ((ICollection<KeyValuePair<TKey, Bucket>>)_subscriptions)
                        .Remove(new KeyValuePair<TKey, Bucket>(key, bucket));
                }
            }

            removed.Close();
            return;
        }
    }

    public StreamSubscription<TEvent> Get(TKey key, Guid subscriptionId)
    {
        while (_subscriptions.TryGetValue(key, out var bucket))
        {
            lock (bucket.Sync)
            {
                if (!IsCurrentBucket(key, bucket))
                    continue;

                if (bucket.Subscriptions.TryGetValue(subscriptionId, out var subscription))
                    return subscription;

                break;
            }
        }

        throw new InvalidOperationException($"Subscription {subscriptionId} was not found");
    }

    public IReadOnlyList<StreamSubscription<TEvent>> GetAll(TKey key)
    {
        while (_subscriptions.TryGetValue(key, out var bucket))
        {
            lock (bucket.Sync)
            {
                if (!IsCurrentBucket(key, bucket))
                    continue;

                return bucket.Subscriptions.Values.ToList();
            }
        }

        return Array.Empty<StreamSubscription<TEvent>>();
    }

    public bool HasAny(TKey key) => GetAll(key).Count > 0;

    private bool IsCurrentBucket(TKey key, Bucket bucket)
        => _subscriptions.TryGetValue(key, out var current) && ReferenceEquals(current, bucket);

    private sealed class Bucket
    {
        public object Sync { get; } = new();

        public Dictionary<Guid, StreamSubscription<TEvent>> Subscriptions { get; } = [];
    }
}
