using BarkFluff.Client.Core.Models;
using BarkFluff.Client.Core.Services;
using BarkFluff.Client.Core.ViewModels;
using BarkFluff.Client.Core.ViewModels.Settings;
using BarkFluff.Client.WinUI.Views;

using CommunityToolkit.Mvvm.Input;

using H.NotifyIcon;

using Microsoft.Extensions.DependencyInjection;
using Microsoft.UI.Windowing;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media.Animation;
using Microsoft.UI.Xaml.Navigation;

using System.ComponentModel;

using Windows.Graphics;

namespace BarkFluff.Client.WinUI;

public sealed partial class MainWindow : Window
{
    private static readonly TimeSpan WindowSizeSaveDelay = TimeSpan.FromMilliseconds(300);

    private readonly MainWindowViewModel _viewModel;
    private readonly SettingsLanguageViewModel _languageSettings;
    private bool _isExitRequested;
    private bool _isWindowActive;
    private CancellationTokenSource? _windowSizeSaveCancellation;
    private Task? _windowSizeSaveTask;
    private bool _windowCloseReady;
    private bool _windowCloseInProgress;

    public MainWindow(MainWindowViewModel viewModel)
    {
        _viewModel = viewModel;
        _languageSettings = App.Services.GetRequiredService<SettingsLanguageViewModel>();
        InitializeComponent();
        AppWindow.SetIcon(System.IO.Path.Combine(AppContext.BaseDirectory, @"Resources\Icons\barkfluff.ico"));
        InitializeCalls();
        ApplySavedWindowBounds();

        ExtendsContentIntoTitleBar = true;
        SetTitleBar(AppTitleBar);
        ContentFrame.SizeChanged += (_, _) => UpdateTitleBar();

        // WinUI-версия H.NotifyIcon не даёт событий клика, только команды.
        TrayIcon.DoubleClickCommand = new RelayCommand(ShowFromTray);

        Activated += (_, args) =>
        {
            var wasActive = _isWindowActive;
            _isWindowActive = args.WindowActivationState != WindowActivationState.Deactivated;
            if (!wasActive && _isWindowActive && ContentFrame.Content is Views.MessengerPage)
                _calls.RefreshGroupCall();
            UpdateNotificationWindowState();
            UpdateCallNotification();
        };
        AppWindow.Closing += OnAppWindowClosing;
        AppWindow.Changed += OnAppWindowChanged;
        _viewModel.Settings.WindowBoundsResetRequested += OnWindowBoundsResetRequested;
        _viewModel.PropertyChanged += OnViewModelPropertyChanged;
        _languageSettings.PropertyChanged += OnTrayLanguageChanged;
        NavigateToCurrentViewModel();
    }

    /// <summary>Корень контента: к нему привязываются тема и <c>ContentDialog</c>.</summary>
    public FrameworkElement RootElement => Root;

    private void ApplySavedWindowBounds()
    {
        var settings = _viewModel.Settings;
        var width = settings.RememberWindowSize ? settings.WindowWidth : WindowPreferences.DefaultWidth;
        var height = settings.RememberWindowSize ? settings.WindowHeight : WindowPreferences.DefaultHeight;

        if (_viewModel.CurrentViewModel is not MessengerViewModel &&
            (!settings.RememberWindowSize || settings.WindowPositionX is null))
        {
            width = Math.Min(width, 880);
            height = Math.Min(height, 720);
        }

        if (settings.RememberWindowSize && settings.WindowPositionX is int x && settings.WindowPositionY is int y)
        {
            var savedBounds = new RectInt32
            {
                X = x,
                Y = y,
                Width = width,
                Height = height
            };

            if (DisplayArea.GetFromRect(savedBounds, DisplayAreaFallback.None) is not null)
            {
                AppWindow.MoveAndResize(savedBounds);
                return;
            }
        }

        ApplyDefaultWindowBounds(width, height);
    }

    private void ApplyDefaultWindowBounds(int width, int height)
    {
        var primaryDisplay = DisplayArea.Primary;
        var workArea = primaryDisplay.WorkArea;
        var x = primaryDisplay.OuterBounds.X + workArea.X + Math.Max(0, (workArea.Width - width) / 2);
        var y = primaryDisplay.OuterBounds.Y + workArea.Y + Math.Max(0, (workArea.Height - height) / 2);
        AppWindow.MoveAndResize(new RectInt32
        {
            X = x,
            Y = y,
            Width = width,
            Height = height
        });

        if (_viewModel.Settings.RememberWindowSize)
        {
            _ = _viewModel.Settings.SaveWindowBoundsAsync(width, height, x, y);
        }
    }

    private void OnWindowBoundsResetRequested(object? sender, EventArgs eventArgs)
    {
        ApplyDefaultWindowBounds(WindowPreferences.DefaultWidth, WindowPreferences.DefaultHeight);
    }

