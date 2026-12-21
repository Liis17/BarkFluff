using BarkFluff.WebApi.Core;
using static BarkFluff.Client.WinUI.Tests.MessengerTestDoubles;

namespace BarkFluff.Client.WinUI.Tests;

public sealed class MessengerPinTests
{
    [Fact]
    public async Task EarlierSnapshotCannotUndoPinButNextRefreshCan()
    {
        var messenger = new FakeMessengerService { ChangePin = (_, _) => Task.FromResult(new ErrorReturner(true)) };
        messenger.Chats.Add(CreateChat("chat"));
        var vm = CreateViewModel(messenger);
        await vm.LoadAsync();
        var chat = Assert.Single(vm.Chats);
        var pending = new TaskCompletionSource<(ErrorReturner, List<BarkFluff.Proto.Messages.Chat>?)>();
        messenger.ChatSnapshot = () => pending.Task;
        var refresh = vm.LoadAsync();
        await vm.ToggleChatPinCommand.ExecuteAsync(chat);
        pending.SetResult((new ErrorReturner(true), [CreateChat("chat")]));
        await refresh;
        Assert.True(chat.IsPinned);

        messenger.ChatSnapshot = () => Task.FromResult<(ErrorReturner, List<BarkFluff.Proto.Messages.Chat>?)>(
            (new ErrorReturner(true), [CreateChat("chat")]));
        await vm.LoadAsync();
        Assert.False(chat.IsPinned);
    }

    [Fact]
    public async Task PinOrdersVisibleChatsAndFailedUnpinPreservesState()
    {
        var requests = new List<(string, bool)>();
        var messenger = new FakeMessengerService();
        messenger.Chats.Add(CreateChat("one"));
        messenger.Chats.Add(CreateChat("two"));
        messenger.ChangePin = (id, pinned) =>
        {
            requests.Add((id, pinned));
            return Task.FromResult(new ErrorReturner(requests.Count != 2));
        };
        var vm = CreateViewModel(messenger);
        await vm.LoadAsync();
        var chat = vm.VisibleChats.Last();
        await vm.ToggleChatPinCommand.ExecuteAsync(chat);
        Assert.Same(chat, vm.VisibleChats.First());
        Assert.True(chat.IsPinned);
        await vm.ToggleChatPinCommand.ExecuteAsync(chat);
        Assert.True(chat.IsPinned);
        Assert.Equal("Messenger_PinChatFailed", vm.FolderActionError);
        await vm.ToggleChatPinCommand.ExecuteAsync(chat);
        Assert.False(chat.IsPinned);
        Assert.Null(vm.FolderActionError);
        Assert.Same(chat, vm.VisibleChats.Last());
        Assert.Equal([(chat.Id, true), (chat.Id, false), (chat.Id, false)], requests);
    }
}
