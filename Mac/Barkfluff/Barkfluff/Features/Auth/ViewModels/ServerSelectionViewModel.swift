//
//  ServerSelectionViewModel.swift
//  Barkfluff
//
//  ViewModel для экрана выбора сервера
//

import SwiftUI
import Observation
import BFCore

@Observable
final class ServerSelectionViewModel {

    // MARK: - Список серверов (из Navigator)

    /// Состояние загрузки списка серверов
    enum ServerListState {
        case loading
        case loaded([NavigatorServer])
        case empty
        case error(LocalizedStringResource)
    }

    var serverListState: ServerListState = .loading

    /// ID сервера, к которому сейчас подключаемся (nil если нет активного подключения)
    var connectingServerID: String?

    // MARK: - Ручной ввод (существующая логика)

    var serverAddress = ""
    var isManualSectionExpanded = false

    // MARK: - Общее

    var isLoading = false                            // для ручного подключения
    var errorMessage: LocalizedStringResource?       // общая ошибка подключения

    // MARK: - Dependencies

    private let serverDiscoveryService: ServerDiscoveryServiceProtocol
    private let coordinator: AppCoordinator

    init(serverDiscoveryService: ServerDiscoveryServiceProtocol, coordinator: AppCoordinator) {
        self.serverDiscoveryService = serverDiscoveryService
        self.coordinator = coordinator
    }

    // MARK: - Загрузка списка серверов

    /// Вызывается при появлении экрана
    func loadServers() async {
        serverListState = .loading

        do {
            let servers = try await serverDiscoveryService.listServers()
            if servers.isEmpty {
                serverListState = .empty
                isManualSectionExpanded = true  // Раскрыть ручной ввод если серверов нет
            } else {
                serverListState = .loaded(servers)
            }
        } catch {
            serverListState = .error(LocalizedStringResource("auth.server_selection.load_error"))
            isManualSectionExpanded = true  // Раскрыть ручной ввод при ошибке
        }
    }

    // MARK: - Подключение к серверу из списка

    /// Подключиться к серверу из списка Navigator
    func connectToServer(_ server: NavigatorServer) async {
        guard !isAnyConnectionInProgress else { return }
        connectingServerID = server.id
        errorMessage = nil

        do {
            _ = try await serverDiscoveryService.connect(host: server.host, port: server.port)
            // Успех — переход к авторизации
            coordinator.currentState = .authentication
            coordinator.authScreen = .login
        } catch {
            errorMessage = LocalizedStringResource(
                "auth.server_selection.connect_failed \(server.displayName) \(error.localizedDescription)"
            )
        }

        connectingServerID = nil
    }

    // MARK: - Ручное подключение (существующая логика)

    /// Подключиться по введённому адресу
    func connectManually() async {
        guard !isAnyConnectionInProgress, let (host, port) = endpoint else { return }
        isLoading = true
        errorMessage = nil

        do {
            _ = try await serverDiscoveryService.connect(host: host, port: port)
            coordinator.currentState = .authentication
            coordinator.authScreen = .login
        } catch {
            // Сообщение об ошибке приходит из сервиса — оборачиваем как есть.
            errorMessage = LocalizedStringResource(stringLiteral: error.localizedDescription)
        }

        isLoading = false
    }

    // MARK: - Helpers

    /// Есть ли активное подключение (к серверу из списка ИЛИ ручное)
    var isAnyConnectionInProgress: Bool {
        connectingServerID != nil || isLoading
    }

    var endpoint: (host: String, port: Int)? {
        let trimmed = serverAddress.trimmingCharacters(in: .whitespacesAndNewlines)
        let parts = trimmed.split(separator: ":", omittingEmptySubsequences: false)
        guard parts.count == 2, !parts[0].isEmpty, !parts[0].contains(where: \.isWhitespace),
              let port = Int(parts[1]), (1...65535).contains(port) else { return nil }
        return (String(parts[0]), port)
    }
}