    private void OnAppWindowChanged(AppWindow sender, AppWindowChangedEventArgs eventArgs)
    {
        if ((!eventArgs.DidSizeChange && !eventArgs.DidPositionChange) || !_viewModel.Settings.RememberWindowSize)
        {
            return;
        }

        _windowSizeSaveCancellation?.Cancel();
        var cancellation = new CancellationTokenSource();
        _windowSizeSaveCancellation = cancellation;
        _windowSizeSaveTask = SaveWindowBoundsAfterDelayAsync(sender, cancellation);
    }

    private async Task SaveWindowBoundsAfterDelayAsync(AppWindow window, CancellationTokenSource cancellation)
    {
        try
        {
            await Task.Delay(WindowSizeSaveDelay, cancellation.Token);
            await PersistWindowBoundsAsync(window, cancellation.Token);
        }
        catch (OperationCanceledException) when (cancellation.IsCancellationRequested)
        {
        }
        finally
        {
            if (ReferenceEquals(_windowSizeSaveCancellation, cancellation))
            {
                _windowSizeSaveCancellation = null;
                _windowSizeSaveTask = null;
            }

            cancellation.Dispose();
        }
    }

    private void OnViewModelPropertyChanged(object? sender, PropertyChangedEventArgs eventArgs)
    {
        if (eventArgs.PropertyName == nameof(MainWindowViewModel.CurrentViewModel))
        {
            NavigateToCurrentViewModel();
        }
    }

    private void NavigateToCurrentViewModel()
    {
        var viewModel = _viewModel.CurrentViewModel;
        if (!_windowCloseInProgress)
            WatchUnreadBadge(viewModel as MessengerViewModel);
        var pageType = ViewLocator.Resolve(viewModel);
        if (pageType is null || ContentFrame.CurrentSourcePageType == pageType)
        {
            return;
        }

        // Бургер появляется только после входа: экранам онбординга он ни к чему.
        RootNavigation.IsPaneVisible = viewModel is MessengerViewModel;
        ContentFrame.Navigate(pageType, viewModel, new EntranceNavigationTransitionInfo());
        // Онбординг — линейная цепочка, «назад» в ней не нужно, а стек от неё мешал бы
        // возврату с профиля к мессенджеру.
        ContentFrame.BackStack.Clear();
        UpdateTitleBar();
    }

    /// <summary>
    /// Настройки открываются прямо через <c>Frame</c>, а не через сервис навигации: тот заменяет
    /// текущую ViewModel, и возврат к мессенджеру заново грузил бы список чатов. Профиль —
    /// оверлей поверх мессенджера (см. <see cref="MessengerViewModel.OpenOwnProfileCommand"/>),
    /// а не отдельная страница: бургер показывает пункт «Профиль» только пока CurrentViewModel — MessengerViewModel.
    /// </summary>
    private void OnNavigationItemInvoked(NavigationView sender, NavigationViewItemInvokedEventArgs eventArgs)
    {
        switch (eventArgs.InvokedItemContainer?.Tag as string)
        {
            case "profile":
                (_viewModel.CurrentViewModel as MessengerViewModel)?.OpenOwnProfileCommand.Execute(null);
                break;
            case "settings" when ContentFrame.CurrentSourcePageType != typeof(SettingsPage):
                ContentFrame.Navigate(typeof(SettingsPage), _viewModel.Settings);
                break;
        }
    }

    private MessengerViewModel? _activeMessenger;

    private void OnContentFrameNavigated(object sender, NavigationEventArgs eventArgs)
    {
        if (_activeMessenger is not null)
        {
            _activeMessenger.PropertyChanged -= OnChatNavigationChanged;
            _activeMessenger.SecretChats.PropertyChanged -= OnChatNavigationChanged;
        }
        _activeMessenger = eventArgs.Parameter as MessengerViewModel ?? (ContentFrame.Content as MessengerPage)?.ViewModel;
        if (_activeMessenger is not null)
        {
            _activeMessenger.PropertyChanged += OnChatNavigationChanged;
            _activeMessenger.SecretChats.PropertyChanged += OnChatNavigationChanged;
        }
        UpdateTitleBar();
        UpdateNotificationWindowState();
    }

    private void OnChatNavigationChanged(object? sender, PropertyChangedEventArgs args)
    {
        if (args.PropertyName is nameof(MessengerViewModel.SelectedChat) or nameof(SecretChatsViewModel.IsOpen))
            UpdateTitleBar();
    }

    private void UpdateTitleBar()
    {
        var chatBack = ContentFrame.Content is MessengerPage { ViewModel: not null } page &&
                       page.UpdateLayoutForWidth(ContentFrame.ActualWidth);
        RootNavigation.IsBackEnabled = ContentFrame.CanGoBack;
        AppTitleBar.IsBackButtonVisible = AppTitleBar.IsBackButtonEnabled = ContentFrame.CanGoBack || chatBack;
        AppTitleBar.IsPaneToggleButtonVisible = ContentFrame.Content is MessengerPage && !chatBack;
    }

