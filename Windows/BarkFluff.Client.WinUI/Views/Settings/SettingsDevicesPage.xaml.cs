using BarkFluff.Client.Core.ViewModels.Settings;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Navigation;

namespace BarkFluff.Client.WinUI.Views.Settings;

public sealed partial class SettingsDevicesPage : Page
{
    public SettingsDevicesPage() => InitializeComponent();
    public SettingsDevicesViewModel ViewModel { get; private set; } = null!;
    protected override async void OnNavigatedTo(NavigationEventArgs e) { base.OnNavigatedTo(e); ViewModel = App.Services.GetRequiredService<SettingsDevicesViewModel>(); Bindings.Update(); await ViewModel.LoadAsync(); }

    private Visibility HasDevice(DeviceSessionItem? device) => device is null ? Visibility.Collapsed : Visibility.Visible;

    private string ErrorText(string? key) => string.IsNullOrEmpty(key) ? "" : ResourceString(key);

    private async void OnRenameClick(object sender, RoutedEventArgs e)
    {
        if (sender is not Button { CommandParameter: DeviceSessionItem item }) return;
        var input = new TextBox
        {
            Header = ResourceString("Settings_Devices_RenameHint"),
            Text = item.CustomName,
            PlaceholderText = item.OriginalName
        };
        var dialog = new ContentDialog
        {
            XamlRoot = XamlRoot, RequestedTheme = ActualTheme,
            Title = ResourceString("Settings_Devices_RenameTitle"),
            Content = input,
            PrimaryButtonText = ResourceString("Common_Save"),
            CloseButtonText = ResourceString("Common_Cancel"),
            DefaultButton = ContentDialogButton.Primary
        };
        if (await dialog.ShowAsync() == ContentDialogResult.Primary && input.Text.Trim() != item.CustomName)
            await ViewModel.RenameAsync(item, input.Text);
    }

    private async void OnRemoveClick(object sender, RoutedEventArgs e)
    {
        if (sender is not Button { CommandParameter: DeviceSessionItem item }) return;
        var dialog = new ContentDialog
        {
            XamlRoot = XamlRoot, RequestedTheme = ActualTheme,
            Title = item.Name,
            Content = ResourceString("Settings_Devices_TerminateText"),
            PrimaryButtonText = ResourceString("Settings_Devices_Terminate"),
            CloseButtonText = ResourceString("Common_Cancel"),
            DefaultButton = ContentDialogButton.Close
        };
        if (await dialog.ShowAsync() == ContentDialogResult.Primary)
            await ViewModel.RemoveAsync(item);
    }

    private async void OnTerminateOthersClick(object sender, RoutedEventArgs e)
    {
        var dialog = new ContentDialog
        {
            XamlRoot = XamlRoot, RequestedTheme = ActualTheme,
            Title = ResourceString("Settings_Devices_TerminateOthersTitle"),
            Content = ResourceString("Settings_Devices_TerminateOthersText"),
            PrimaryButtonText = ResourceString("Settings_Devices_TerminateOthers"),
            CloseButtonText = ResourceString("Common_Cancel"),
            DefaultButton = ContentDialogButton.Close
        };

        if (await dialog.ShowAsync() == ContentDialogResult.Primary)
        {
            await ViewModel.RemoveAllAsync();
        }
    }

    private static string ResourceString(string key) => (string)Application.Current.Resources[key];
}
