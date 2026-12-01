using System.Data.Common;

using Microsoft.EntityFrameworkCore.Diagnostics;

namespace BarkFluff.Messages.BackgroundServices;

public sealed class MessageOutboxTransactionInterceptor(
    MessageOutboxWriteTracker tracker,
    MessageOutboxWakeSignal wakeSignal) : DbTransactionInterceptor
{
    public override DbTransaction TransactionStarted(
        DbConnection connection,
        TransactionEndEventData eventData,
        DbTransaction result)
    {
        tracker.Clear(eventData.Context);
        return result;
    }

    public override ValueTask<DbTransaction> TransactionStartedAsync(
        DbConnection connection,
        TransactionEndEventData eventData,
        DbTransaction result,
        CancellationToken cancellationToken = default)
    {
        tracker.Clear(eventData.Context);
        return ValueTask.FromResult(result);
    }

    public override void TransactionCommitted(DbTransaction transaction, TransactionEndEventData eventData)
    {
        if (tracker.TakePending(eventData.Context))
            wakeSignal.Wake();
    }

    public override Task TransactionCommittedAsync(
        DbTransaction transaction,
        TransactionEndEventData eventData,
        CancellationToken cancellationToken = default)
    {
        TransactionCommitted(transaction, eventData);
        return Task.CompletedTask;
    }

    public override void TransactionRolledBack(DbTransaction transaction, TransactionEndEventData eventData) =>
        tracker.Clear(eventData.Context);

    public override Task TransactionRolledBackAsync(
        DbTransaction transaction,
        TransactionEndEventData eventData,
        CancellationToken cancellationToken = default)
    {
        tracker.Clear(eventData.Context);
        return Task.CompletedTask;
    }

}
