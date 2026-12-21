//
//  ServerSelectionView.swift
//  Barkfluff
//
//  Экран выбора сервера
//

import SwiftUI
import BFCore

struct ServerSelectionView: View {
    @Environment(AppCoordinator.self) private var coordinator
    @Environment(DependencyContainer.self) private var container
    @State private var viewModel: ServerSelectionViewModel?

    var body: some View {
        GeometryReader { geometry in
            ScrollView {
                let wide = geometry.size.width >= 800
                let layout = wide ? AnyLayout(HStackLayout(spacing: 48)) : AnyLayout(VStackLayout(spacing: 24))
                layout {
                    VStack(spacing: 12) {
                        Image(systemName: "network")
                            .font(.system(size: 54))
                            .foregroundStyle(.tint)
                            .frame(width: 96, height: 96)
                            .background(.regularMaterial, in: RoundedRectangle(cornerRadius: 26))
                            .accessibilityHidden(true)
                        Text("auth.server_selection.title").font(.title.bold())
                        Text("auth.server_selection.subtitle")
                            .foregroundStyle(.secondary)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                    .multilineTextAlignment(.center)
                    .frame(maxWidth: wide ? 260 : 440)

                    if let viewModel {
                        VStack(spacing: 20) {
                            serverListSection(viewModel)
                            manualSection(viewModel)
                            if let error = viewModel.errorMessage {
                                ErrorBannerView(message: error)
                            }
                        }
                        .frame(maxWidth: 440)
                    }
                }
                .padding(28)
                .frame(maxWidth: .infinity, minHeight: geometry.size.height)
            }
        }
        .background {
            RadialGradient(colors: [.accentColor.opacity(0.18), .clear],
                           center: UnitPoint(x: 0.22, y: 0.42), startRadius: 0, endRadius: 480)
                .ignoresSafeArea()
        }
        .task {
            if viewModel == nil {
                viewModel = ServerSelectionViewModel(
                    serverDiscoveryService: container.serverDiscoveryService,
                    coordinator: coordinator
                )
            }
            await viewModel?.loadServers()
        }
    }

    // MARK: - Server List

    @ViewBuilder
    private func serverListSection(_ viewModel: ServerSelectionViewModel) -> some View {
        VStack(spacing: Theme.Spacing.sm) {
            switch viewModel.serverListState {
            case .loading:
                VStack(spacing: Theme.Spacing.md) {
                    ProgressView()
                        .controlSize(.large)
                    Text("auth.server_selection.searching")
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                }
                .frame(maxWidth: 440)
                .padding(.vertical, Theme.Spacing.xl)

            case .loaded(let servers):
                VStack(spacing: Theme.Spacing.xs) {
                    ForEach(servers, id: \.id) { server in
                        ServerCardView(
                            server: server,
                            isConnecting: viewModel.connectingServerID == server.id,
                            isDisabled: viewModel.isAnyConnectionInProgress
                                && viewModel.connectingServerID != server.id,
                            onTap: { Task { await viewModel.connectToServer(server) } }
                        )
                    }
                }
                .frame(maxWidth: 440)

            case .empty:
                VStack(spacing: Theme.Spacing.sm) {
                    Image(systemName: "server.rack")
                        .font(.title2)
                        .foregroundStyle(.tertiary)
                    Text("auth.server_selection.empty.title")
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                    Text("auth.server_selection.empty.hint")
                        .font(.caption)
                        .foregroundStyle(.tertiary)
                }
                .frame(maxWidth: 440)
                .padding(.vertical, Theme.Spacing.xl)

            case .error(let message):
                VStack(spacing: Theme.Spacing.md) {
                    Image(systemName: "exclamationmark.triangle.fill")
                        .font(.title2)
                        .foregroundStyle(.orange)
                    Text(message)
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                        .multilineTextAlignment(.center)
                    Button("common.retry") {
                        Task { await viewModel.loadServers() }
                    }
                    .buttonStyle(.glass)
                }
                .frame(maxWidth: 440)
                .padding(.vertical, Theme.Spacing.xl)
            }
        }
    }

    // MARK: - Manual Input

    @ViewBuilder
    private func manualSection(_ viewModel: ServerSelectionViewModel) -> some View {
        VStack(alignment: .leading, spacing: 12) {
            Label("auth.server_selection.manual.title", systemImage: "link")
                .font(.headline)
            TextField("auth.server_selection.manual.placeholder", text: Bindable(viewModel).serverAddress)
                .textFieldStyle(.roundedBorder)
                .controlSize(.large)
                .onSubmit { Task { await viewModel.connectManually() } }
            HStack {
                if viewModel.isLoading { ProgressView().controlSize(.small) }
                Spacer()
                Button("auth.server_selection.connect") {
                    Task { await viewModel.connectManually() }
                }
                .buttonStyle(.borderedProminent)
                .controlSize(.large)
                .disabled(viewModel.endpoint == nil)
            }
        }
        .disabled(viewModel.isAnyConnectionInProgress)
        .padding(20)
        .background(.regularMaterial, in: RoundedRectangle(cornerRadius: 20))
    }
}

#Preview {
    ServerSelectionView()
        .environment(AppCoordinator())
        .environment(DependencyContainer())
}
