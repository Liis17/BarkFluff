using System.Runtime.CompilerServices;

using BarkFluff.Messages.Domain;

using Microsoft.EntityFrameworkCore;

namespace BarkFluff.Messages.BackgroundServices;

/// <summary>Tracks outbox writes made inside an explicit EF transaction until its outcome is known.</summary>
public sealed class MessageOutboxWriteTracker
{
    private readonly ConditionalWeakTable<DbContext, State> _states = new();

    public void BeginSave(DbContext? context)
    {
        if (context?.Database.CurrentTransaction is null)
            return;

        var state = _states.GetValue(context, _ => new State());
        state.CurrentSaveHasOutbox = context.ChangeTracker.Entries<MessageOutboxEntry>()
            .Any(entry => entry.State == EntityState.Added);
    }

    public void Saved(DbContext? context)
    {
        if (context is null || !_states.TryGetValue(context, out var state))
            return;

        if (state.CurrentSaveHasOutbox)
            state.HasPendingOutbox = true;
        state.CurrentSaveHasOutbox = false;
    }

    public void SaveFailed(DbContext? context)
    {
        if (context is not null && _states.TryGetValue(context, out var state))
            state.CurrentSaveHasOutbox = false;
    }

    public bool TakePending(DbContext? context)
    {
        if (context is null || !_states.TryGetValue(context, out var state))
            return false;

        var hasPending = state.HasPendingOutbox;
        state.HasPendingOutbox = false;
        state.CurrentSaveHasOutbox = false;
        return hasPending;
    }

    public void Clear(DbContext? context)
    {
        if (context is not null && _states.TryGetValue(context, out var state))
        {
            state.HasPendingOutbox = false;
            state.CurrentSaveHasOutbox = false;
        }
    }

    private sealed class State
    {
        public bool CurrentSaveHasOutbox { get; set; }
        public bool HasPendingOutbox { get; set; }
    }
}