    private void OnTitleBarBackRequested(TitleBar sender, object args)
    {
        if (ContentFrame.CanGoBack)
        {
            ContentFrame.GoBack();
        }
        else if (_activeMessenger is { } messenger && ContentFrame.ActualWidth < 760)
        {
            if (messenger.IsProfileVisible) messenger.CloseProfileCommand.Execute(null);
            else if (messenger.IsForwardVisible) messenger.CancelForwardCommand.Execute(null);
            else if (messenger.IsDeleteConfirmVisible) messenger.CancelDeleteMessageCommand.Execute(null);
            else if (messenger.IsPrivateUnlockVisible) messenger.CancelPrivateUnlockCommand.Execute(null);
            else if (messenger.SecretChats.IsOpen) messenger.SecretChats.SelectedChat = null;
            else messenger.SelectedChat = null;
        }
    }

    private void OnTitleBarPaneToggleRequested(TitleBar sender, object args) =>
        RootNavigation.IsPaneOpen = !RootNavigation.IsPaneOpen;

    private void OnAppWindowClosing(AppWindow sender, AppWindowClosingEventArgs eventArgs)
    {
        if (_windowCloseReady)
        {
            return;
        }

        // В режиме MinimizeToTray закрытие отменяется, окно прячется, процесс живёт
        // ради иконки в трее. Пункт «Выход» выставляет флаг и закрывает окно по-настоящему.
        if (!_isExitRequested && _viewModel.Settings.ClosingBehavior == WindowClosingBehavior.MinimizeToTray)
        {
            eventArgs.Cancel = true;
            _isWindowActive = false;
            if (_viewModel.CurrentViewModel is MessengerViewModel messenger)
                _ = messenger.LeaveMessengerAsync();
            this.Hide();
            UpdateNotificationWindowState();
            UpdateCallNotification();
            return;
        }

        eventArgs.Cancel = true;
        if (_windowCloseInProgress)
        {
            return;
        }

        _windowCloseInProgress = true;
        _languageSettings.PropertyChanged -= OnTrayLanguageChanged;
        WatchUnreadBadge(null);
        TrayIcon.Dispose();
        _ = CloseAfterSavingWindowSizeAsync();
    }

    private async Task CloseAfterSavingWindowSizeAsync()
    {
        var callCleanup = _calls.StopAsync();
        var messenger = App.Services.GetRequiredService<MessengerViewModel>();
        var attachments = messenger.LeaveMessengerAsync(clearAttachments: true);
        var drafts = messenger.StopDraftsAsync();
        var cache = messenger.FlushChatCacheAsync();
        try
        {
            _windowSizeSaveCancellation?.Cancel();
            if (_windowSizeSaveTask is not null)
            {
                await _windowSizeSaveTask;
            }

            if (_viewModel.Settings.RememberWindowSize)
            {
                await PersistWindowBoundsAsync(AppWindow);
            }
        }
        catch (Exception)
        {
            // Window bounds persistence must not prevent authentication cleanup or exit.
        }
        finally
        {
            try
            {
                var typing = App.Services.GetRequiredService<IChatTypingService>();
                await Task.WhenAll(callCleanup, attachments, drafts, cache, typing.StopAsync(), CleanupLoginForExitAsync(),
                    ((App)Application.Current).StopNotificationsAsync()).WaitAsync(TimeSpan.FromSeconds(3));
            }
            catch (TimeoutException)
            {
            }
            _windowCloseReady = true;
            _windowCloseInProgress = false;
            Close();
        }
    }

    private static async Task CleanupLoginForExitAsync()
    {
        try
        {
            await App.Services.GetRequiredService<LoginViewModel>().CleanupAsync();
        }
        catch (Exception)
        {
        }
    }

    private Task PersistWindowBoundsAsync(AppWindow window, CancellationToken cancellationToken = default)
    {
        var size = window.Size;
        var position = window.Position;
        return _viewModel.Settings.SaveWindowBoundsAsync(
            size.Width,
            size.Height,
            position.X,
            position.Y,
            cancellationToken);
    }

    private void UpdateNotificationWindowState()
    {
        if (_viewModel.CurrentViewModel is MessengerViewModel messenger)
        {
            messenger.SetNotificationWindowState(_isWindowActive,
                ContentFrame.CurrentSourcePageType == typeof(MessengerPage) && AppWindow.IsVisible);
        }
    }

    internal async Task OpenNotificationAsync(MessageNotificationTarget? target)
    {
        ShowFromTray();
        if (AppWindow.Presenter is OverlappedPresenter { State: OverlappedPresenterState.Minimized } presenter)
        {
            presenter.Restore();
        }

        if (target is not null && _viewModel.CurrentViewModel is MessengerViewModel messenger &&
            await messenger.OpenNotificationChatAsync(target) && _viewModel.CurrentViewModel == messenger)
        {
            NavigateToCurrentViewModel();
        }
    }

    private void OnTrayShowRequested(object sender, RoutedEventArgs eventArgs) => ShowFromTray();

    private void ShowFromTray()
    {
        this.Show();
        Activate();
    }

    private void OnTrayExitRequested(object sender, RoutedEventArgs eventArgs)
    {
        _isExitRequested = true;
        Close();
    }
}
