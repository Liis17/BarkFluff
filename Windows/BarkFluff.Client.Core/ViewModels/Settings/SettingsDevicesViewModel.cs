using BarkFluff.Client.Core.Services;
using CommunityToolkit.Mvvm.ComponentModel;
using System.Collections.ObjectModel;

namespace BarkFluff.Client.Core.ViewModels.Settings;

public sealed partial class SettingsDevicesViewModel(IDeviceSettingsService service) : ObservableObject
{
    [ObservableProperty] private DeviceSessionItem? _currentDevice;
    [ObservableProperty] private string? _errorMessage;

    public ObservableCollection<DeviceSessionItem> OtherDevices { get; } = [];
    public bool HasOtherDevices => OtherDevices.Count > 0;
    public bool ShowEmpty => CurrentDevice is not null && !HasOtherDevices;

    public async Task LoadAsync()
    {
        var (currentError, current) = await service.GetCurrentDeviceAsync();
        var (sessionsError, sessions) = await service.GetDevicesAsync();
        ErrorMessage = currentError ?? sessionsError;
        if (ErrorMessage is not null || current is null || sessions is null)
        {
            ErrorMessage ??= "Error_SettingsLoadFailed";
            return;
        }

        CurrentDevice = new(current.DeviceId, current.OriginalName, current.CustomName,
            $"{current.OperationSystem} · {current.AppName}");
        OtherDevices.Clear();
        foreach (var session in sessions.Where(s => s.DeviceId != current.DeviceId))
            OtherDevices.Add(new(session.DeviceId, session.OriginalName, session.CustomName,
                $"{session.OperationSystem} · {session.AppName}"));
        NotifyDevicesChanged();
    }

    public async Task RenameAsync(DeviceSessionItem item, string name)
    {
        name = name.Trim();
        ErrorMessage = await service.RenameDeviceAsync(item.DeviceId, name);
        if (ErrorMessage is not null) return;

        var renamed = item with { CustomName = name };
        if (CurrentDevice == item)
        {
            CurrentDevice = renamed;
            return;
        }
        var index = OtherDevices.IndexOf(item);
        if (index >= 0) OtherDevices[index] = renamed;
    }

    public Task RemoveAsync(DeviceSessionItem item) => RemoveSessionsAsync([item]);

    public Task RemoveAllAsync() => RemoveSessionsAsync(OtherDevices.ToArray());

    private async Task RemoveSessionsAsync(DeviceSessionItem[] devices)
    {
        ErrorMessage = null;
        foreach (var item in devices)
        {
            var error = await service.RemoveSessionAsync(item.DeviceId);
            if (error is null) OtherDevices.Remove(item);
            else ErrorMessage = error;
        }
        NotifyDevicesChanged();
    }

    private void NotifyDevicesChanged()
    {
        OnPropertyChanged(nameof(HasOtherDevices));
        OnPropertyChanged(nameof(ShowEmpty));
    }
}

public sealed record DeviceSessionItem(string DeviceId, string OriginalName, string CustomName, string Details)
{
    public string Name => string.IsNullOrWhiteSpace(CustomName) ? OriginalName : CustomName;
}
